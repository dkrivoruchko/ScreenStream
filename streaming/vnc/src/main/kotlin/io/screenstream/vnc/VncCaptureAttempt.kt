package io.screenstream.vnc

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.projection.MediaProjection
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureSession
import io.screenstream.capture.ScreenCaptureShutdownException
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.vnc.CaptureRun
import io.screenstream.capture.vnc.VncEncoderStats
import io.screenstream.core.capture.ConsentLaunchException
import io.screenstream.core.capture.ScreenCaptureAccess
import io.screenstream.core.module.StreamingModule
import io.screenstream.shared.logging.Logger
import io.screenstream.vnc.server.VncServer
import io.screenstream.vnc.settings.VncSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds

/** One owner can see the same failure from an operation and again while releasing its resources. */
internal class VncCleanupFailures(private val logger: () -> Logger) {
    private var operation: Throwable? = null
    private var cleanup: Throwable? = null

    @Volatile
    var covered = false
        private set

    // Each Engine waiter can get a different wrapper for the same underlying failure.
    private fun overlaps(first: Throwable?, second: Throwable?): Boolean =
        generateSequence(first) { it.cause }.take(8).any { a ->
            generateSequence(second) { it.cause }.take(8).any { b -> a === b }
        }

    @Synchronized
    fun claimOperation(error: Throwable?): Boolean {
        if (overlaps(cleanup, error)) return false
        operation = error
        return true
    }

    @Synchronized
    fun claimCleanup(step: String, error: Throwable): (() -> Unit)? {
        if (cleanup != null) return null
        val cause = error.technicalCause() ?: return null
        covered = true
        if (overlaps(operation, error)) return null
        cleanup = error
        return {
            val sanitized = Exception("VNC cleanup failed").apply { stackTrace = cause.stackTrace }
            logger().e("Cleanup.failure", "VNC cleanup failed: step=$step, type=${cause.javaClass.name}", sanitized)
        }
    }

    fun report(step: String, error: Throwable) {
        claimCleanup(step, error)?.invoke()
    }
}

/**
 * Owns one capture run from Start admission through consent, projection, Engine shutdown and
 * foreground cleanup. The controller retains the attempt until cleanup settles, even if consent
 * never completes. Cancelling a waiter leaves cleanup running.
 */
