package io.screenstream.mjpeg

import android.content.res.Configuration
import android.os.Build
import android.os.SystemClock
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.runtime.Composable
import androidx.core.os.ConfigurationCompat
import io.screenstream.analytics.StreamingSessionAnalyticsFactory
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.core.capture.ScreenCaptureAccess
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.permission.RuntimePermission
import io.screenstream.mjpeg.http.HttpDelivery
import io.screenstream.mjpeg.networkaddress.NetworkAddress
import io.screenstream.mjpeg.networkaddress.NetworkAddressFilter
import io.screenstream.mjpeg.networkaddress.NetworkAddressMonitor
import io.screenstream.mjpeg.screenoff.AndroidScreenOffObserver
import io.screenstream.mjpeg.settings.AccessSettings
import io.screenstream.mjpeg.settings.ImageSettings
import io.screenstream.mjpeg.settings.MjpegSettings
import io.screenstream.mjpeg.ui.MjpegUiController
import io.screenstream.mjpeg.ui.UiController
import io.screenstream.mjpeg.ui.UiController.Action
import io.screenstream.shared.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
import kotlin.time.DurationUnit
import kotlin.uuid.Uuid

/**
 * Serializes commands and settings for one module instance. Start and Stop commands are checked when dequeued.
 * Only live settings apply from capture admission through cleanup. After successful cleanup, the controller
 * reapplies the latest observed settings.
 */
