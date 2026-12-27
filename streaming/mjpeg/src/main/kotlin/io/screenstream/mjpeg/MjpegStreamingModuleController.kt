package io.screenstream.mjpeg

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.SystemClock
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.runtime.Composable
import androidx.core.os.ConfigurationCompat
import io.screenstream.analytics.StreamingSessionAnalyticsFactory
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.core.capture.ScreenCaptureAccess
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModule.Status.Error
import io.screenstream.core.networkaddress.IpKey
import io.screenstream.core.networkaddress.NetworkAddressFilter
import io.screenstream.core.networkaddress.NetworkAddressMonitor
import io.screenstream.core.permission.RuntimePermission
import io.screenstream.mjpeg.http.HttpDelivery
import io.screenstream.mjpeg.network.AddressGroup
import io.screenstream.mjpeg.screenoff.AndroidScreenOffObserver
import io.screenstream.mjpeg.settings.AccessSettings
import io.screenstream.mjpeg.settings.ImageSettings
import io.screenstream.mjpeg.settings.MjpegSettings
import io.screenstream.mjpeg.ui.MjpegContent
import io.screenstream.mjpeg.ui.UiController
import io.screenstream.mjpeg.ui.UiController.Action
import io.screenstream.mjpeg.ui.mapAddressServers
import io.screenstream.shared.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import org.koin.core.annotation.Factory
import org.koin.core.annotation.InjectedParam
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.koin.core.parameter.parametersOf
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/**
 * Serializes commands and settings for one module instance. The loop blocks Start when it processes
 * the first PIN, PIN policy or protection save notification. It drops incoming Start requests until it
 * applies a fresh settings snapshot after the last save. Queued commands are checked when handled.
 * Only live settings apply from capture admission through cleanup. After successful cleanup, the controller
 * reapplies the latest observed settings.
 */