internal class VncCaptureAttempt(
    val id: StreamingModule.CaptureAttemptId,
    private val service: VncStreamingModuleService,
    private val captureAccess: ScreenCaptureAccess,
    private val captureRun: CaptureRun,
    private val server: VncServer,
    initialSettings: VncSettings.Data,
    private val log: Logger,
    private val isAdmitted: () -> Boolean,
    private val saveConsentIfAdmitted: (ScreenCaptureAccess.Grant) -> Unit,
    private val onChanged: () -> Unit,
) {
    enum class Failure { Generic, InvalidImageSettings }

    private val analytics = VncSessionAnalytics(id, server)
    private val parameters = MutableStateFlow(VncCaptureImage(initialSettings.image).parameters)
    private val keepScreenAwake = MutableStateFlow(initialSettings.behavior.keepScreenAwake)
    private val stopOnScreenOff = MutableStateFlow(initialSettings.behavior.stopOnScreenOff)
    private val gate = Any()
    private var attemptJob: Job? = null
    private var stoppedByUser = false
    private val cleanupResult = CoroutineScope(Dispatchers.IO).async(start = CoroutineStart.LAZY) { capture() }
    private val failureReported = AtomicBoolean()
    private val cleanupFailures = VncCleanupFailures { log }
    private var stopFailureLog: (() -> Unit)? = null
    val cleanupFailureCovered: Boolean get() = cleanupFailures.covered

    @Volatile
    private var terminalCause: Throwable? = null

    @Volatile
    private var session: ScreenCaptureSession? = null

    private class FrameSample(val elapsedMillis: Long, val fps: Double?)

    @Volatile
    private var frameSample: FrameSample? = null

    @Volatile
    private var stopAcceptedAtElapsedMillis: Long? = null

    val stopping: Boolean get() = stopAcceptedAtElapsedMillis != null

    val isStopDelayed: Boolean
        get() {
            val acceptedAt = stopAcceptedAtElapsedMillis ?: return false
            return SystemClock.elapsedRealtime() - acceptedAt >= 3.seconds.inWholeMilliseconds && !cleanupResult.isCompleted
        }

    @Volatile
    var startupConfirmed = false
        private set

    @Volatile
    var suspensionProblem: ScreenCaptureProblem? = null
        private set

    @Volatile
    var cleanupFailed = false
        private set

    @Volatile
    var failure: Failure? = null
        private set

    val streaming: Boolean get() = startupConfirmed && !stopping
    val captureStats: ScreenCaptureStats? get() = session?.stats?.value

    fun snapshotEncoderStats(): VncEncoderStats = captureRun.snapshotStats()

    fun currentFps(nowElapsedMillis: Long): Double? {
        if (!streaming || session?.state?.value !is ScreenCaptureState.Active) return null
        val sample = frameSample ?: return null
        // Engine samples are activity-driven. Treat two seconds without a fresh sample while active as zero FPS.
        return if (nowElapsedMillis - sample.elapsedMillis >= 2.seconds.inWholeMilliseconds) 0.0 else sample.fps
    }

    fun start() {
        cleanupResult.start()
    }

    fun update(settings: VncSettings.Data) {
        if (stopping) return
        parameters.value = VncCaptureImage(settings.image).parameters
        keepScreenAwake.value = settings.behavior.keepScreenAwake
        stopOnScreenOff.value = settings.behavior.stopOnScreenOff
    }

    /**
     * Requests a stop without waiting for cleanup. The first call fixes the deadline for pending writes.
     * Only a user stop after confirmed startup can qualify for consent reuse.
     */
    fun requestStop(byUser: Boolean = false, engineFailed: Boolean = false) {
        val job = synchronized(gate) {
            if (stopping) return
            val stoppedAtElapsedMillis = SystemClock.elapsedRealtime()
            stoppedByUser = byUser && startupConfirmed
            stopAcceptedAtElapsedMillis = stoppedAtElapsedMillis
            val engine = session
            if (startupConfirmed) {
                analytics.stopAccepted(byUser, engineFailed || failure != null || cleanupFailed, stoppedAtElapsedMillis)
            }
            // Cancel first so a racing start reports cancellation instead of failing on a stopped session.
            if (engine?.state?.value == ScreenCaptureState.NotStarted) attemptCleanupStep("attemptCancel") { attemptJob?.cancel() }
            // Close Engine admission first so rejecting a pending preparation in captureRun.stop
            // cannot turn a normal stop into a capture failure.
            attemptCleanupStep("engineStop") { engine?.requestStop() }
            attemptCleanupStep("encoderStop") {
                server.trackStop(captureRun.stop(), stoppedAtElapsedMillis)
            }
            attemptJob
        }
        stopFailureLog?.invoke()
        stopFailureLog = null
        attemptCleanupStep("attemptCancel") { job?.cancel() }
        onChanged()
    }

    /** Returns true when cleanup succeeded, even if capture failed. The controller checks [failure] separately. */
    suspend fun awaitCleanup(): Boolean = try {
        cleanupResult.await()
    } catch (error: Exception) {
        if (error !is CancellationException) cleanupFailures.report("capture", error)
        throw error
    }

    private fun reportCaptureFailure(stage: String, error: Throwable?, problem: ScreenCaptureProblem? = (error as? ScreenCaptureException)?.problem) {
        if (!failureReported.compareAndSet(false, true)) return
        // Core can close admission before throwing. Do not report its failure again as a consent error.
        if (error is ConsentLaunchException || (stage == "foreground" && !isAdmitted())) return
        if (!startupConfirmed && error is ScreenCaptureException && error.problem == ScreenCaptureProblem.InvalidRequest) return
        if (!cleanupFailures.claimOperation(error)) return
        val cause = error?.technicalCause()
        val type = cause?.javaClass?.name ?: "none"
        val sanitized = cause?.let { Exception("VNC capture failed").apply { stackTrace = it.stackTrace } }
        log.e(
            "Capture.failure",
            "VNC capture failed: stage=$stage, type=$type, started=$startupConfirmed, problem=$problem, osIncremental=${Build.VERSION.INCREMENTAL}",
            sanitized,
        )
    }

    // Keep the original stack before a coroutine boundary can wrap the error or cancel its caller.
    private inline fun <T> captureStep(stage: String, action: () -> T): T = try {
        action()
    } catch (error: Exception) {
        if (error !is CancellationException && (!stopping || stage == "notification" || stage == "foreground")) {
            reportCaptureFailure(stage, error)
        }
        throw error
    }

    private fun reportEngineFailure(outcome: ScreenCaptureState.Failed, error: Throwable? = terminalCause) {
        if (!startupConfirmed && outcome.problem == ScreenCaptureProblem.InvalidRequest) return
        reportCaptureFailure(if (startupConfirmed) "engineRun" else "engineStart", error, outcome.problem)
    }

    private suspend fun CoroutineScope.capture(): Boolean {
        var startedGrant: ScreenCaptureAccess.Grant? = null
        var pendingProjection: MediaProjection? = null
        var wakeLockJob: Job? = null
        var diagnosticsJob: Job? = null
        var stage = "consent"
        try {
            coroutineScope {
                val owner = currentCoroutineContext().job
                synchronized(gate) {
                    if (stopping) return@coroutineScope
                    attemptJob = owner
                }

                fun checkAdmissionOrStop(): Boolean {
                    if (owner.isActive && !stopping && isAdmitted()) return true
                    requestStop()
                    return false
                }

                if (!checkAdmissionOrStop()) return@coroutineScope
                launch(start = CoroutineStart.UNDISPATCHED) { captureStep("screenOff") { observeScreenOff() } }
                if (!checkAdmissionOrStop()) return@coroutineScope
                val consent = analytics.requestConsent(captureAccess, owner) {
                    checkAdmissionOrStop() && captureStep("foreground") {
                        service.enterCaptureForeground(id, requiresMicrophoneType = false)
                    }
                }
                if (consent !is ScreenCaptureAccess.ConsentResult.Granted || !checkAdmissionOrStop()) {
                    requestStop()
                    return@coroutineScope
                }

                // Keep the raw projection on this worker across cancellation until create transfers ownership.
                val projection = try {
                    captureStep("projection") { captureAccess.createProjection(consent.grant) }
                } catch (error: SecurityException) {
                    analytics.projectionBlocked()
                    throw error
                }
                pendingProjection = projection
                if (!checkAdmissionOrStop()) return@coroutineScope
                stage = "engineCreate"
                val engine = ScreenCaptureSession.create(service, projection) { isAdmissionOpen ->
                    synchronized(gate) {
                        if (stopping) throw CancellationException("Capture attempt is no longer active")
                        captureRun.attach(isAdmissionOpen)
                    }
                }
                pendingProjection = null
                synchronized(gate) { session = engine }
                captureAccess.finishProjectionCreation(id)
                if (!checkAdmissionOrStop()) return@coroutineScope

                stage = "engineStart"
                // Diagnostics are lossy. Only a failed operation or terminal state establishes failure.
                diagnosticsJob = this@capture.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                    engine.diagnosticEvents.collect { event ->
                        if (event.source == "SessionCoordinator" && event.eventName == "TerminalFailure") terminalCause = event.cause
                    }
                }
                val initialParameters = parameters.value
                observeEngine(engine, initialParameters)
                if (engine.start(initialParameters) == ScreenCaptureStart.Ready && checkAdmissionOrStop()) {
                    synchronized(gate) {
                        if (stopping) return@coroutineScope
                        startupConfirmed = true
                        analytics.started(this)
                    }
                    stage = "engineRun"
                    startedGrant = consent.grant
                    onChanged()
                    // Keep the wake lock worker outside the cancellable attempt so cleanup can request
                    // release before waiting for Engine shutdown and join it afterward.
                    wakeLockJob = this@capture.launch { holdScreenAwake() }
                    captureStep("notification") { service.updateCaptureNotification(id, showStopAction = true) }
                } else {
                    requestStop()
                }
            }
        } catch (_: CancellationException) {
            // Consent can be cancelled independently of Stop. The Engine still reports any terminal failure below.
            if (startupConfirmed && !stopping) failure = Failure.Generic
        } catch (error: Exception) {
            failure = Failure.Generic
            val outcome = (error as? ScreenCaptureShutdownException)?.outcome ?: session?.state?.value
            when {
                outcome is ScreenCaptureState.Failed -> {
                    if (error is ScreenCaptureShutdownException) reportEngineFailure(outcome) else reportEngineFailure(outcome, error)
                }

                !stopping && outcome !is ScreenCaptureState.Stopped -> reportCaptureFailure(stage, error)
                // A racing stop can precede the Engine's final decision. Only use this error if it confirms failure.
                terminalCause == null -> terminalCause = error
            }
        } finally {
            try {
                requestStop()
                (session?.state?.value as? ScreenCaptureState.Failed)?.let(::reportEngineFailure)
                withContext(NonCancellable) {
                    wakeLockJob?.cancel()
                    if (startupConfirmed) attemptCleanupStep("notification") { service.updateCaptureNotification(id, showStopAction = false) }
                    val stopReason = releaseProjection(pendingProjection)
                    analytics.mediaStopAttemptFinished(failure != null || cleanupFailed)
                    attemptCleanupStep("projectionGuard") { captureAccess.finishProjectionCreation(id) }
                    attemptCleanupStep("wakeLock") { wakeLockJob?.cancelAndJoin() }
                    // After failed media cleanup, Core clears foreground ownership on service destruction.
                    if (!cleanupFailed) {
                        val details = "foreground, started=$startupConfirmed, userStopAfterStart=$stoppedByUser, engineStop=${stopReason ?: "unknown"}, " +
                                "captureFailure=${failure ?: "none"}, osIncremental=${Build.VERSION.INCREMENTAL}"
                        attemptCleanupStep(details) { service.leaveCaptureForeground(id) }
                    }
                    if (stoppedByUser && stopReason == ScreenCaptureStopReason.Requested && failure == null && !cleanupFailed) {
                        startedGrant?.let { grant -> attemptCleanupStep("consentReuse") { saveConsentIfAdmitted(grant) } }
                    }
                }
            } finally {
                diagnosticsJob?.cancel()
            }
        }
        return !cleanupFailed
    }

    private suspend fun releaseProjection(pendingProjection: MediaProjection?): ScreenCaptureStopReason? {
        val engine = session
        if (engine == null) {
            attemptCleanupStep("projectionStop") { pendingProjection?.stop() }
            return null
        }
        var reason: ScreenCaptureStopReason? = null
        attemptCleanupStep("engineStop") { engine.requestStop() }
        attemptCleanupStep("engineStop") {
            // Core's deadline ends only its own wait. Keep waiting while the Engine owns the projection.
            val outcome = try {
                engine.awaitStopped()
            } catch (error: ScreenCaptureShutdownException) {
                // A failed shutdown can carry an independent capture failure that was never published.
                (error.outcome as? ScreenCaptureState.Failed)?.let(::reportEngineFailure)
                throw error
            }
            when (outcome) {
                // The same terminal decision settles start, even if its exception arrived before the state observer.
                is ScreenCaptureState.Failed -> failure = if (!startupConfirmed && outcome.problem == ScreenCaptureProblem.InvalidRequest) {
                    Failure.InvalidImageSettings
                } else {
                    reportEngineFailure(outcome)
                    Failure.Generic
                }

                is ScreenCaptureState.Stopped -> reason = outcome.reason
            }
        }
        return reason
    }

    private fun CoroutineScope.observeEngine(engine: ScreenCaptureSession, initialParameters: ScreenCaptureParameters) {
        // Terminal state can precede projection shutdown. Await shutdown separately because
        // dispatch can fail without settling start or publishing a terminal state.
        launch {
            val outcome = engine.awaitStopped()
            requestStop(engineFailed = outcome is ScreenCaptureState.Failed)
        }
        launch(start = CoroutineStart.UNDISPATCHED) { observeFrameRate(engine) }
        launch {
            engine.state.collect { state ->
                if (state is ScreenCaptureState.Terminal) requestStop(engineFailed = state is ScreenCaptureState.Failed)
                val problem = (state as? ScreenCaptureState.Suspended)?.problem
                if (suspensionProblem != problem) {
                    suspensionProblem = problem
                    onChanged()
                }
            }
        }
        launch {
            var lastAcceptedParameters = initialParameters
            combine(parameters, engine.state) { desired, state ->
                desired.takeIf { state is ScreenCaptureState.Running }
            }.collect { desired ->
                if (!stopping && desired != null && desired != lastAcceptedParameters && engine.tryUpdate(desired)) {
                    lastAcceptedParameters = desired
                }
            }
        }
    }

    private suspend fun observeFrameRate(engine: ScreenCaptureSession) {
        // Engine keeps its cumulative counts and publication cadence across reconfiguration.
        // A replay on resume must not move the baseline closer to the next publication.
        var baseline = engine.stats.value
        var baselineMillis = SystemClock.elapsedRealtime()
        engine.state.map { it is ScreenCaptureState.Active }.distinctUntilChanged().collectLatest { active ->
            frameSample = if (active) FrameSample(SystemClock.elapsedRealtime(), null) else null
            onChanged()
            if (!active) return@collectLatest
            engine.stats.collect { stats ->
                if (stats == baseline) return@collect
                val now = SystemClock.elapsedRealtime()
                val elapsedMillis = now - baselineMillis
                val frames = stats.capturedFrameCount - baseline.capturedFrameCount
                val fps = if (frames >= 0 && elapsedMillis > 0) frames * 1000.0 / elapsedMillis else null
                baseline = stats
                baselineMillis = now
                frameSample = FrameSample(now, fps)
                onChanged()
            }
        }
    }

    /** Records a cleanup failure and lets later steps run. */
    private inline fun attemptCleanupStep(step: String, action: () -> Unit) {
        try {
            action()
        } catch (error: Exception) {
            // Claim before notifying the controller, but never call a writer under the Stop lock.
            val report = cleanupFailures.claimCleanup(step, error)
            cleanupFailed = true
            if (report != null) {
                if (Thread.holdsLock(gate)) stopFailureLog = report else report()
            }
            onChanged()
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag") // ACTION_SCREEN_OFF is a protected system broadcast.
    private suspend fun observeScreenOff() {
        val applicationContext = service.applicationContext
        var receiver: BroadcastReceiver? = null
        fun unregister() {
            val registered = receiver ?: return
            applicationContext.unregisterReceiver(registered)
            receiver = null
        }

        try {
            stopOnScreenOff.collect { enabled ->
                if (!enabled) {
                    attemptCleanupStep("receiver") { unregister() }
                    if (cleanupFailed) requestStop()
                    return@collect
                }
                val observer = object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        if (intent.action == Intent.ACTION_SCREEN_OFF && stopOnScreenOff.value) requestStop()
                    }
                }
                val power = checkNotNull(service.getSystemService(PowerManager::class.java))
                if (!power.isInteractive) {
                    requestStop()
                    return@collect
                }
                try {
                    applicationContext.registerReceiver(observer, IntentFilter(Intent.ACTION_SCREEN_OFF))
                } catch (failure: RuntimeException) {
                    // Android can retain the local receiver before the system registration fails.
                    attemptCleanupStep("receiver") {
                        try {
                            applicationContext.unregisterReceiver(observer)
                        } catch (_: IllegalArgumentException) {
                            // Registration failed before the receiver was retained.
                        }
                    }
                    throw failure
                }
                receiver = observer
                // Recheck after registration in case the screen turned off before the receiver became active.
                if (!power.isInteractive) requestStop()
            }
        } finally {
            attemptCleanupStep("receiver") { unregister() }
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("WakelockTimeout") // The worker releases its non-reference-counted lock in finally.
    private suspend fun holdScreenAwake() {
        var wakeLock: PowerManager.WakeLock? = null
        fun release() {
            val lock = wakeLock ?: return
            if (lock.isHeld) lock.release()
        }

        try {
            keepScreenAwake.collect { enabled ->
                try {
                    if (enabled && streaming) {
                        val lock = wakeLock ?: checkNotNull(service.getSystemService(PowerManager::class.java))
                            .newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "ScreenStream:VNC:KeepScreenAwake")
                            .also {
                                wakeLock = it
                                it.setReferenceCounted(false)
                            }
                        if (streaming && !lock.isHeld) lock.acquire()
                    } else {
                        release()
                    }
                } catch (_: RuntimeException) {
                    // Keep-awake is optional. A failed release is retried on exit.
                }
            }
        } finally {
            try {
                release()
            } catch (_: RuntimeException) {
                attemptCleanupStep("wakeLock") { release() }
            }
        }
    }
}

private fun Throwable.technicalCause(): Throwable? =
    generateSequence(this) { it.cause }.take(8).firstOrNull {
        it !is CancellationException && it !is ScreenCaptureShutdownException && !(it is ScreenCaptureException && it.cause != null)
    }