@Factory(binds = [])
internal class MjpegStreamingModuleController(
    @InjectedParam private val managerHandle: StreamingModule.Controller.ManagerHandle,
    @InjectedParam private val service: MjpegStreamingModuleService,
    private val settings: Lazy<MjpegSettings>,
    private val addressMonitor: NetworkAddressMonitor,
    private val captureAccess: ScreenCaptureAccess,
    private val http: HttpDelivery,
    private val analyticsFactory: StreamingSessionAnalyticsFactory,
    private val engineFactory: MjpegEngineFactory = DefaultMjpegEngineFactory,
) : StreamingModule.Controller, KoinComponent {
    private val log: Logger by inject { parametersOf(this) }

    override val instanceId: StreamingModule.InstanceId = managerHandle.instanceId

    private val controllerJob = SupervisorJob()
    private val controllerScope = CoroutineScope(controllerJob + Dispatchers.Default)
    private val screenOffObserver = AndroidScreenOffObserver(service)
    private val uiController = MjpegUiController(
        instanceId = instanceId,
        onUiCommand = { enqueue(Event.Command(it)) },
        settings = settings,
    )

    @get:VisibleForTesting(otherwise = VisibleForTesting.NONE)
    internal val state: StateFlow<UiController.State>
        get() = uiController.state

    private val eventQueue = Channel<Event>(Channel.UNLIMITED)
    private val shutdownRequested = AtomicBoolean(false)

    // Admission and terminal shutdown share this gate so cleanup cannot miss a newly created owner.
    // Retain the last admitted attempt even after its cleanup finishes.
    private val captureAdmissionGate = Any()
    private var lastCaptureAttempt: CaptureAttempt? = null

    // A terminal component failure can precede its queued event and the shutdown request.
    private val consentReuseGate = Any()
    private var consentReuseClosed = false

    // Only the event loop mutates these module facts and each attempt's processed state.
    private var effectiveSettings: MjpegSettings.Data? = null
    private var latestObservedSettings: MjpegSettings.Data? = null
    private var lastFailure: MjpegCaptureSession.State.Failure? = null

    private var addressState: NetworkAddressMonitor.State = NetworkAddressMonitor.State.NotStarted
    private var selectedAddresses: List<NetworkAddress> = emptyList()
    private var screenOffRegistration: ScreenOffRegistration? = null

    private var slowWarningGeneration: Any? = null
    private var slowSampleWatermarkMillis: Long? = null
    private var slowWarningAttemptedInEpisode = false
    private var lastSlowToastAttemptMillis: Long? = null

    private var previousHttpSample: HttpDelivery.Info? = null
    private var outgoingBytesPerSecond: Double? = null
    private var clientBytesPerSecond: Map<Long, Double> = emptyMap()

    private val statisticsHistory = ArrayDeque<UiController.HistoryPoint>()
    private var historySnapshot: List<UiController.HistoryPoint> = emptyList()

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
            val stoppingSince = capture.stopObservedAtElapsedRealtimeMillis ?: return false
            return capture.session.state.value.cleanupSucceeded != true &&
                    SystemClock.elapsedRealtime() - stoppingSince >= STOP_WARNING_MILLIS
        }

    private fun statusError(delivery: HttpDelivery.Info): StreamingModule.Status.Error? = when {
        lastFailure?.startupProblem == ScreenCaptureProblem.InvalidRequest && isCaptureIdle && hasAvailableListener(delivery) -> {
            StreamingModule.Status.Error(localizedString(R.string.mjpeg_error_start_invalid_request))
        }

        lastFailure != null -> StreamingModule.Status.Error()
        isStopDelayed -> StreamingModule.Status.Error(localizedString(R.string.mjpeg_stream_stop_delayed))
        else -> null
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
                val session = synchronized(captureAdmissionGate) { lastCaptureAttempt?.session }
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
        uiController.Content(layout)
    }

    private fun enqueue(event: Event) {
        if (event is Event.ComponentFailed) closeConsentReuse()
        if (!shutdownRequested.get()) eventQueue.trySend(event)
    }

    private fun closeConsentReuse() = synchronized(consentReuseGate) {
        consentReuseClosed = true
    }

    private fun saveConsentIfAdmitted(grant: ScreenCaptureAccess.Grant) = synchronized(consentReuseGate) {
        if (consentReuseClosed || !managerHandle.isAdmitted() || http.info.value.fatalCause != null) return@synchronized
        when (addressMonitor.state.value) {
            NetworkAddressMonitor.State.Failed, NetworkAddressMonitor.State.Closed -> return@synchronized
            else -> captureAccess.saveConsentForReuse(grant)
        }
    }

    private fun isAdmitted(): Boolean = !shutdownRequested.get() && managerHandle.isAdmitted()

    private fun observeInputs() {
        settings.value.data
            .onStart {
                if (!isAdmitted()) return@onStart
                settings.value.updateData {
                    if (access.pinEnabled && access.pinPolicy == AccessSettings.PinPolicy.NewOnModuleStart) {
                        copy(access = access.withGeneratedPin())
                    } else this
                }
            }
            .onEach { enqueue(Event.SettingsObserved(it)) }
            .catch { enqueue(Event.ComponentFailed(FailureSource.Settings, it)) }
            .launchIn(controllerScope)

        addressMonitor.state
            .onEach { enqueue(Event.AddressStateChanged(it)) }
            .catch { enqueue(Event.ComponentFailed(FailureSource.AddressMonitor, it)) }
            .launchIn(controllerScope)

        http.info
            .distinctUntilChanged { previous, current ->
                previous.servers == current.servers && previous.hasConsumer == current.hasConsumer && previous.fatalCause === current.fatalCause
            }
            .onEach { enqueue(Event.Refresh) }
            .catch { enqueue(Event.ComponentFailed(FailureSource.Delivery, it)) }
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

                val addressLossDelayMillis = checkAddressLossTimeout()
                val heartbeatDelayMillis = (nextHeartbeatAtUptimeMillis - SystemClock.uptimeMillis()).coerceAtLeast(0L)
                val waitMillis = minOf(heartbeatDelayMillis, addressLossDelayMillis ?: Long.MAX_VALUE)
                val event: Event = select {
                    eventQueue.onReceive { it }
                    onTimeout(waitMillis.milliseconds) { Event.Refresh }
                }
                if (!isAdmitted()) break

                handleEvent(event)

                if (shutdownRequested.get()) break
                publishCurrentState()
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
                UiController.Command.Start -> startCapture()
                is UiController.Command.Stop -> stopCapture(command.attempt, MjpegCaptureSession.StopReason.User)
                is UiController.Command.RetryServer -> http.retryServer(command.serverId)
            }

            is Event.SettingsObserved -> applySettings(event.settings)
            is Event.AddressStateChanged -> {
                check(event.state != NetworkAddressMonitor.State.Closed && event.state != NetworkAddressMonitor.State.Failed) {
                    "NetworkAddress monitor stopped while controller is open"
                }
                addressState = event.state
                updateServerPlan()
            }

            Event.Refresh -> Unit
            is Event.ScreenOff -> {
                if (event.registration == screenOffRegistration && effectiveSettings?.behavior?.stopOnScreenOff == true) {
                    stopCapture(event.registration.attempt, MjpegCaptureSession.StopReason.System)
                }
            }

            is Event.CaptureChanged -> reconcileCapture(event.attempt)
            is Event.ComponentFailed -> fail(event.source, event.cause)
        }
    }

    private suspend fun publishCurrentState() {
        val delivery = readDeliveryOrThrow()
        updateSlowViewerWarning(delivery)
        publishUi(delivery)
        val status = moduleStatus(delivery)
        if (status != reportedStatus) reportStatus(SystemClock.uptimeMillis(), status)
    }

    private fun startCapture() {
        val acceptedSettings = effectiveSettings ?: return
        if (!isCaptureIdle || !hasAvailableListener()) return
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
        synchronized(captureAdmissionGate) {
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

    private suspend fun stopCapture(attempt: StreamingModule.CaptureAttemptId, reason: MjpegCaptureSession.StopReason) {
        val capture = activeCaptureAttempt ?: return
        if (capture.session.id != attempt) return

        capture.addressLoss = null
        capture.stopObservedAtElapsedRealtimeMillis = capture.stopObservedAtElapsedRealtimeMillis ?: SystemClock.elapsedRealtime()
        capture.session.requestStop(reason)
        removeScreenOffStop()
        reconcileCapture(attempt)
    }

    private suspend fun reconcileCapture(attempt: StreamingModule.CaptureAttemptId) {
        val capture = activeCaptureAttempt ?: return
        if (capture.session.id != attempt) return

        capture.session.updateKeepScreenAwake(effectiveSettings?.behavior?.keepScreenAwake == true)
        val latestState = capture.session.state.value
        val cleanupFailed = latestState.cleanupFailure != null || latestState.cleanupSucceeded == false
        if (!cleanupFailed) service.updateCaptureNotification(attempt, latestState.isStreaming)
        // Clear only the failure present at admission. A later failure, even with the same details, belongs to a different episode.
        if (!capture.processedState.startSucceeded && latestState.startSucceeded && lastFailure === capture.failureAtAdmission) {
            lastFailure = null
        }
        capture.stopObservedAtElapsedRealtimeMillis = when {
            latestState.cleanupSucceeded != null -> null
            latestState.isStopRequested -> capture.stopObservedAtElapsedRealtimeMillis ?: SystemClock.elapsedRealtime()
            else -> null
        }
        if (latestState.isStopRequested) removeScreenOffStop()
        reportNewSessionFailure(attempt, capture.processedState.captureFailure, latestState.captureFailure, latestState.startSucceeded)
        reportNewSessionFailure(attempt, capture.processedState.cleanupFailure, latestState.cleanupFailure, latestState.startSucceeded)

        if (latestState.cleanupSucceeded != null) capture.addressLoss = null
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
        attempt: StreamingModule.CaptureAttemptId,
        previous: MjpegCaptureSession.State.Failure?,
        current: MjpegCaptureSession.State.Failure?,
        engineStartConfirmed: Boolean,
    ) {
        if (current == null || current === previous) return
        log.e(current.stage, "Capture failed: $attempt, engineStartConfirmed=$engineStartConfirmed", current.cause)
        lastFailure = current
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

        if (previous == null) addressMonitor.start()

        if (previous?.network != accepted.network) {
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

    private fun registerScreenOffStop(attempt: StreamingModule.CaptureAttemptId): AndroidScreenOffObserver.RegistrationResult {
        val registration = ScreenOffRegistration(attempt, Uuid.random())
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
        if (screenOffRegistration?.attempt == capture.session.id) return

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
        log.e("ScreenOff", "Could not manage the screen-off receiver", failure)
        lastFailure = MjpegCaptureSession.State.Failure("ScreenOff", failure)
    }

    private suspend fun refreshLocalNetworkPermission() {
        val granted = RuntimePermission.LocalNetwork.isGranted(service)
        if (localNetworkPermissionGranted == granted) return
        localNetworkPermissionGranted = granted
        updateServerPlan()
    }

    private fun isAddressAllowed(address: NetworkAddress): Boolean = !address.requiresLocalNetworkPermission || localNetworkPermissionGranted

    /** Keep all selected addresses for the UI and pass only permitted addresses to HTTP. */
    private suspend fun updateServerPlan() {
        val network = effectiveSettings?.network ?: return
        val observed = addressState as? NetworkAddressMonitor.State.Observed
        if (observed != null) selectedAddresses = observed.inventory.select(network.filter)
        val allowedAddresses = selectedAddresses.filter(::isAddressAllowed)
        http.configureServers(addresses = allowedAddresses, port = network.httpPort)
    }

    /**
     * Returns the remaining delay in milliseconds, or null when no timer is pending.
     * If the selection stays empty, changing the filter restarts the timer. Timeout edits preserve its start.
     */
    private suspend fun checkAddressLossTimeout(): Long? {
        val capture = activeCaptureAttempt ?: return null
        val currentSettings = effectiveSettings
        val captureState = capture.session.state.value
        if (captureState.isStopRequested || currentSettings == null ||
            addressState !is NetworkAddressMonitor.State.Observed || selectedAddresses.isNotEmpty()
        ) {
            capture.addressLoss = null
            return null
        }

        val now = SystemClock.elapsedRealtime()
        val filter = currentSettings.network.filter
        val episode = capture.addressLoss?.takeIf { it.filter == filter }
            ?: AddressLossEpisode(filter = filter, observedAtElapsedRealtimeMillis = now)
        capture.addressLoss = episode

        val timeoutMillis = currentSettings.behavior.addressLossTimeoutSeconds.seconds.inWholeMilliseconds
        val remainingMillis = episode.observedAtElapsedRealtimeMillis + timeoutMillis - now
        if (remainingMillis > 0L) return remainingMillis

        // Check the latest snapshot in case recovery is still queued.
        val current = addressMonitor.state.value as? NetworkAddressMonitor.State.Observed
        if (current == null || current.inventory.select(filter).isNotEmpty()) {
            capture.addressLoss = null
            return null
        }
        stopCapture(capture.session.id, MjpegCaptureSession.StopReason.System)
        return null
    }

    /** Start requires a listener on the configured port whose address is allowed in both the processed and current selections. */
    private fun hasAvailableListener(delivery: HttpDelivery.Info = http.info.value): Boolean {
        val network = effectiveSettings?.network ?: return false
        val observed = addressMonitor.state.value as? NetworkAddressMonitor.State.Observed ?: return false
        val currentAddresses = observed.inventory.select(network.filter)
        return isAdmitted() &&
                delivery.servers.any { listener ->
                    listener.state == HttpDelivery.ServerState.Listening && listener.port == network.httpPort &&
                            currentAddresses.any { it.id == listener.address.id && isAddressAllowed(it) } &&
                            selectedAddresses.any { it.id == listener.address.id && isAddressAllowed(it) }
                }
    }

    private fun readDeliveryOrThrow(): HttpDelivery.Info = http.info.value.also { delivery -> delivery.fatalCause?.let { throw it } }

    private suspend fun updateSlowViewerWarning(delivery: HttpDelivery.Info) {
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
        val sampledAt = delivery.sampledAtElapsedRealtimeMillis
        if (sampledAt <= watermark) return
        slowSampleWatermarkMillis = sampledAt

        if (delivery.clients.none { it.isSlow }) {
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
                log.e("SlowViewer.toast", "Could not show slow viewer warning", failure)
            }
            now
        } ?: return
        slowWarningAttemptedInEpisode = true
        lastSlowToastAttemptMillis = attemptedAt
    }

    private fun publishUi(delivery: HttpDelivery.Info) {
        // A completed loop turn with settings has also applied the initial HTTP configuration.
        val currentSettings = effectiveSettings
        val capture = activeCaptureAttempt
        uiController.update(
            action = captureAction(delivery),
            suspensionProblem = capture?.processedState?.suspensionProblem,
            selectedAddresses = selectedAddresses,
            appliedPort = currentSettings?.network?.httpPort,
            servers = delivery.servers,
            localNetworkPermissionGranted = localNetworkPermissionGranted,
            appliedToken = http.appliedToken,
            appliedPin = currentSettings?.access?.takeIf { it.pinEnabled }?.pin,
            hidePinOnCapture = capture != null && currentSettings?.access?.hidePinOnCaptureStart == true,
            editPolicy = editPolicy,
            statistics = updateStatistics(delivery, SystemClock.elapsedRealtime()),
        )
    }

    private fun updateStatistics(delivery: HttpDelivery.Info, nowElapsedRealtimeMillis: Long): UiController.Statistics {
        updateHttpRates(delivery)

        val session = lastCaptureAttempt?.session
        val sessionStatistics = session?.sessionStatistics
        val fps = sessionStatistics?.currentFps?.takeIf { session.state.value.status == MjpegCaptureSession.State.Status.Active }
        updateHistory(nowElapsedRealtimeMillis, fps)

        return UiController.Statistics(
            currentFps = fps,
            outgoingBytesPerSecond = outgoingBytesPerSecond,
            clients = delivery.clients,
            clientBytesPerSecond = clientBytesPerSecond,
            sessionStatistics = sessionStatistics,
            history = historySnapshot,
        )
    }

    private fun updateHttpRates(delivery: HttpDelivery.Info) {
        val sampledAt = delivery.sampledAtElapsedRealtimeMillis
        val previous = previousHttpSample
        if (sampledAt > 0L && sampledAt != previous?.sampledAtElapsedRealtimeMillis) {
            val elapsedMillis = if (previous == null) 0L else sampledAt - previous.sampledAtElapsedRealtimeMillis
            outgoingBytesPerSecond = previous?.let { byteRate(delivery.completedJpegBytes, it.completedJpegBytes, elapsedMillis) }
            val previousClients = previous?.clients?.associateBy { it.id }.orEmpty()
            clientBytesPerSecond = buildMap {
                for (client in delivery.clients) {
                    val previousClient = previousClients[client.id] ?: continue
                    val rate = byteRate(client.completedJpegBytes, previousClient.completedJpegBytes, elapsedMillis) ?: continue
                    put(client.id, rate)
                }
            }
            previousHttpSample = delivery
        }
    }

    private fun updateHistory(nowElapsedRealtimeMillis: Long, fps: Double?) {
        val intervalMillis = UiController.Statistics.HISTORY_INTERVAL.inWholeMilliseconds
        val historyMillis = UiController.Statistics.HISTORY_DURATION.inWholeMilliseconds
        val lastPoint = statisticsHistory.lastOrNull()
        var historyChanged = false
        if (lastPoint == null || lastPoint.atElapsedRealtimeMillis / intervalMillis != nowElapsedRealtimeMillis / intervalMillis) {
            statisticsHistory.addLast(UiController.HistoryPoint(nowElapsedRealtimeMillis, fps, outgoingBytesPerSecond))
            historyChanged = true
        } else if (lastPoint.fps != fps || lastPoint.outgoingBytesPerSecond != outgoingBytesPerSecond) {
            statisticsHistory[statisticsHistory.lastIndex] = UiController.HistoryPoint(nowElapsedRealtimeMillis, fps, outgoingBytesPerSecond)
            historyChanged = true
        }
        while (statisticsHistory.isNotEmpty() &&
            (statisticsHistory.first().atElapsedRealtimeMillis <= nowElapsedRealtimeMillis - historyMillis ||
                    statisticsHistory.size > historyMillis / intervalMillis)
        ) {
            statisticsHistory.removeFirst()
            historyChanged = true
        }
        if (historyChanged) historySnapshot = statisticsHistory.toList()
    }

    private fun byteRate(currentBytes: Long, previousBytes: Long, elapsedMillis: Long): Double? =
        if (elapsedMillis > 0L && currentBytes >= previousBytes) {
            (currentBytes - previousBytes).toDouble() / elapsedMillis.milliseconds.toDouble(DurationUnit.SECONDS)
        } else null

    private fun moduleStatus(delivery: HttpDelivery.Info = readDeliveryOrThrow()): StreamingModule.Status {
        val capture = lastCaptureAttempt
        return StreamingModule.Status(
            isStreaming = activeCaptureAttempt?.processedState?.isStreaming == true,
            hasConsumer = delivery.hasConsumer,
            captureAttempt = capture?.takeUnless { it.processedState.cleanupSucceeded == true }?.session?.id,
            error = statusError(delivery),
        )
    }

    private fun captureAction(delivery: HttpDelivery.Info): Action {
        if (isCaptureIdle) return Action.Start(enabled = hasAvailableListener(delivery))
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
                addressMonitor.close()
                true
            } catch (failure: Throwable) {
                log.e("Cleanup.addressMonitor", "NetworkAddress monitor cleanup failed", failure)
                false
            }
        }

        val platformCleanup = async {
            val screenOffSucceeded = screenOffObserver.close()
            val captureCleanupSucceeded = try {
                val session = synchronized(captureAdmissionGate) { lastCaptureAttempt?.session }
                session?.awaitCleanup() ?: true
            } catch (failure: Throwable) {
                log.e("Cleanup.capture", "Capture cleanup failed", failure)
                false
            }

            val serviceSucceeded = try {
                service.stopAndAwaitDestruction()
            } catch (failure: Throwable) {
                log.e("Cleanup.service", "Service cleanup failed", failure)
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
        if (cause !== http.info.value.fatalCause) log.e("fail", "Controller failed: $source", cause)
        try {
            managerHandle.reportTerminalFailure()
        } finally {
            requestModuleShutdown()
        }
    }

    private class CaptureAttempt(
        val session: MjpegCaptureSession,
        val failureAtAdmission: MjpegCaptureSession.State.Failure?,
    ) {
        var processedState: MjpegCaptureSession.State = session.state.value
        var addressLoss: AddressLossEpisode? = null
        var stopObservedAtElapsedRealtimeMillis: Long? = null
    }

    private sealed interface Event {
        data class Command(val command: UiController.Command) : Event
        data class SettingsObserved(val settings: MjpegSettings.Data) : Event
        data class AddressStateChanged(val state: NetworkAddressMonitor.State) : Event
        data object Refresh : Event
        data class CaptureChanged(val attempt: StreamingModule.CaptureAttemptId) : Event
        data class ScreenOff(val registration: ScreenOffRegistration) : Event
        data class ComponentFailed(val source: FailureSource, val cause: Throwable) : Event
    }

    private data class AddressLossEpisode(val filter: NetworkAddressFilter, val observedAtElapsedRealtimeMillis: Long)

    private data class ScreenOffRegistration(val attempt: StreamingModule.CaptureAttemptId, val id: Uuid)

    private enum class FailureSource { Settings, AddressMonitor, Delivery, Controller }
    private companion object {
        private const val HEARTBEAT_MILLIS: Long = 1_000L
        private const val STOP_WARNING_MILLIS: Long = 3_000L
        private const val SLOW_VIEWER_WARNING_COOLDOWN_MILLIS: Long = 30_000L
    }
}