@Factory(binds = [])
internal class MjpegStreamingModuleController(
    @InjectedParam private val managerHandle: StreamingModule.Controller.ManagerHandle,
    @InjectedParam private val service: MjpegStreamingModuleService,
    private val settings: Lazy<MjpegSettings>,
    private val captureAccess: ScreenCaptureAccess,
    private val http: HttpDelivery,
    private val analyticsFactory: StreamingSessionAnalyticsFactory,
    private val engineFactory: MjpegEngineFactory = DefaultMjpegEngineFactory,
    private val monitorFactory: (Context, NetworkAddressFilter) -> NetworkAddressMonitor = NetworkAddressMonitor.Companion::create,
) : StreamingModule.Controller, UiController, KoinComponent {
    private val log: Logger by inject { parametersOf(this) }

    override val instanceId: StreamingModule.InstanceId = managerHandle.instanceId
    override val state: StateFlow<UiController.State>
        field = MutableStateFlow(UiController.State(instanceId, Action.Busy, isDiscovering = true))

    private val controllerJob = SupervisorJob()
    private val controllerScope = CoroutineScope(controllerJob + Dispatchers.Default)
    private val screenOffObserver = AndroidScreenOffObserver(service)
    private var lastScreenOffFailure: Throwable? = null
    private var notificationFailure: Throwable? = null
    private var toastFailureReported = false

    private val eventQueue = Channel<Event>(Channel.UNLIMITED)
    private val shutdownRequested = AtomicBoolean(false)

    // Admission and terminal shutdown share this gate so cleanup cannot miss a newly created owner.
    // Retain the last admitted attempt even after its cleanup finishes.
    private val admissionGate = Any()
    private var lastCaptureAttempt: CaptureAttempt? = null
    private var addressMonitor: NetworkAddressMonitor? = null

    // A terminal component failure can precede its queued event and the shutdown request.
    private val consentReuseGate = Any()
    private var consentReuseClosed = false

    // Only the event loop mutates these module facts and each attempt's processed state.
    private var effectiveSettings: MjpegSettings.Data? = null
    private var latestObservedSettings: MjpegSettings.Data? = null
    private var settingsObservation: Job? = null
    private var settingsGeneration = 0L
    private var pendingAccessSaves = 0

    @Volatile
    private var accessSaveBlocked = false

    private var lastFailure: RetainedFailure? = null

    private var addressState = NetworkAddressMonitor.State()
    private var selectedAddresses = emptyMap<IpKey, AddressGroup>()
    private var screenOffRegistration: ScreenOffRegistration? = null

    private var slowWarningGeneration: Any? = null
    private var slowSampleWatermarkMillis: Long? = null
    private var slowWarningAttemptedInEpisode = false
    private var lastSlowToastAttemptMillis: Long? = null

    private val statistics = MjpegStatistics()

    private var reportedStatus: StreamingModule.Status? = null
    private var localNetworkPermissionGranted = RuntimePermission.LocalNetwork.isGranted(service)
    private val activeCaptureAttempt: CaptureAttempt?
        get() = lastCaptureAttempt?.takeIf { it.processedState.cleanupSucceeded == null }
    private val isCaptureIdle: Boolean
        get() = !shutdownRequested.get() && effectiveSettings != null &&
                (lastCaptureAttempt == null || lastCaptureAttempt?.processedState?.cleanupSucceeded == true)

    private val isStopDelayed: Boolean
        get() {
            val capture = activeCaptureAttempt ?: return false
            val stoppingSince = capture.processedState.stopAcceptedAtElapsedMillis ?: return false
            val latest = capture.session.state.value
            return latest.cleanupSucceeded == null && latest.cleanupFailure == null &&
                    SystemClock.elapsedRealtime() - stoppingSince >= STOP_WARNING_MILLIS
        }

    private fun statusError(httpInfo: HttpDelivery.Info): Error? {
        val failure = lastFailure
        val retrying = failure != null && failure === activeCaptureAttempt?.failureAtAdmission
        return when {
            isStopDelayed -> Error.Visible(R.string.mjpeg_stream_stop_delayed, offersRestart = true)
            failure != null && !retrying -> Error.Visible(
                messageRes = failure.messageWhenStartAvailable?.takeIf { isCaptureIdle && hasAvailableListener(httpInfo) },
                offersRestart = failure.offersRestart && (!failure.isGenericStartup || isCaptureIdle),
            )

            retrying -> Error.Hidden
            else -> null
        }
    }

    private fun localizedString(@StringRes id: Int): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return service.getString(id)

        // AppCompat has initialized the in-memory locales before the UI opens this module.
        val locales = AppCompatDelegate.getApplicationLocales()
        if (locales.isEmpty) return service.getString(id)
        val config = Configuration().apply { ConfigurationCompat.setLocales(this, locales) }
        return service.createConfigurationContext(config).getString(id)
    }

    private val editPolicy: MjpegSettings.EditPolicy
        get() = if (isCaptureIdle) MjpegSettings.EditPolicy.All else MjpegSettings.EditPolicy.LiveOnly

    private val eventLoopJob = controllerScope.launch(start = CoroutineStart.LAZY) { runEventLoop() }

    /** Independent of event work and waiters; completion includes admitted operations and Service destruction. */
    private val cleanupResult: Deferred<Boolean> = CoroutineScope(Dispatchers.Default).async(start = CoroutineStart.LAZY) {
        cleanUpModule()
    }

    override fun startModule() {
        if (!isAdmitted()) requestModuleShutdown() else eventLoopJob.start()
    }

    override fun requestStreamStop(attempt: StreamingModule.CaptureAttemptId, fromNotification: Boolean) {
        enqueue(Event.Command(UiController.Command.Stop(attempt)))
    }

    /** Closes admission and requests shutdown independently of the event queue. [awaitCleanup] reports the outcome. */
    override fun requestModuleShutdown() {
        closeConsentReuse()
        screenOffObserver.closeAdmission()
        if (!shutdownRequested.compareAndSet(false, true)) return
        eventQueue.close()
        try {
            service.closeForegroundAdmission()
        } finally {
            try {
                val session = synchronized(admissionGate) { lastCaptureAttempt?.session }
                session?.requestStop(MjpegCaptureSession.StopReason.Shutdown)
            } finally {
                try {
                    http.requestStop()
                } finally {
                    controllerScope.cancel()
                    cleanupResult.start()
                }
            }
        }
    }

    /** Call after [requestModuleShutdown]. Awaiting the lazy cleanup result also starts it. */
    override suspend fun awaitCleanup(): Boolean = cleanupResult.await()

    @Composable
    override fun Content(layout: @Composable (StreamingModule.Ui) -> Unit) {
        MjpegContent(uiController = this, mjpegSettings = settings.value, layout = layout)
    }

    override fun send(uiCommand: UiController.Command) = enqueue(Event.Command(uiCommand))

    private fun enqueue(event: Event) {
        // A Start queued during the final HTTP update would otherwise run after access is applied.
        if (event is Event.Command && event.command === UiController.Command.Start && accessSaveBlocked) return
        if (event is Event.ComponentFailed) closeConsentReuse()
        if (!shutdownRequested.get()) eventQueue.trySend(event)
    }

    private fun closeConsentReuse() = synchronized(consentReuseGate) {
        consentReuseClosed = true
    }

    private fun saveConsentIfAdmitted(grant: ScreenCaptureAccess.Grant) = synchronized(consentReuseGate) {
        if (consentReuseClosed || !managerHandle.isAdmitted() || http.info.value.fatalCause != null) return@synchronized
        if (addressMonitor?.state?.value?.isClosed == false) captureAccess.saveConsentForReuse(grant)
    }

    private fun isAdmitted(): Boolean = !shutdownRequested.get() && managerHandle.isAdmitted()

    private fun observeSettings(source: Flow<MjpegSettings.Data>) {
        settingsObservation?.cancel()
        val generation = ++settingsGeneration
        settingsObservation = source
            .onEach { enqueue(Event.SettingsObserved(generation, it)) }
            .catch { enqueue(Event.ComponentFailed(FailureSource.Settings, it)) }
            .launchIn(controllerScope)
    }

    private fun observeInputs() {
        observeSettings(settings.value.data.onStart {
            if (!isAdmitted()) return@onStart
            settings.value.updateData {
                if (access.pin == null || (access.pinEnabled && access.pinPolicy == AccessSettings.PinPolicy.NewOnModuleStart)) {
                    copy(access = access.withGeneratedPin())
                } else this
            }
        })

        http.info
            .distinctUntilChanged { previous, current ->
                previous.servers == current.servers && previous.hasConsumer == current.hasConsumer && previous.fatalCause === current.fatalCause
            }
            .onEach { enqueue(Event.Refresh) }
            .catch { enqueue(Event.ComponentFailed(FailureSource.Delivery, it)) }
            .launchIn(controllerScope)
    }

    private fun startAddressMonitor(filter: NetworkAddressFilter) {
        val monitor = synchronized(admissionGate) {
            if (!isAdmitted()) return
            monitorFactory(service, filter).also { addressMonitor = it }
        }
        monitor.state
            .onEach { enqueue(Event.AddressStateChanged(it)) }
            .takeWhile { !it.isClosed }
            .catch { enqueue(Event.ComponentFailed(FailureSource.AddressMonitor, it)) }
            .launchIn(controllerScope)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun runEventLoop() {
        try {
            if (!isAdmitted()) return
            observeInputs()

            var nextHeartbeatAtUptimeMillis = SystemClock.uptimeMillis()
            while (isAdmitted()) {
                currentCoroutineContext().ensureActive()

                val nowUptimeMillis = SystemClock.uptimeMillis()
                if (nowUptimeMillis >= nextHeartbeatAtUptimeMillis) {
                    reportStatus(nowUptimeMillis)
                    nextHeartbeatAtUptimeMillis = nowUptimeMillis + HEARTBEAT_MILLIS
                    refreshLocalNetworkPermission()
                }

                val remainingMillis = checkListenerLossTimeout()
                if (shutdownRequested.get()) break
                publishCurrentState(remainingMillis)

                val heartbeatDelayMillis = (nextHeartbeatAtUptimeMillis - SystemClock.uptimeMillis()).coerceAtLeast(0L)
                val waitMillis = minOf(heartbeatDelayMillis, remainingMillis ?: Long.MAX_VALUE)
                val event: Event = select {
                    eventQueue.onReceive { it }
                    onTimeout(waitMillis.milliseconds) { Event.Refresh }
                }
                if (!isAdmitted()) break

                handleEvent(event)
            }
        } catch (cause: Throwable) {
            if (!shutdownRequested.get()) fail(FailureSource.Controller, cause)
        } finally {
            requestModuleShutdown()
        }
    }

    private suspend fun handleEvent(event: Event) {
        when (event) {
            is Event.Command -> when (val command = event.command) {
                UiController.Command.Start -> {
                    refreshLocalNetworkPermission()
                    startCapture()
                }

                is UiController.Command.Stop -> stopCapture(command.attempt, MjpegCaptureSession.StopReason.User)

                is UiController.Command.AccessSaveChanged -> {
                    if (command.saving) {
                        accessSaveBlocked = true
                        pendingAccessSaves++
                    } else {
                        pendingAccessSaves--
                        // Require a fresh snapshot even when a failed or unchanged save emitted nothing.
                        if (pendingAccessSaves == 0) observeSettings(settings.value.data)
                    }
                }

                is UiController.Command.RetryServer -> {
                    refreshLocalNetworkPermission()
                    val server = http.info.value.servers.firstOrNull { it.id == command.serverId }
                    if (server != null && selectedAddresses[server.ip]?.isCurrent(currentAddresses()) == true) {
                        http.retryServer(command.serverId)
                    }
                }
            }

            is Event.SettingsObserved -> {
                if (event.generation != settingsGeneration) return
                applySettings(event.settings)
                if (pendingAccessSaves == 0) accessSaveBlocked = false
            }

            is Event.AddressStateChanged -> {
                check(!event.state.isClosed) { "NetworkAddress monitor stopped while controller is open" }
                addressState = event.state
                selectedAddresses = AddressGroup.groupByIp(addressState.addresses, selectedAddresses)
                updateServerPlan()
            }

            Event.Refresh -> Unit
            is Event.ScreenOff -> {
                if (event.registration == screenOffRegistration && effectiveSettings?.behavior?.stopOnScreenOff == true) {
                    stopCapture(event.registration.attemptId, MjpegCaptureSession.StopReason.System)
                }
            }

            is Event.CaptureChanged -> reconcileCapture(event.attemptId)
            is Event.ComponentFailed -> fail(event.source, event.cause)
        }
    }

    private suspend fun publishCurrentState(remainingMillis: Long?) {
        val httpInfo = readHttpInfoOrThrow()
        updateSlowViewerWarning(httpInfo)
        publishUi(httpInfo, remainingMillis?.let { ((it + 999L) / 1_000L).toInt() })
        val status = moduleStatus(httpInfo)
        if (status != reportedStatus) reportStatus(SystemClock.uptimeMillis(), status)
    }

    private fun canStart(httpInfo: HttpDelivery.Info = http.info.value): Boolean =
        isCaptureIdle && !accessSaveBlocked && hasAvailableListener(httpInfo)

    private fun startCapture() {
        val acceptedSettings = effectiveSettings ?: return
        if (!canStart()) return
        val attemptId = StreamingModule.CaptureAttemptId(instanceId)
        if (acceptedSettings.behavior.stopOnScreenOff) {
            try {
                if (registerScreenOffStop(attemptId) != AndroidScreenOffObserver.RegistrationResult.Registered) return
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                reportScreenOffFailure(failure)
                return
            }
        }
        val capture = tryStartCaptureSession(attemptId, acceptedSettings.image)
        if (capture == null) {
            removeScreenOffStop()
            return
        }

        // Keep onEach before takeWhile so the final cleanup outcome also triggers reconciliation.
        capture.session.state
            .onEach { enqueue(Event.CaptureChanged(attemptId)) }
            .takeWhile { it.cleanupSucceeded == null }
            .launchIn(controllerScope)
    }

    private fun tryStartCaptureSession(attemptId: StreamingModule.CaptureAttemptId, image: ImageSettings): CaptureAttempt? =
        synchronized(admissionGate) {
            if (!isAdmitted()) return@synchronized null
            val initialCaptureGeneration = Any()
            val session = MjpegCaptureSession(
                id = attemptId,
                initialImageSettings = image,
                initialCaptureGeneration = initialCaptureGeneration,
                context = service,
                controllerScope = controllerScope,
                captureAccess = captureAccess,
                http = http,
                enterForeground = { service.enterCaptureForeground(attemptId, requiresMicrophoneType = false) },
                leaveForeground = { service.leaveCaptureForeground(attemptId) },
                saveConsentIfAdmitted = ::saveConsentIfAdmitted,
                onStatisticsChanged = { enqueue(Event.Refresh) },
                engineFactory = engineFactory,
                analytics = MjpegSessionAnalytics(analyticsFactory, attemptId),
                readForegroundServiceType = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) service.foregroundServiceType else null
                },
            )
            val attempt = CaptureAttempt(session = session, failureAtAdmission = lastFailure)
            if (!http.registerCapture(attemptId, initialCaptureGeneration)) return@synchronized null
            lastCaptureAttempt = attempt
            session.start()
            attempt
        }

    private suspend fun stopCapture(attemptId: StreamingModule.CaptureAttemptId, reason: MjpegCaptureSession.StopReason) {
        val capture = activeCaptureAttempt ?: return
        if (capture.session.id != attemptId) return

        capture.session.requestStop(reason)
        removeScreenOffStop()
        reconcileCapture(attemptId)
    }

    private suspend fun reconcileCapture(attemptId: StreamingModule.CaptureAttemptId) {
        val capture = activeCaptureAttempt ?: return
        if (capture.session.id != attemptId) return

        capture.session.updateKeepScreenAwake(effectiveSettings?.behavior?.keepScreenAwake == true)
        val latestState = capture.session.state.value
        val cleanupFailed = latestState.cleanupFailure != null || latestState.cleanupSucceeded == false
        if (!cleanupFailed) {
            try {
                service.updateCaptureNotification(attemptId, latestState.isStreaming)
            } catch (cause: Throwable) {
                // The Service may have already closed admission before rethrowing.
                notificationFailure = cause
                log.reportMjpegFailure("Capture.notification", "MJPEG capture notification failed", cause)
                throw cause
            }
        }
        // Clear only the failure present at admission. A later failure, even with the same details, belongs to a different episode.
        if (!capture.processedState.startSucceeded && latestState.startSucceeded && lastFailure === capture.failureAtAdmission) {
            lastFailure = null
        }
        if (latestState.isStopRequested) removeScreenOffStop()
        reportNewSessionFailure(
            capture.processedState.captureFailure, latestState.captureFailure, latestState.startSucceeded,
            isCaptureFailure = true,
        )
        reportNewSessionFailure(
            capture.processedState.cleanupFailure, latestState.cleanupFailure, latestState.startSucceeded,
            isCaptureFailure = false,
        )

        capture.processedState = latestState

        // Media stop can fail before the JPEG subscription finishes.
        if (cleanupFailed) {
            managerHandle.reportTerminalFailure()
            requestModuleShutdown()
            return
        }

        if (latestState.cleanupSucceeded == true) {
            latestObservedSettings?.let { applySettings(it) }
        }
    }

    private fun reportNewSessionFailure(
        previous: MjpegCaptureSession.State.Failure?,
        current: MjpegCaptureSession.State.Failure?,
        engineStartConfirmed: Boolean,
        isCaptureFailure: Boolean,
    ) {
        if (current == null || current === previous) return
        val invalidImageSettings = current.startupProblem == ScreenCaptureProblem.InvalidRequest
        val genericStartup = !engineStartConfirmed && !invalidImageSettings
        lastFailure = RetainedFailure(
            messageWhenStartAvailable = when {
                !isCaptureFailure -> null
                invalidImageSettings -> R.string.mjpeg_error_invalid_image_settings
                else -> R.string.mjpeg_error_capture_failed
            },
            isGenericStartup = genericStartup,
            offersRestart = genericStartup && lastFailure?.isGenericStartup == true,
        )
    }

    private suspend fun applySettings(observed: MjpegSettings.Data) {
        latestObservedSettings = observed
        val previous = effectiveSettings
        val accepted = if (previous == null) observed else editPolicy.resolveForStream(previous, observed)
        effectiveSettings = accepted
        activeCaptureAttempt?.session?.updateKeepScreenAwake(accepted.behavior.keepScreenAwake)

        if (previous?.image != accepted.image) {
            activeCaptureAttempt?.session?.updateImageSettings(accepted.image)
        }

        if (previous == null) {
            startAddressMonitor(accepted.network.filter)
        } else if (previous.network.filter != accepted.network.filter) {
            activeCaptureAttempt?.listenerLostAtElapsedRealtimeMillis = null
            addressMonitor?.updateFilter(accepted.network.filter)
        }

        if (previous != null && previous.network != accepted.network) {
            updateServerPlan()
        }

        // PIN visibility is local UI state and does not change HTTP access.
        val httpConfigurationChanged = previous == null ||
                previous.access.copy(hidePinOnCaptureStart = accepted.access.hidePinOnCaptureStart) != accepted.access ||
                previous.web != accepted.web || previous.behavior.postStopImage != accepted.behavior.postStopImage
        if (httpConfigurationChanged) {
            val applied = if (previous == null) {
                val logoBytes = withContext(Dispatchers.IO) {
                    service.assets.open("mjpeg/screenstream-logo.jpg").use { it.readBytes() }
                }
                http.start(
                    accessSettings = accepted.access,
                    postStopImage = accepted.behavior.postStopImage,
                    webSettings = accepted.web,
                    logoBytes = logoBytes,
                )
            } else {
                http.updateConfiguration(
                    accessSettings = accepted.access,
                    postStopImage = accepted.behavior.postStopImage,
                    webSettings = accepted.web,
                )
            }
            check(applied) { "HTTP rejected observed configuration" }
        }
        updateScreenOffStop()
    }

    private fun registerScreenOffStop(attemptId: StreamingModule.CaptureAttemptId): AndroidScreenOffObserver.RegistrationResult {
        val registration = ScreenOffRegistration(attemptId, Uuid.random())
        val result = screenOffObserver.register(registration.id) {
            enqueue(Event.ScreenOff(registration))
        }
        if (result == AndroidScreenOffObserver.RegistrationResult.Registered) {
            screenOffRegistration = registration
        }
        return result
    }

    private suspend fun updateScreenOffStop() {
        val capture = activeCaptureAttempt
        if (effectiveSettings?.behavior?.stopOnScreenOff != true || capture == null ||
            capture.session.state.value.isStopRequested
        ) {
            removeScreenOffStop()
            return
        }
        if (screenOffRegistration?.attemptId == capture.session.id) return

        val result = try {
            registerScreenOffStop(capture.session.id)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            reportScreenOffFailure(failure)
            stopCapture(capture.session.id, MjpegCaptureSession.StopReason.Error)
            return
        }

        if (result == AndroidScreenOffObserver.RegistrationResult.ScreenOff) {
            stopCapture(capture.session.id, MjpegCaptureSession.StopReason.System)
        }
    }

    private fun removeScreenOffStop() {
        val registration = screenOffRegistration ?: return
        screenOffRegistration = null
        try {
            screenOffObserver.unregister(registration.id)
        } catch (failure: Exception) {
            reportScreenOffFailure(failure)
        }
    }

    private fun reportScreenOffFailure(failure: Exception) {
        if (!failure.sharesCauseWith(lastScreenOffFailure)) {
            lastScreenOffFailure = failure
            log.reportMjpegFailure("ScreenOff", "Could not manage the screen-off receiver", failure)
        }
        lastFailure = RetainedFailure(offersRestart = true)
    }

    private suspend fun refreshLocalNetworkPermission() {
        val granted = RuntimePermission.LocalNetwork.isGranted(service)
        // A newer snapshot can veto a bind before the collector runs. If the address returns
        // immediately, StateFlow may conflate both changes, leaving a permitted row unplanned.
        val permittedCount = selectedAddresses.values.count { it.isAllowed(granted) }
        if (localNetworkPermissionGranted == granted && http.info.value.servers.size == permittedCount) return
        localNetworkPermissionGranted = granted
        updateServerPlan()
    }

    private fun currentAddresses(): Map<IpKey, AddressGroup> {
        val state = addressMonitor?.state?.value ?: return emptyMap()
        return if (state == addressState) selectedAddresses else AddressGroup.groupByIp(state.addresses, selectedAddresses)
    }

    // Process delivered owner losses in order, but never bind or retry an owner already withdrawn
    // from the latest snapshot (including by a synchronous filter edit).
    private fun AddressGroup.isCurrent(current: Map<IpKey, AddressGroup>): Boolean {
        val latest = current[ip] ?: return false
        return latest.retainsInterfacesOf(this) && isAllowed(localNetworkPermissionGranted) && latest.isAllowed(localNetworkPermissionGranted)
    }

    private suspend fun updateServerPlan() {
        val network = effectiveSettings?.network ?: return
        val current = currentAddresses()
        val permitted = selectedAddresses.values.filter { it.isCurrent(current) }
        http.configureServers(permitted, network.httpPort)
    }

    private fun hasAvailableListener(httpInfo: HttpDelivery.Info = http.info.value): Boolean {
        if (!isAdmitted() || httpInfo.fatalCause != null) return false
        val current = currentAddresses()
        return httpInfo.servers.any { server ->
            server.state == HttpDelivery.ServerState.Listening && selectedAddresses[server.ip]?.isCurrent(current) == true
        }
    }

    /** A filter edit starts a new episode. A timeout edit preserves the original loss time. */
    private suspend fun checkListenerLossTimeout(): Long? {
        val capture = activeCaptureAttempt ?: return null
        val currentSettings = effectiveSettings ?: return null
        if (capture.session.state.value.isStopRequested || addressState.isDiscovering || hasAvailableListener()) {
            capture.listenerLostAtElapsedRealtimeMillis = null
            return null
        }

        val now = SystemClock.elapsedRealtime()
        val lostAt = capture.listenerLostAtElapsedRealtimeMillis ?: now.also { capture.listenerLostAtElapsedRealtimeMillis = it }
        val timeoutMillis = currentSettings.behavior.addressLossTimeoutSeconds.seconds.inWholeMilliseconds
        val remainingMillis = lostAt + timeoutMillis - now
        if (remainingMillis > 0L) return remainingMillis

        // Permission or a bind may have recovered while the corresponding event was still queued.
        refreshLocalNetworkPermission()
        if (hasAvailableListener()) {
            capture.listenerLostAtElapsedRealtimeMillis = null
        } else {
            stopCapture(capture.session.id, MjpegCaptureSession.StopReason.System)
        }
        return null
    }

    private fun readHttpInfoOrThrow(): HttpDelivery.Info = http.info.value.also { httpInfo -> httpInfo.fatalCause?.let { throw it } }

    private suspend fun updateSlowViewerWarning(httpInfo: HttpDelivery.Info) {
        val session = activeCaptureAttempt?.session
        val state = session?.state?.value
        if (shutdownRequested.get() || effectiveSettings?.behavior?.notifySlowViewers != true ||
            session == null || state == null || !state.isStreaming || state.status != MjpegCaptureSession.State.Status.Active
        ) {
            slowWarningGeneration = null
            slowSampleWatermarkMillis = null
            slowWarningAttemptedInEpisode = false
            return
        }

        val watermark = slowSampleWatermarkMillis
        if (watermark == null || slowWarningGeneration !== state.captureGeneration) {
            // A previous capture generation or eligibility period may still own the sampled client rows.
            slowWarningGeneration = state.captureGeneration
            slowSampleWatermarkMillis = SystemClock.elapsedRealtime()
            slowWarningAttemptedInEpisode = false
            return
        }
        val sampledAt = httpInfo.sampledAtElapsedRealtimeMillis
        if (sampledAt <= watermark) return
        slowSampleWatermarkMillis = sampledAt

        if (httpInfo.clients.none { it.isSlow }) {
            slowWarningAttemptedInEpisode = false
            return
        }
        if (slowWarningAttemptedInEpisode) return
        val lastAttemptAt = lastSlowToastAttemptMillis
        if (lastAttemptAt != null && sampledAt - lastAttemptAt < SLOW_VIEWER_WARNING_COOLDOWN_MILLIS) return

        val attemptedAt = withContext(Dispatchers.Main.immediate) {
            currentCoroutineContext().ensureActive()
            val currentState = session.state.value
            if (shutdownRequested.get() || !currentState.isStreaming || currentState.status != MjpegCaptureSession.State.Status.Active ||
                currentState.captureGeneration !== state.captureGeneration
            ) {
                return@withContext null
            }
            val now = SystemClock.elapsedRealtime()
            try {
                Toast.makeText(service, localizedString(R.string.mjpeg_stream_skipped_frames_warning), Toast.LENGTH_LONG).show()
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                if (!toastFailureReported) {
                    toastFailureReported = true
                    log.w("SlowViewer.toast", "Could not show slow viewer warning: type=${failure.javaClass.name}")
                }
            }
            now
        } ?: return
        slowWarningAttemptedInEpisode = true
        lastSlowToastAttemptMillis = attemptedAt
    }

    private fun publishUi(httpInfo: HttpDelivery.Info, remainingSeconds: Int?) {
        // A completed loop turn with settings has also applied the initial HTTP configuration.
        val currentSettings = effectiveSettings
        val capture = activeCaptureAttempt
        state.value = UiController.State(
            instanceId = instanceId,
            action = captureAction(httpInfo),
            suspensionProblem = capture?.processedState?.suspensionProblem,
            addressServers = selectedAddresses.values.mapAddressServers(
                port = currentSettings?.network?.httpPort,
                servers = httpInfo.servers,
                localNetworkPermissionGranted = localNetworkPermissionGranted,
                appliedToken = http.appliedToken,
            ),
            isDiscovering = addressState.isDiscovering,
            remainingSeconds = remainingSeconds,
            appliedPin = currentSettings?.access?.takeIf { it.pinEnabled }?.pin,
            hidePinOnCapture = capture != null && currentSettings?.access?.hidePinOnCaptureStart == true,
            editPolicy = editPolicy,
            statistics = updateStatistics(httpInfo, SystemClock.elapsedRealtime()),
        )
    }

    private fun updateStatistics(httpInfo: HttpDelivery.Info, nowElapsedRealtimeMillis: Long): UiController.Statistics {
        val session = lastCaptureAttempt?.session
        val sessionStatistics = session?.sessionStatistics
        val active = session?.state?.value?.status == MjpegCaptureSession.State.Status.Active
        return statistics.update(httpInfo, sessionStatistics, active, nowElapsedRealtimeMillis)
    }

    private fun moduleStatus(httpInfo: HttpDelivery.Info = readHttpInfoOrThrow()): StreamingModule.Status {
        val capture = lastCaptureAttempt
        return StreamingModule.Status(
            isStreaming = activeCaptureAttempt?.processedState?.isStreaming == true,
            hasConsumer = httpInfo.hasConsumer,
            captureAttempt = capture?.takeUnless { it.processedState.cleanupSucceeded == true }?.session?.id,
            error = statusError(httpInfo),
        )
    }

    private fun captureAction(httpInfo: HttpDelivery.Info): Action {
        if (isCaptureIdle) return Action.Start(enabled = canStart(httpInfo))
        if (shutdownRequested.get() || effectiveSettings == null) return Action.Busy
        val capture = activeCaptureAttempt ?: return Action.Busy
        val state = capture.processedState
        return if (state.isStreaming || state.status == MjpegCaptureSession.State.Status.Suspended) {
            Action.Stop(capture.session.id)
        } else {
            Action.Busy
        }
    }

    private fun reportStatus(heartbeatAtUptimeMillis: Long, status: StreamingModule.Status = moduleStatus()) {
        managerHandle.reportStatus(status, heartbeatAtUptimeMillis)
        reportedStatus = status
    }

    /**
     * HTTP, address monitoring and platform cleanup run concurrently.
     * Stop the original Service once capture cleanup settles, including when it reports failure.
     */
    private suspend fun cleanUpModule(): Boolean = coroutineScope {
        eventQueue.cancel()

        val httpCleanup = async {
            try {
                http.stop()
                true
            } catch (_: Throwable) {
                false
            }
        }

        val addressMonitorCleanup = async {
            try {
                synchronized(admissionGate) { addressMonitor }?.close()
                true
            } catch (failure: Throwable) {
                log.reportMjpegFailure("Cleanup.addressMonitor", "NetworkAddress monitor cleanup failed", failure)
                false
            }
        }

        val platformCleanup = async {
            val screenOffSucceeded = screenOffObserver.close()
            val captureCleanupSucceeded = try {
                val session = synchronized(admissionGate) { lastCaptureAttempt?.session }
                session?.awaitCleanup() ?: true
            } catch (failure: Throwable) {
                log.reportMjpegFailure("Cleanup.capture", "Capture cleanup failed", failure)
                false
            }

            val serviceSucceeded = try {
                service.stopAndAwaitDestruction()
            } catch (failure: Throwable) {
                log.reportMjpegFailure("Cleanup.service", "Service cleanup failed", failure)
                false
            }

            screenOffSucceeded && captureCleanupSucceeded && serviceSucceeded
        }

        // Join admitted controller operations even after terminal shutdown.
        controllerJob.join()
        val addressMonitorSucceeded = addressMonitorCleanup.await()
        val platformSucceeded = platformCleanup.await()
        val httpSucceeded = httpCleanup.await()
        addressMonitorSucceeded && platformSucceeded && httpSucceeded
    }

    private fun fail(source: FailureSource, cause: Throwable) {
        closeConsentReuse()
        if (shutdownRequested.get()) return
        if (!cause.sharesCauseWith(http.info.value.fatalCause) && !cause.sharesCauseWith(notificationFailure)) {
            log.reportMjpegFailure("fail", "MJPEG controller failed", cause, "source=$source, ")
        }
        try {
            managerHandle.reportTerminalFailure()
        } finally {
            requestModuleShutdown()
        }
    }

    private class RetainedFailure(
        @get:StringRes @param:StringRes val messageWhenStartAvailable: Int? = null,
        val isGenericStartup: Boolean = false,
        val offersRestart: Boolean,
    )

    private class CaptureAttempt(
        val session: MjpegCaptureSession,
        val failureAtAdmission: RetainedFailure?,
    ) {
        var processedState: MjpegCaptureSession.State = session.state.value
        var listenerLostAtElapsedRealtimeMillis: Long? = null
    }

    private sealed interface Event {
        data class Command(val command: UiController.Command) : Event
        data class SettingsObserved(val generation: Long, val settings: MjpegSettings.Data) : Event
        data class AddressStateChanged(val state: NetworkAddressMonitor.State) : Event
        data object Refresh : Event
        data class CaptureChanged(val attemptId: StreamingModule.CaptureAttemptId) : Event
        data class ScreenOff(val registration: ScreenOffRegistration) : Event
        data class ComponentFailed(val source: FailureSource, val cause: Throwable) : Event
    }

    private data class ScreenOffRegistration(val attemptId: StreamingModule.CaptureAttemptId, val id: Uuid)

    private enum class FailureSource { Settings, AddressMonitor, Delivery, Controller }
    private companion object {
        private const val HEARTBEAT_MILLIS: Long = 1_000L
        private const val STOP_WARNING_MILLIS: Long = 3_000L
        private const val SLOW_VIEWER_WARNING_COOLDOWN_MILLIS: Long = 30_000L
    }
}
