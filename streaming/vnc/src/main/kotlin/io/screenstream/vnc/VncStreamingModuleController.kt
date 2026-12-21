package io.screenstream.vnc

import android.content.Context
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.SystemClock
import android.util.Size
import android.view.Display
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.runtime.Composable
import androidx.core.os.ConfigurationCompat
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.CaptureMetricsSource
import io.screenstream.capture.vnc.VncEncoder
import io.screenstream.capture.vnc.VncLogo
import io.screenstream.core.capture.ScreenCaptureAccess
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.networkaddress.NetworkAddressFilter
import io.screenstream.core.networkaddress.NetworkAddressMonitor
import io.screenstream.shared.logging.Logger
import io.screenstream.vnc.access.VncIdentityRecovery
import io.screenstream.vnc.access.VncTlsIdentity
import io.screenstream.vnc.access.VncTlsIdentity.LoadResult
import io.screenstream.vnc.access.VncTlsIdentity.Loaded
import io.screenstream.vnc.access.VncTlsIdentity.Loss
import io.screenstream.vnc.access.VncTlsIdentity.Retry
import io.screenstream.vnc.access.VncTlsIdentity.Unavailable
import io.screenstream.vnc.server.VncServer
import io.screenstream.vnc.settings.AccessProfile
import io.screenstream.vnc.settings.VncSettings
import io.screenstream.vnc.settings.VncSettings.EditPolicy
import io.screenstream.vnc.ui.UiController
import io.screenstream.vnc.ui.UiController.Action
import io.screenstream.vnc.ui.VncContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import org.koin.core.annotation.Factory
import org.koin.core.annotation.InjectedParam
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.koin.core.parameter.parametersOf
import java.io.IOException
import java.util.EnumMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * One controller per service opening. The event loop serializes commands, settings observations,
 * identity results and UI publication. Shutdown bypasses the queue and retains the capture attempt,
 * server and address monitor until each has finished cleanup.
 */
@Factory(binds = [])
internal class VncStreamingModuleController(
    @InjectedParam private val managerHandle: StreamingModule.Controller.ManagerHandle,
    @InjectedParam private val service: VncStreamingModuleService,
    private val settings: Lazy<VncSettings>,
    private val captureAccess: ScreenCaptureAccess,
    private val monitorFactory: (Context, NetworkAddressFilter) -> NetworkAddressMonitor = NetworkAddressMonitor.Companion::create,
) : StreamingModule.Controller, UiController, KoinComponent {
    private val log: Logger by inject { parametersOf(this) }

    override val instanceId: StreamingModule.InstanceId = managerHandle.instanceId
    override val state: StateFlow<UiController.State>
        field = MutableStateFlow(UiController.State())

    private sealed interface Event {
        data object ModeSettingsInitialized : Event
        data object Refresh : Event
        class Addresses(val state: NetworkAddressMonitor.State) : Event
        data object ServerSnapshotChanged : Event
        data object Start : Event
        class RetryListener(val address: UiController.Address) : Event
        class ListenerRetried(val revision: Long) : Event
        class Stop(val id: StreamingModule.CaptureAttemptId) : Event
        class CaptureCleanupFinished(val attempt: VncCaptureAttempt, val success: Boolean) : Event
        class DisplaySize(val size: Size?) : Event
        class IdentityChecked(val request: IdentityRequest, val result: LoadResult?) : Event
        class IdentityUnavailable(val source: VncTlsIdentity, val failure: Unavailable) : Event
        class SettingsObserved(val generation: Long, val data: VncSettings.Data) : Event
        sealed class Edit(val result: CompletableDeferred<Boolean>, val changesSetup: Boolean) : Event {
            class Settings(
                val transform: VncSettings.Data.() -> VncSettings.Data,
                changesSetup: Boolean,
                result: CompletableDeferred<Boolean>,
            ) : Edit(result, changesSetup)

            class RegenerateCertificate(result: CompletableDeferred<Boolean>) : Edit(result, changesSetup = true)
        }

        data object LiveSaveFinished : Event
        class SetupSaveFinished(val success: Boolean) : Event
    }

    private class TerminalFailure(val source: String, cause: Throwable? = null) : IllegalStateException("VNC module failed", cause)

    private class IdentityRequest(
        val current: VncTlsIdentity?,
        val edit: Event.Edit.RegenerateCertificate?,
        confirmedLoss: Loss?,
        val startSettings: VncSettings.Data?,
        val generation: Long,
    ) {
        var gatedRetry: Job? = null
        val mayWrite = edit != null || confirmedLoss != null
    }

    private val events = Channel<Event>(Channel.UNLIMITED)
    private val serverRefreshPending = AtomicBoolean()
    private val moduleJob = SupervisorJob()
    private val scope = CoroutineScope(moduleJob + Dispatchers.Default)
    private val closing = AtomicBoolean()
    private val listeners = VncListenerCoordinator(service)

    @Volatile
    private var addressMonitor: NetworkAddressMonitor? = null
    private val statistics = VncStatistics()
    private val lastWarningAtElapsedMillis = EnumMap<VncServer.Warning, Long>(VncServer.Warning::class.java)

    // Recheck admission under this gate. Shutdown sets closing first, so it either finds the
    // installed resource or prevents installation. Keep blocking I/O outside.
    private val admissionGate = Any()

    // The first terminal failure, service destruction or shutdown closes consent reuse.
    private val consentReuseGate = Any()
    private var consentReuseClosed = false

    @Volatile
    private var server: VncServer? = null
    private var attempt: VncCaptureAttempt? = null
    private val cleanupResult = CoroutineScope(Dispatchers.Default).async(start = CoroutineStart.LAZY) { cleanUpModule() }

    @Volatile
    private var resourceCleanupFailed = false

    // The transaction checks this reservation on the storage worker before committing.
    @Volatile
    private var setupEdit: Event.Edit? = null

    private var settingsObservation: Job? = null
    private var settingsGeneration = 0L
    private val saveFailureReported = AtomicBoolean()
    private var pendingLiveSaves = 0
    private var awaitingSettingsAfterLiveSave = false
    private var awaitingSettingsAfterSetupSave = false
    private var setupEditSucceeded: Boolean? = null
    private var latestObservedSettings: VncSettings.Data? = null
    private var effectiveSettings: VncSettings.Data? = null

    private val cleanupFailures = VncCleanupFailures { log }
    private val recovery = VncIdentityRecovery(logger = { log }) { error -> cleanupFailures.report("identityObserver", error) }
    private var identityRequest: IdentityRequest? = null
    private var lastCaptureFailure: VncCaptureAttempt.Failure? = null
    private var consecutiveGenericStartupFailures = 0
    private var lastStatus: StreamingModule.Status? = null

    private fun isAdmitted(): Boolean = !closing.get() && managerHandle.isAdmitted()

    override fun startModule() {
        if (!isAdmitted()) return requestModuleShutdown()
        // Report before the first worker dispatch so startup does not depend on storage or platform latency.
        reportStatus(hasConsumer = false, heartbeat = true)
        scope.launch {
            try {
                coroutineScope {
                    launch(Dispatchers.IO) { observeDisplay() }
                    launch(Dispatchers.IO) { openServer() }
                    launch(Dispatchers.IO) { initializeSettings() }
                    checkIdentity()
                    // Report before coroutineScope waits for potentially blocking display cleanup.
                    try {
                        runEventLoop()
                    } catch (failure: TerminalFailure) {
                        if (isAdmitted()) reportTerminalFailure(failure.source, failure.cause)
                    } catch (failure: Exception) {
                        if (isAdmitted()) reportTerminalFailure(if (failure is CancellationException) "module" else "eventLoop", failure)
                    } finally {
                        requestModuleShutdown()
                    }
                }
            } catch (failure: Exception) {
                if (isAdmitted()) reportTerminalFailure("module", failure)
            } finally {
                requestModuleShutdown()
            }
        }
    }

    private suspend fun initializeSettings() {
        try {
            // If invalid saved settings are replaced with defaults, activation enables
            // VncAuth with a new password, even if TLS was selected before.
            settings.value.updateData(policy = {
                check(isAdmitted())
                EditPolicy.All
            }) {
                copy(access = access.withRotatedAutomaticPasswords())
            }
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw IllegalStateException("VNC settings activation cancelled", cancelled)
        }
        events.trySend(Event.ModeSettingsInitialized)
    }

    private suspend fun openServer() {
        val parallelism = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
        val logo = decodeLogo()
        if (!isAdmitted()) return
        val createdEncoder = VncEncoder(parallelism, logo)
        var createdServer: VncServer? = null
        var installed = false
        try {
            val transport = VncServer(createdEncoder, cleanupFailures::report, log, ::showViewerWarning)
            createdServer = transport
            synchronized(admissionGate) {
                if (!isAdmitted()) return
                server = transport
                installed = true
            }
            transport.snapshot.collect {
                if (serverRefreshPending.compareAndSet(false, true)) events.trySend(Event.ServerSnapshotChanged)
            }
        } finally {
            if (!installed) {
                try {
                    releaseResource("encoder") { createdEncoder.close() }
                } finally {
                    withContext(NonCancellable) { releaseResource("server") { createdServer?.stop() } }
                }
            }
        }
    }

    // Joining moduleJob waits for children but does not report failed releases. Preserve those failures for awaitCleanup().
    private inline fun releaseResource(step: String, release: () -> Unit) {
        try {
            release()
        } catch (failure: Throwable) {
            resourceCleanupFailed = true
            cleanupFailures.report(step, failure)
            throw failure
        }
    }

    private fun decodeLogo(): VncLogo {
        val bitmap = checkNotNull(BitmapFactory.decodeResource(service.resources, R.drawable.vnc_logo))
        val width: Int
        val height: Int
        val argb: IntArray
        try {
            width = bitmap.width
            height = bitmap.height
            argb = IntArray(width * height)
            bitmap.getPixels(argb, 0, width, 0, 0, width, height)
        } finally {
            bitmap.recycle()
        }
        return VncLogo(width, height, argb, Color.BLACK)
    }

    private suspend fun observeDisplay() {
        val subscription = try {
            val display = service.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY) ?: return
            CaptureMetricsSource.fromDisplay(service, display).subscribe(object : CaptureMetricsSource.Observer {
                override fun onMetricsChanged(metrics: CaptureMetrics?) {
                    events.trySend(Event.DisplaySize(metrics?.let { Size(it.widthPx, it.heightPx) }))
                }

                override fun onComplete() = onMetricsChanged(null)
                override fun onFailure(cause: Throwable) = onMetricsChanged(null)
            })
        } catch (_: Exception) {
            return // Resource metrics remain available as a fallback.
        }
        try {
            awaitCancellation()
        } finally {
            releaseResource("display") { subscription.close() }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun runEventLoop() {
        var nextHeartbeatUptimeMillis = SystemClock.uptimeMillis() + HEARTBEAT_INTERVAL.inWholeMilliseconds
        while (isAdmitted()) {
            currentCoroutineContext().ensureActive()
            // Check expired listener loss first. An overdue heartbeat can share a turn with a queued command.
            // Heartbeat uses uptime. Listener loss includes time asleep.
            val addressWaitMillis = listeners.millisUntilAddressCheck()
            val event = if (addressWaitMillis <= 0) null else select<Event?> {
                events.onReceiveCatching { it.getOrNull() }
                val wait = minOf(addressWaitMillis, nextHeartbeatUptimeMillis - SystemClock.uptimeMillis()).milliseconds
                onTimeout(wait) { null }
            }
            if (!isAdmitted()) return
            val now = SystemClock.uptimeMillis()
            val heartbeat = now >= nextHeartbeatUptimeMillis
            if (heartbeat) {
                nextHeartbeatUptimeMillis = now + HEARTBEAT_INTERVAL.inWholeMilliseconds
                listeners.refreshPermission()
            }
            if (isDiscoveryStopped()) throw TerminalFailure("discovery")
            handleEvent(event)
            refresh(heartbeat)
        }
    }

    private fun isDiscoveryStopped(): Boolean = addressMonitor?.state?.value?.isClosed == true

    private fun handleEvent(event: Event?) {
        when (event) {
            null, Event.Refresh -> Unit
            is Event.Addresses -> listeners.onAddresses(event.state)
            is Event.RetryListener -> {
                val transport = server ?: return
                val monitor = addressMonitor ?: return
                listeners.retryListener(transport, monitor, event.address) { revision -> events.trySend(Event.ListenerRetried(revision)) }
            }

            is Event.ListenerRetried -> server?.snapshot?.value?.let { snapshot ->
                // Preserve the TLS key check only for a retry accepted under the current setup.
                if (snapshot.appliedRevision == event.revision && listeners.isApplied(snapshot)) checkIdentity(retry = true)
            }

            // Clear before refresh reads the snapshot so concurrent changes can enqueue another wake.
            Event.ServerSnapshotChanged -> serverRefreshPending.set(false)
            Event.ModeSettingsInitialized -> restartSettingsObservation()
            Event.Start -> startCapture()
            is Event.Stop -> attempt?.takeIf { it.id == event.id }?.requestStop(byUser = true)
            is Event.CaptureCleanupFinished -> finishCapture(event)
            is Event.DisplaySize -> listeners.updateDisplay(event.size)
            is Event.IdentityChecked -> applyIdentityCheck(event)
            is Event.IdentityUnavailable -> recovery.onUnavailable(event.source, event.failure)
            is Event.SettingsObserved -> applySettings(event)
            is Event.Edit -> beginEdit(event)
            Event.LiveSaveFinished -> {
                pendingLiveSaves--
                if (pendingLiveSaves == 0) {
                    // A live edit can change the address filter. Start needs a post-save observation.
                    awaitingSettingsAfterLiveSave = true
                    restartSettingsObservation()
                }
            }

            is Event.SetupSaveFinished -> {
                // Even a save reported as failed may have committed. Ignore queued observations
                // and wait for a new collection before clearing the setup reservation.
                setupEditSucceeded = event.success
                awaitingSettingsAfterSetupSave = true
                restartSettingsObservation()
            }
        }
    }

    private fun finishCapture(event: Event.CaptureCleanupFinished) {
        if (event.attempt !== attempt) return
        if (!event.success) throw TerminalFailure("captureCleanup")
        // A confirmed start can stop before the loop reports it as streaming.
        // Cancelled or denied consent leaves the previous failure and its recovery actions intact.
        val failure = event.attempt.failure
        if (event.attempt.startupConfirmed || failure != null) {
            if (!event.attempt.startupConfirmed && failure == VncCaptureAttempt.Failure.Generic) {
                consecutiveGenericStartupFailures++
            } else {
                consecutiveGenericStartupFailures = 0
            }
            lastCaptureFailure = failure
        }
        statistics.finishCapture(event.attempt)
        synchronized(admissionGate) { attempt = null }
        latestObservedSettings?.let(::acceptSettings)
    }

    private fun applySettings(event: Event.SettingsObserved) {
        if (event.generation != settingsGeneration) return
        latestObservedSettings = event.data
        awaitingSettingsAfterLiveSave = false
        awaitingSettingsAfterSetupSave = false
        val current = effectiveSettings
        val accepted = if (current != null && attempt != null) {
            EditPolicy.LiveOnly.resolveForStream(current, event.data)
        } else {
            event.data
        }
        acceptSettings(accepted)
        attempt?.update(accepted)
    }

    private fun acceptSettings(data: VncSettings.Data) {
        val previous = effectiveSettings
        if (previous == null) {
            val monitor = synchronized(admissionGate) {
                if (!isAdmitted()) return
                monitorFactory(service, data.network.filter).also { addressMonitor = it }
            }
            listeners.refreshPermission()
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                monitor.state.collect { events.trySend(Event.Addresses(it)) }
            }
        } else if (data.network.filter != previous.network.filter) {
            checkNotNull(addressMonitor).updateFilter(data.network.filter)
        }
        effectiveSettings = data
        if (previous?.access?.profile == AccessProfile.VncAuth && data.access.profile == AccessProfile.X509Plain) {
            recovery.retireForTlsActivation()
        }
    }

    // Cancellation cannot retract queued observations. Only the latest collection may release either save gate.
    private fun restartSettingsObservation() {
        settingsObservation?.cancel()
        val generation = ++settingsGeneration
        settingsObservation = scope.launch(Dispatchers.IO) {
            try {
                settings.value.data.collect { events.trySend(Event.SettingsObserved(generation, it)) }
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                reportTerminalFailure("settingsObserver", failure)
            }
        }
    }

    private fun checkIdentity(retry: Boolean = false, startSettings: VncSettings.Data? = null) {
        val tls = effectiveSettings?.access?.profile == AccessProfile.X509Plain
        val provisioning = recovery.needsProvisioning
        val checkInBackground = tls || provisioning
        val edit = setupEdit as? Event.Edit.RegenerateCertificate
        if ((!checkInBackground || edit != null) && identityRequest?.gatedRetry != null) {
            identityRequest?.gatedRetry?.cancel()
            identityRequest = null
        }
        if (identityRequest != null || (edit != null && setupEditSucceeded != null)) return
        if (!checkInBackground && edit == null) return

        val current = recovery.current
        // VncAuth can provision a missing key during capture. Automatic replacement under X509Plain waits for standby.
        val loss = recovery.confirmedLoss?.takeIf {
            setupEdit == null && if (tls) attempt == null else provisioning && it == Loss.Missing
        }
        val verify = current?.takeIf { it.available && edit == null && loss == null }
        if (verify != null && !retry && startSettings == null) return
        if (verify == null && edit == null && loss == null && SystemClock.elapsedRealtime() < recovery.retryAtElapsedMillis) return

        val request = IdentityRequest(current, edit, loss, startSettings, settingsGeneration)
        identityRequest = request
        val policy = recovery.retryPolicy
        val gated = !request.mayWrite && verify == null && (policy == Retry.Unlock || policy == Retry.Connectivity)
        val worker = scope.launch(Dispatchers.IO) {
            if (!isAdmitted()) return@launch
            val result = try {
                if (gated) recovery.awaitRetryPermission(service, policy)
                currentCoroutineContext().ensureActive()
                if (verify != null) {
                    if (verify.verifyCurrentKey()) Loaded(verify) else null
                } else {
                    VncTlsIdentity.load(
                        regenerate = edit != null,
                        confirmedLoss = loss,
                        previous = current?.certificate,
                        isAdmitted = { isActive && isAdmitted() },
                        onUnavailable = ::onIdentityUnavailable,
                    )
                }
            } catch (_: CancellationException) {
                // A provider can throw cancellation independently of this worker's lifetime.
                currentCoroutineContext().ensureActive()
                Unavailable()
            }
            events.trySend(Event.IdentityChecked(request, result))
        }
        if (gated) request.gatedRetry = worker
    }

    private fun onIdentityUnavailable(source: VncTlsIdentity, failure: Unavailable) {
        events.trySend(Event.IdentityUnavailable(source, failure))
    }

    private fun applyIdentityCheck(event: Event.IdentityChecked) {
        val request = event.request
        if (request !== identityRequest) return
        identityRequest = null
        if (request.current !== recovery.current || request.edit !== (setupEdit as? Event.Edit.RegenerateCertificate)) return
        val result = event.result ?: return
        // A proof reuses the current context. Never readopt it or clear a concurrent failure.
        if (result is Loaded && result.identity === request.current) {
            if (request.startSettings != null && effectiveSettings === request.startSettings && settingsGeneration == request.generation) {
                startCapture(keyVerified = true)
            }
            return
        }
        if (request.edit != null) setupEditSucceeded = result is Loaded && result.renewed
        val standby = attempt == null && (setupEdit == null || request.edit != null)
        recovery.applyLoadResult(result, canReplaceCertificate = standby)
    }

    private fun isReadyStandby(snapshot: VncServer.Snapshot): Boolean =
        attempt == null && setupEdit == null &&
                effectiveSettings != null && snapshot.fatalCause == null && listeners.isApplied(snapshot) && isAdmitted()

    private fun isSetupEditable(snapshot: VncServer.Snapshot): Boolean =
        isReadyStandby(snapshot) && identityRequest?.mayWrite != true

    // Only Start waits for live saves. Setup and Stop keep their own admission checks.
    private fun canStartCapture(snapshot: VncServer.Snapshot): Boolean =
        isReadyStandby(snapshot) && pendingLiveSaves == 0 && !awaitingSettingsAfterLiveSave &&
                (effectiveSettings?.access?.profile != AccessProfile.X509Plain || identityRequest == null) &&
                listeners.canStart(snapshot, checkNotNull(addressMonitor))

    private fun beginEdit(edit: Event.Edit) {
        val snapshot = server?.snapshot?.value
        if (effectiveSettings == null || snapshot == null || !isAdmitted() || (edit.changesSetup && !isSetupEditable(snapshot))) {
            edit.result.complete(false)
            return
        }
        if (edit.changesSetup) {
            setupEdit = edit
            setupEditSucceeded = null
        } else {
            pendingLiveSaves++
        }
        when (edit) {
            is Event.Edit.Settings -> saveSettings(edit)
            is Event.Edit.RegenerateCertificate -> recovery.retireForRenewal()
        }
    }

    private fun saveSettings(edit: Event.Edit.Settings) {
        // Enter the store mutex in UI order. The store dispatches the transaction to IO.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val success = try {
                settings.value.updateData(policy = {
                    check(isAdmitted())
                    if (edit.changesSetup && setupEdit === edit) EditPolicy.All else EditPolicy.LiveOnly
                }, transform = edit.transform)
                saveFailureReported.set(false)
                true
            } catch (error: IOException) {
                if (isActive && isAdmitted() && saveFailureReported.compareAndSet(false, true)) {
                    val scope = if (edit.changesSetup) "setup" else "live"
                    val sanitized = Exception("VNC settings save failed").apply { stackTrace = error.stackTrace }
                    log.e("Settings.save", "VNC settings save failed: scope=$scope, type=${error.javaClass.name}", sanitized)
                }
                false
            } catch (_: Exception) {
                false
            }
            if (edit.changesSetup) {
                events.trySend(Event.SetupSaveFinished(success))
            } else {
                events.trySend(Event.LiveSaveFinished)
                edit.result.complete(success)
            }
        }
    }

    private fun startCapture(keyVerified: Boolean = false) {
        val transport = server ?: return
        val snapshot = transport.snapshot.value
        if (!canStartCapture(snapshot)) return
        val data = checkNotNull(effectiveSettings)
        if (data.access.profile == AccessProfile.X509Plain && !keyVerified) {
            checkIdentity(startSettings = data)
            return
        }
        val capture = synchronized(admissionGate) {
            if (!isAdmitted()) return
            val id = StreamingModule.CaptureAttemptId(instanceId)
            val captureRun = transport.encoder.newRun()
            try {
                VncCaptureAttempt(id, service, captureAccess, captureRun, transport, data, log, ::isAdmitted, ::saveConsentIfAdmitted) {
                    events.trySend(Event.Refresh)
                }.also { attempt = it }
            } catch (failure: Throwable) {
                val stoppedAtElapsedMillis = SystemClock.elapsedRealtime()
                transport.trackStop(captureRun.stop(), stoppedAtElapsedMillis)
                throw failure
            }
        }
        // Publish the attempt ID and setup lock before capture can consume saved consent.
        // With automatic hiding enabled, Compose hides the password on recomposition.
        // Capture can start before that redraw.
        val previous = state.value
        state.value = previous.copy(
            setupEditable = false,
            attempt = capture.id,
            action = Action.Busy,
            statistics = previous.statistics.copy(captureStatistics = null, encoderStatistics = null),
        )
        reportStatus(snapshot.viewers.isNotEmpty(), heartbeat = false)
        capture.start()
        scope.launch {
            val success = runCatching { capture.awaitCleanup() }.getOrDefault(false)
            events.trySend(Event.CaptureCleanupFinished(capture, success))
        }
    }

    private fun refresh(heartbeat: Boolean) {
        val transport = server
        val data = effectiveSettings
        transport?.snapshot?.value?.fatalCause?.let { throw TerminalFailure("server", it) }
        checkIdentity()
        if (transport == null || data == null) {
            reportStatus(hasConsumer = false, heartbeat = heartbeat)
            return
        }
        val capture = attempt
        val tlsIdentity = recovery.current.takeIf { data.access.profile == AccessProfile.X509Plain }
        listeners.reconcile(transport, checkNotNull(addressMonitor), data, tlsIdentity, capture)
        val snapshot = transport.snapshot.value
        val applied = listeners.isApplied(snapshot)
        // Clear the reservation before publishing editability. Resume the editor only after publishing the acknowledged state.
        val completed = setupEdit?.takeIf {
            setupEditSucceeded != null && !awaitingSettingsAfterSetupSave && applied
        }
        if (completed != null) setupEdit = null
        publishUiState(data, capture, snapshot, applied, statistics.update(transport.traffic(), capture, heartbeat))
        completed?.result?.complete(setupEditSucceeded == true)
        reportStatus(snapshot.viewers.isNotEmpty(), heartbeat)
    }

    private fun publishUiState(
        data: VncSettings.Data,
        capture: VncCaptureAttempt?,
        snapshot: VncServer.Snapshot,
        applied: Boolean,
        statistics: UiController.Statistics,
    ) {
        val editable = isSetupEditable(snapshot)
        val suspensionProblem = capture?.suspensionProblem
        val action = when {
            capture == null -> Action.Start(canStartCapture(snapshot))
            capture.stopping -> Action.Busy
            capture.streaming || suspensionProblem != null -> Action.Stop(capture.id)
            else -> Action.Busy
        }
        val stopSeconds = if (action is Action.Stop) listeners.remainingSeconds() else null
        val previous = state.value
        val certificate = recovery.current?.takeIf { applied && it.available }?.certificate
        val showPrevious = !applied && setupEdit !is Event.Edit.RegenerateCertificate
        val settings = if (applied || previous.settings == null) data else EditPolicy.LiveOnly.resolveForStream(previous.settings, data)
        val certificateFailed = if (showPrevious) previous.certificateWarning != null else recovery.hasFailed
        val certificateWarning = when {
            settings.access.profile != AccessProfile.X509Plain || !certificateFailed -> null
            stopSeconds != null -> R.string.vnc_certificate_deferred
            capture != null && recovery.confirmedLoss != null && snapshot.viewers.isNotEmpty() -> R.string.vnc_certificate_deferred
            else -> R.string.vnc_certificate_unavailable
        }
        state.value = UiController.State(
            settings = settings,
            setupEditable = editable,
            action = action,
            attempt = capture?.id,
            suspensionProblem = suspensionProblem.takeIf { action is Action.Stop },
            discovering = listeners.isDiscovering,
            addresses = listeners.addressRows(snapshot),
            stopSeconds = stopSeconds,
            certificate = if (showPrevious) previous.certificate else certificate,
            certificateWarning = certificateWarning,
            statistics = statistics,
        )
    }

    private fun reportStatus(hasConsumer: Boolean, heartbeat: Boolean) {
        val capture = attempt
        // A required release can fail while other cleanup is still pending.
        if (capture?.cleanupFailed == true) throw TerminalFailure("captureCleanup")
        val streaming = capture?.streaming == true
        if (capture?.startupConfirmed == true) {
            lastCaptureFailure = null
            consecutiveGenericStartupFailures = 0
        }
        val messageRes = when (lastCaptureFailure) {
            VncCaptureAttempt.Failure.InvalidImageSettings -> R.string.vnc_error_invalid_image_settings
            VncCaptureAttempt.Failure.Generic -> R.string.vnc_error_capture_failed
            null -> null
        }
        val status = StreamingModule.Status(
            isStreaming = streaming,
            hasConsumer = hasConsumer,
            captureAttempt = capture?.id,
            error = when {
                capture?.isStopDelayed == true -> StreamingModule.Status.Error.Visible(R.string.vnc_stream_stop_delayed, offersRestart = true)
                messageRes == null -> null
                capture != null -> StreamingModule.Status.Error.Hidden
                else -> StreamingModule.Status.Error.Visible(
                    messageRes = messageRes.takeIf { state.value.action == Action.Start(enabled = true) },
                    offersRestart = consecutiveGenericStartupFailures >= 2,
                )
            },
        )
        if (heartbeat || status != lastStatus) {
            lastStatus = status
            managerHandle.reportStatus(status, SystemClock.uptimeMillis())
        }
    }

    private fun localizedString(@StringRes id: Int): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return service.getString(id)

        // Before Android 13, AppCompat does not apply per-app locales to a Service context.
        val locales = AppCompatDelegate.getApplicationLocales()
        if (locales.isEmpty) return service.getString(id)
        val config = Configuration().apply { ConfigurationCompat.setLocales(this, locales) }
        return service.createConfigurationContext(config).getString(id)
    }

    private fun showViewerWarning(reason: VncServer.Warning) {
        if (state.value.settings?.behavior?.warnOnViewerDisconnect != true) return
        scope.launch(Dispatchers.Main) {
            if (!isAdmitted() || state.value.settings?.behavior?.warnOnViewerDisconnect != true) return@launch
            val now = SystemClock.elapsedRealtime()
            val previous = lastWarningAtElapsedMillis[reason]
            if (previous != null && now - previous < WARNING_COOLDOWN.inWholeMilliseconds) return@launch
            lastWarningAtElapsedMillis[reason] = now
            try {
                Toast.makeText(service, localizedString(R.string.vnc_stream_viewer_disconnected_warning), Toast.LENGTH_SHORT).show()
            } catch (_: RuntimeException) {
                // A failed Toast must not interrupt delivery to other viewers.
            }
        }
    }

    override fun requestStreamStop(attempt: StreamingModule.CaptureAttemptId, fromNotification: Boolean) {
        events.trySend(Event.Stop(attempt))
    }

    private fun saveConsentIfAdmitted(grant: ScreenCaptureAccess.Grant) = synchronized(consentReuseGate) {
        val transport = server ?: return@synchronized
        if (consentReuseClosed || !isAdmitted() || resourceCleanupFailed || recovery.cleanupFailed) return@synchronized
        if (transport.stopping || transport.snapshot.value.fatalCause != null) return@synchronized
        if (isDiscoveryStopped()) return@synchronized
        captureAccess.saveConsentForReuse(grant)
    }

    private fun closeConsentReuse() = synchronized(consentReuseGate) {
        consentReuseClosed = true
    }

    private fun reportTerminalFailure(source: String, failure: Throwable?) {
        // Close consent reuse and decide whether to log before reporting. Core can revoke admission synchronously.
        val shouldLog = synchronized(consentReuseGate) {
            val wasOpen = !consentReuseClosed
            consentReuseClosed = true
            wasOpen && isAdmitted()
        }
        val captureReported = source == "captureCleanup" && attempt?.cleanupFailureCovered == true
        val report = shouldLog && !captureReported && cleanupFailures.claimOperation(failure)
        managerHandle.reportTerminalFailure(R.string.vnc_mode_failed)
        if (report) {
            val cause = generateSequence(failure) { it.cause }.take(8).firstOrNull { it !is CancellationException }
            val type = (cause ?: failure)?.javaClass?.name ?: "none"
            // Exception messages and nested failures can contain private data.
            val sanitized = cause?.let { Exception("VNC module failed").apply { stackTrace = it.stackTrace } }
            log.e("Module.failure", "VNC module failed: source=$source, type=$type", sanitized)
        }
    }

    override fun onServiceDestroyed() = closeConsentReuse()

    override fun requestModuleShutdown() {
        closeConsentReuse()
        if (!closing.compareAndSet(false, true)) return
        events.close()
        service.closeForegroundAdmission()
        val retained = synchronized(admissionGate) { attempt }
        retained?.requestStop()
        server?.requestStop()
        moduleJob.cancel()
        cleanupResult.start()
    }

    private suspend fun cleanUpModule(): Boolean = coroutineScope {
        // Service destruction must never wait for a stuck TLS worker or discovery callback.
        val serviceCleanup = async {
            val stopped = runCatching { attempt?.awaitCleanup() != false }.getOrDefault(false)
            val destroyed = runCatching { service.stopAndAwaitDestruction() }
                .onFailure { cleanupFailures.report("service", it) }.getOrDefault(false)
            stopped && destroyed
        }
        val discoveryCleanup = async { runCatching { addressMonitor?.close() }.onFailure { cleanupFailures.report("discovery", it) }.isSuccess }
        val serverCleanup = async { runCatching { server?.stop() }.onFailure { cleanupFailures.report("server", it) }.isSuccess }
        events.cancel()
        val encoderClosed = runCatching { server?.encoder?.close() }.onFailure { cleanupFailures.report("encoder", it) }.isSuccess
        moduleJob.join()
        serviceCleanup.await() && discoveryCleanup.await() && serverCleanup.await() &&
                encoderClosed && !resourceCleanupFailed && !recovery.cleanupFailed
    }

    override suspend fun awaitCleanup(): Boolean = cleanupResult.await()

    @Composable
    override fun Content(layout: @Composable (StreamingModule.Ui) -> Unit) {
        VncContent(this, layout)
    }

    override fun start() {
        events.trySend(Event.Start)
    }

    override fun stop(attempt: StreamingModule.CaptureAttemptId) = requestStreamStop(attempt)

    override fun retryListener(address: UiController.Address) {
        events.trySend(Event.RetryListener(address))
    }

    override suspend fun editSetup(transform: VncSettings.Data.() -> VncSettings.Data): Boolean =
        submitEdit { Event.Edit.Settings(transform, changesSetup = true, result = it) }

    override suspend fun editLive(transform: VncSettings.Data.() -> VncSettings.Data): Boolean =
        submitEdit { Event.Edit.Settings(transform, changesSetup = false, result = it) }

    override suspend fun regenerateCertificate(): Boolean = submitEdit { Event.Edit.RegenerateCertificate(it) }

    private suspend fun submitEdit(create: (CompletableDeferred<Boolean>) -> Event.Edit): Boolean {
        currentCoroutineContext().ensureActive()
        val result = CompletableDeferred<Boolean>(moduleJob)
        if (events.trySend(create(result)).isFailure) {
            result.complete(false)
            return false
        }
        return result.await()
    }

    private companion object {
        val HEARTBEAT_INTERVAL = 1.seconds
        val WARNING_COOLDOWN = 30.seconds
    }
}
