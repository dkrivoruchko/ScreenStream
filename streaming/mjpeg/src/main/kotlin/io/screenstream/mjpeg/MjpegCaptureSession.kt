package io.screenstream.mjpeg

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureShutdownException
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.jpeg.JpegBackendMode
import io.screenstream.capture.jpeg.JpegStats
import io.screenstream.core.capture.ConsentLaunchException
import io.screenstream.core.capture.ScreenCaptureAccess
import io.screenstream.core.module.StreamingModule
import io.screenstream.mjpeg.MjpegCaptureSession.State.Failure
import io.screenstream.mjpeg.MjpegCaptureSession.State.Status
import io.screenstream.mjpeg.MjpegEngineState.Phase
import io.screenstream.mjpeg.http.HttpDelivery
import io.screenstream.mjpeg.settings.ImageSettings
import io.screenstream.shared.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.koin.core.parameter.parametersOf
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit

/**
 * One capture attempt, created inert. Register the fresh [initialCaptureGeneration] with HTTP,
 * then call [start] once. Call [requestStop] only after [start]. Admit a replacement only after
 * cleanup succeeds. Cancellation ends capture. Cleanup continues in NonCancellable once entered.
 *
 * This session decides capture status and generation. [http] applies them without calling back.
 * JPEG offers carry the generation read under the state gate and copy borrowed bytes outside the gates.
 * Use the copier only during its callback, on that thread. Callback failure ends capture.
 *
 * [enterForeground] runs synchronously on Main after consent and before grant delivery. True confirms
 * that the foreground API call completed. [leaveForeground] runs after media stop, projection settlement
 * and completion of the JPEG and wake lock workers, only if no cleanup failure is recorded.
 * It must tolerate rollback before promotion. Technical foreground failures throw.
 * [saveConsentIfAdmitted] must refuse reuse after module failure or shutdown, even when the user requested Stop first.
 */
internal class MjpegCaptureSession(
    val id: StreamingModule.CaptureAttemptId,
    initialImageSettings: ImageSettings,
    initialCaptureGeneration: Any,
    private val context: Context,
    private val controllerScope: CoroutineScope,
    private val captureAccess: ScreenCaptureAccess,
    private val http: HttpDelivery,
    private val enterForeground: () -> Boolean,
    private val leaveForeground: suspend () -> Unit,
    private val saveConsentIfAdmitted: (ScreenCaptureAccess.Grant) -> Unit,
    private val onStatisticsChanged: () -> Unit,
    private val engineFactory: MjpegEngineFactory,
    private val analytics: MjpegSessionAnalytics,
    private val readForegroundServiceType: () -> Int?,
) : KoinComponent {
    private val log: Logger by inject { parametersOf(this) }

    /**
     * Independent capture and JPEG snapshots. [currentFps] measures JPEG cache publications per elapsed second.
     * One frame can contribute multiple drop reasons.
     */
    class SessionStatistics(val captureStats: ScreenCaptureStats, val jpegStats: JpegStats, val currentFps: Double?) {
        val staleDropReasonCount: Long get() = saturatingSum(captureStats.staleInputDropCount, jpegStats.staleFrameCount)
        val failedDropReasonCount: Long get() = saturatingSum(captureStats.failedInputDropCount, jpegStats.encodingFailureCount)
        val totalDropReasonCount: Long get() = saturatingSum(staleDropReasonCount, failedDropReasonCount)

        private fun saturatingSum(left: Long, right: Long): Long = left + minOf(right, Long.MAX_VALUE - left)
    }

    /** First accepted Stop cause; later failures do not replace it. */
    enum class StopReason {
        /** The user requested Stop, or consent acquisition returned no grant. */
        User,

        /** Screen-off, listener-loss timeout, an Engine stop without failure, or an attempt that ended without another cause. */
        System,

        Error,

        Shutdown,
    }

    data class State(
        /** Identity of the current capture generation; null while JPEG publication is revoked. */
        internal val captureGeneration: Any?,
        internal val engineState: MjpegEngineState? = null,
        internal val startSucceeded: Boolean = false,
        internal val stopReason: StopReason? = null,
        internal val stopAcceptedAtElapsedMillis: Long? = null,
        /** First acquisition or capture failure. */
        val captureFailure: Failure? = null,
        /** First failure counted against cleanup, including a failed consent save. */
        val cleanupFailure: Failure? = null,
        /**
         * Outcome of this attempt's cleanup operations, null until they finish. Independent of capture success.
         * Successful Engine shutdown confirms logical termination and normal return from MediaProjection.stop().
         * Internal resource cleanup can continue.
         * Wake lock failures do not affect this outcome.
         */
        val cleanupSucceeded: Boolean? = null,
    ) {
        /** Capture availability for controls and the viewer page; [State.isStreaming] reports the capture lifetime. */
        enum class Status {
            Stopped,

            /** Preparing screen capture access; a permission prompt may be shown. */
            WaitingForPermission,

            /** Preparing capture; startup does not wait for the first JPEG. */
            Starting,

            /** The Engine published an active configuration. Its readiness check may still be pending. */
            Active,

            Reconfiguring,

            Suspended,

            /** Stop was accepted. Cleanup is pending. */
            Stopping,

            /** Capture or cleanup failed; cleanup may still be pending. */
            Failed,
        }

        /** Recoverable problems that pause JPEG production. */
        enum class SuspensionProblem {
            /** Current geometry and parameters cannot produce the requested result. */
            InvalidRequest,

            /** The capture source or its required metrics are unavailable. */
            CaptureUnavailable,

            /** Required capacity or resource creation denied the request. */
            ResourceExhausted,
        }

        /**
         * Diagnostic capture/cleanup cause; retained separately so one failure cannot hide the other.
         * [startupProblem] is set only for a classified Engine failure before confirmed startup.
         */
        data class Failure(val stage: String, val cause: Throwable, val startupProblem: ScreenCaptureProblem? = null)

        /** A retained capture or cleanup failure outranks Engine state and keeps this attempt Failed after cleanup. */
        val status: Status
            get() {
                val engineStatus = when (engineState?.phase) {
                    null -> Status.WaitingForPermission
                    Phase.NotStarted, Phase.Starting -> Status.Starting
                    Phase.Active -> Status.Active
                    Phase.Reconfiguring -> Status.Reconfiguring
                    Phase.Suspended -> Status.Suspended
                    Phase.Stopped -> Status.Stopping
                    Phase.Failed -> Status.Failed
                }
                return when {
                    captureFailure != null || cleanupFailure != null || cleanupSucceeded == false || engineStatus == Status.Failed -> Status.Failed
                    cleanupSucceeded != null -> Status.Stopped
                    stopReason != null -> Status.Stopping
                    else -> engineStatus
                }
            }

        /** True after confirmed startup until Stop is accepted. Suspension can precede startup confirmation and does not clear it. */
        val isStreaming: Boolean
            get() = startSucceeded && !isStopRequested

        /**
         * A Stop cause has been accepted, including failure or natural/system termination. Remains true
         * after cleanup; this is not the availability of the UI Stop action.
         */
        val isStopRequested: Boolean
            get() = stopReason != null

        /** Recoverable reason shown only while [status] is [Status.Suspended]. */
        val suspensionProblem: SuspensionProblem?
            get() {
                if (status != Status.Suspended) return null
                return when (val problem = engineState?.problem) {
                    ScreenCaptureProblem.InvalidRequest -> SuspensionProblem.InvalidRequest
                    ScreenCaptureProblem.CaptureUnavailable -> SuspensionProblem.CaptureUnavailable
                    ScreenCaptureProblem.ResourceExhausted -> SuspensionProblem.ResourceExhausted
                    ScreenCaptureProblem.InternalFailure, ScreenCaptureProblem.UnsupportedColorSpace, ScreenCaptureProblem.VirtualDisplayUnavailable, null ->
                        error("Unexpected suspension problem: $problem")
                }
            }
    }

    private val desiredImageSettings = MutableStateFlow(initialImageSettings)
    private val jpegBackendMode: JpegBackendMode = initialImageSettings.jpegBackendMode
    private lateinit var captureJob: Job

    @Volatile
    private var terminalCause: Throwable? = null
    private var captureReported = false
    private var captureCause: Throwable? = null
    private var cleanupCause: Throwable? = null
    private var statisticsWarning = false

    // Lock order: session state gate → HTTP control monitor → JPEG store monitor. Copy outside all three.
    private val stateGate = Any()
    private val keepScreenAwakeUpdates = Channel<Boolean>(Channel.CONFLATED)

    /**
     * Latest read-only snapshot; collection does not start or stop work. Intermediate values may be skipped,
     * while capture failure, cleanup failure and the cleanup outcome remain available.
     */
    val state: StateFlow<State>
        field = MutableStateFlow(State(captureGeneration = initialCaptureGeneration))

    /** Written by the statistics collector, then by cleanup after that collector has finished. */
    @Volatile
    var sessionStatistics: SessionStatistics? = null
        private set

    /** Launch capture once with the initial JPEG backend; return does not confirm consent, startup or a JPEG. */
    fun start() {
        check(!::captureJob.isInitialized) { "Capture has already been started" }
        captureJob = controllerScope.launch { runCaptureAttempt() }
        captureJob.invokeOnCompletion { cause ->
            if (state.value.cleanupSucceeded != null) return@invokeOnCompletion
            // Entered capture publishes its own cleanup; cancellation before entry acquired no resources.
            val failure = if (cause is CancellationException) {
                null
            } else {
                Failure(
                    stage = "Cleanup.capture",
                    cause = cause ?: IllegalStateException("Capture completed without a cleanup outcome"),
                )
            }
            if (failure != null) reportCleanupFailure(failure.stage, cause)
            synchronized(stateGate) {
                val snapshot = state.value
                commitCaptureStateLocked(
                    snapshot.copy(
                        stopReason = snapshot.stopReason ?: if (failure == null) StopReason.System else StopReason.Error,
                        cleanupFailure = snapshot.cleanupFailure ?: failure,
                        cleanupSucceeded = failure == null,
                    ),
                )
            }
        }
    }

    /** Retain the first Stop cause and request cancellation without waiting for JPEG callbacks or cleanup. */
    fun requestStop(reason: StopReason) {
        acceptStop(reason)
        captureJob.cancel()
    }

    /**
     * Only confirmed streams accept updates. The worker applies the latest preference and finishes
     * its release attempts before foreground cleanup.
     */
    fun updateKeepScreenAwake(enabled: Boolean) {
        if (state.value.isStreaming) keepScreenAwakeUpdates.trySend(enabled)
    }

    // Capture can continue while another app is visible. FLAG_KEEP_SCREEN_ON only applies while our Activity is visible.
    @Suppress("DEPRECATION")
    @SuppressLint("WakelockTimeout") // The worker attempts release in finally even if acquire returns after cancellation.
    private suspend fun runScreenWakeLockWorker() {
        var screenWakeLock: PowerManager.WakeLock? = null
        var warned = false
        try {
            for (enabled in keepScreenAwakeUpdates) {
                if (!enabled || !state.value.isStreaming) {
                    tryReleaseScreenWakeLock(screenWakeLock)
                    continue
                }
                try {
                    val wakeLock = screenWakeLock ?: checkNotNull(context.getSystemService(PowerManager::class.java))
                        .newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "ScreenStream:MJPEG:KeepScreenAwake")
                        .also {
                            screenWakeLock = it
                            it.setReferenceCounted(false)
                        }
                    if (!wakeLock.isHeld && currentCoroutineContext().job.isActive && state.value.isStreaming) wakeLock.acquire()
                } catch (failure: Exception) {
                    if (!warned && failure !is CancellationException) {
                        warned = true
                        log.w("ScreenAwake.acquire", "Could not keep the screen awake: type=${failure.javaClass.name}")
                    }
                }
            }
        } finally {
            // This worker owns a non-reference-counted lock. A failed release can leave it marked held.
            if (!tryReleaseScreenWakeLock(screenWakeLock)) {
                tryReleaseScreenWakeLock(screenWakeLock, finalAttempt = true)
            }
        }
    }

    private fun tryReleaseScreenWakeLock(screenWakeLock: PowerManager.WakeLock?, finalAttempt: Boolean = false): Boolean {
        return try {
            if (screenWakeLock?.isHeld == true) screenWakeLock.release()
            true
        } catch (failure: Exception) {
            if (finalAttempt) log.reportMjpegFailure("ScreenAwake.release", "Could not release the screen wake lock", failure)
            false
        }
    }

    private fun acceptStop(reason: StopReason) {
        synchronized(stateGate) {
            val snapshot = state.value
            commitCaptureStateLocked(snapshot.copy(stopReason = snapshot.stopReason ?: reason))
        }
    }

    private fun failCapture(stage: String, cause: Throwable, problem: ScreenCaptureProblem? = null) {
        synchronized(stateGate) {
            val snapshot = state.value
            commitCaptureStateLocked(
                snapshot.copy(
                    captureFailure = snapshot.captureFailure ?: Failure(
                        stage = stage,
                        cause = cause,
                        startupProblem = if (snapshot.startSucceeded) null else problem,
                    ),
                    stopReason = snapshot.stopReason ?: StopReason.Error,
                ),
            )
        }
    }

    // Capture state may contain a placeholder for the UI and analytics. Only the Engine knows its actual cause.
    @SuppressLint("InlinedApi")
    private fun reportCaptureFailure(terminalProblem: ScreenCaptureProblem? = null) {
        val snapshot = state.value
        val failure = snapshot.captureFailure ?: return
        if (captureReported) return
        captureReported = true
        val cause = if (failure.stage == "Engine.state") terminalCause else failure.cause
        if (cause is ConsentLaunchException || (failure.stage == "Startup.foreground" && snapshot.stopReason == StopReason.Shutdown)) return
        if (cause.sharesCauseWith(cleanupCause) || cause.sharesCauseWith(http.info.value.fatalCause)) return
        captureCause = cause
        val stage = if (snapshot.startSucceeded && failure.stage == "Engine.start") "Engine.run" else failure.stage
        val problem = failure.startupProblem ?: terminalProblem ?: (cause as? ScreenCaptureException)?.problem
            ?: snapshot.engineState?.takeIf { it.phase == Phase.Failed }?.problem
        var details = "stage=$stage, started=${snapshot.startSucceeded}, problem=${problem ?: "none"}, osIncremental=${Build.VERSION.INCREMENTAL}, "
        if (stage == "Startup.projection" && cause is SecurityException) {
            val actual = runCatching(readForegroundServiceType).getOrNull()
            details += "fgs=$actual, requested=${ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION}, "
        }
        if (!snapshot.startSucceeded && problem == ScreenCaptureProblem.InvalidRequest) {
            log.w("Capture.failure", "MJPEG capture failed: ${details}type=${cause?.javaClass?.name ?: "none"}")
        } else {
            log.reportMjpegFailure("Capture.failure", "MJPEG capture failed", cause, details)
        }
    }

    private fun reportCleanupFailure(stage: String, cause: Throwable?) {
        if (cleanupCause != null || cause is CancellationException || cause.sharesCauseWith(captureCause)) return
        cleanupCause = cause
        var details = "step=$stage, "
        if (stage == "Cleanup.foreground") {
            val snapshot = state.value
            details += "started=${snapshot.startSucceeded}, stop=${snapshot.stopReason}, engineStop=${snapshot.engineState?.stopReason}, " +
                    "captureStage=${snapshot.captureFailure?.stage ?: "none"}, osIncremental=${Build.VERSION.INCREMENTAL}, "
        }
        log.reportMjpegFailure("Cleanup.failure", "MJPEG cleanup failed", cause, details)
    }

    private fun failCleanup(stage: String, cause: Throwable) {
        synchronized(stateGate) {
            val snapshot = state.value
            commitCaptureStateLocked(
                snapshot.copy(
                    cleanupFailure = snapshot.cleanupFailure ?: Failure(stage, cause),
                    stopReason = snapshot.stopReason ?: StopReason.Error,
                ),
            )
        }
        reportCleanupFailure(stage, cause)
    }

    private fun failMediaStop(cause: Throwable) {
        // A failed terminal publication can leave the selected failure out of the state flow.
        val outcome = (cause as? ScreenCaptureShutdownException)?.outcome
        if (outcome is ScreenCaptureState.Failed) {
            failCapture("Engine.state", IllegalStateException("Engine capture failed: ${outcome.problem}"))
            reportCaptureFailure(outcome.problem)
        }
        failCleanup("Cleanup.media", cause)
    }

    private fun completeCleanup(succeeded: Boolean) {
        synchronized(stateGate) {
            commitCaptureStateLocked(state.value.copy(cleanupSucceeded = succeeded))
        }
    }

    /** Read [MjpegEngineSession.currentState] under the gate so a delayed notification cannot overwrite a newer frame observation. */
    private fun refreshEngineStateLocked(engineSession: MjpegEngineSession): MjpegEngineState {
        val engineState = engineSession.currentState
        val snapshot = state.value
        if (engineState == snapshot.engineState) return engineState

        val stopReason = when (engineState.phase) {
            Phase.Failed -> StopReason.Error
            Phase.Stopped -> StopReason.System
            else -> null
        }
        commitCaptureStateLocked(
            snapshot.copy(
                engineState = engineState,
                captureFailure = snapshot.captureFailure ?: if (engineState.phase == Phase.Failed) {
                    snapshot.failureFromEngineState(engineState)
                } else null,
                stopReason = snapshot.stopReason ?: stopReason,
            ),
        )
        return engineState
    }

    private fun State.failureFromEngineState(engineState: MjpegEngineState): Failure = Failure(
        stage = "Engine.state",
        cause = IllegalStateException("Engine capture failed: ${engineState.problem}"),
        startupProblem = if (startSucceeded) null else engineState.problem,
    )

    /** Commit the effective phase and generation together; HTTP only applies this session's decision. */
    private fun commitCaptureStateLocked(candidate: State) {
        val previous = state.value
        // Reconfiguration keeps the current generation, so a live JPEG can stay visible.
        // After suspension revokes it, only Active creates a new one.
        val captureGeneration = when (candidate.status) {
            Status.Active -> previous.captureGeneration ?: Any()
            Status.WaitingForPermission, Status.Starting, Status.Reconfiguring -> previous.captureGeneration
            Status.Suspended, Status.Failed, Status.Stopping, Status.Stopped -> null
        }
        val firstStopReason = candidate.stopReason?.takeIf { previous.stopReason == null }
        val stopAcceptedAt = if (firstStopReason != null) {
            val now = SystemClock.elapsedRealtime()
            analytics.stopAccepted(firstStopReason, now) { http.info.value.countActiveConsumers() }
            now
        } else previous.stopAcceptedAtElapsedMillis
        val next = candidate.copy(captureGeneration = captureGeneration, stopAcceptedAtElapsedMillis = stopAcceptedAt)
        state.value = next
        if (firstStopReason != null) keepScreenAwakeUpdates.close()
        if (previous.status != next.status || previous.captureGeneration !== captureGeneration) {
            http.updateCaptureStatus(id, next.status, captureGeneration)
        }
    }

    /** Retain the latest dynamic settings through consent and startup. Ignore changes after Stop. */
    fun updateImageSettings(imageSettings: ImageSettings) {
        if (!state.value.isStopRequested) desiredImageSettings.value = imageSettings
    }

    /**
     * Wait without starting or stopping capture. True confirms required cleanup even if capture failed.
     * This includes completion of any JPEG consumer and wake lock worker started by this attempt.
     * Wake lock failures do not change the result, so true does not confirm that the lock was released.
     * Cancelling the waiter does not cancel capture or its cleanup.
     */
    suspend fun awaitCleanup(): Boolean = state.mapNotNull { it.cleanupSucceeded }.first()

    private suspend fun CoroutineScope.runCaptureAttempt() {
        var grant: ScreenCaptureAccess.Grant? = null
        var projectionBeforeHandoff: MediaProjection? = null
        var engineSession: MjpegEngineSession? = null
        var jpegSubscription: Job? = null
        var screenWakeLockJob: Job? = null
        var diagnosticsJob: Job? = null
        val attemptJob = currentCoroutineContext().job

        // Stop is published before the attempt Job is cancelled. Either signal closes startup.
        fun canContinueStartup(): Boolean = attemptJob.isActive && !state.value.isStopRequested

        var failureStage = "Startup.consent"
        try {
            synchronized(stateGate) {
                if (!canContinueStartup()) return
                val snapshot = state.value
                http.updateCaptureStatus(id, snapshot.status, snapshot.captureGeneration)
            }
            val prepareForeground = {
                failureStage = "Startup.foreground"
                canContinueStartup() && enterForeground()
            }
            if (!canContinueStartup()) return
            val consentResult = analytics.requestConsent(captureAccess, attemptJob, prepareForeground)
            grant = when (consentResult) {
                is ScreenCaptureAccess.ConsentResult.Granted -> consentResult.grant
                is ScreenCaptureAccess.ConsentResult.NotGranted -> {
                    acceptStop(StopReason.User)
                    return
                }
            }

            if (!canContinueStartup()) return
            failureStage = "Startup.projection"
            projectionBeforeHandoff = captureAccess.createProjection(grant, retryAfterRecentForegroundPreparation = false)
            if (!canContinueStartup()) return
            failureStage = "Engine.creation"
            val createdEngineSession = engineFactory.create(
                context = context,
                mediaProjection = projectionBeforeHandoff,
                backendMode = jpegBackendMode,
            )
            engineSession = createdEngineSession
            // The Engine now owns the projection; cleanup must stop the session instead.
            projectionBeforeHandoff = null
            failureStage = "Startup.projectionHandoff"
            captureAccess.finishProjectionCreation(id)

            if (!canContinueStartup()) return
            failureStage = "Engine.registration"
            // Keep delivery outside the Engine observer scope. A pending callback must not delay requestStop.
            jpegSubscription = launchJpegSubscription(createdEngineSession, attemptJob)
            if (!canContinueStartup()) return

            screenWakeLockJob = launch(Dispatchers.IO) { runScreenWakeLockWorker() }
            if (!canContinueStartup()) return
            failureStage = "Engine.start"
            // Diagnostic events are lossy. Retain only the cause and require a confirmed failure before reporting.
            diagnosticsJob = controllerScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                createdEngineSession.diagnosticEvents.collect { event ->
                    if (event.source == "SessionCoordinator" && event.eventName == "TerminalFailure") terminalCause = event.cause
                }
            }
            runEngineSession(createdEngineSession)
        } catch (cause: ScreenCaptureShutdownException) {
            failMediaStop(cause)
        } catch (_: CancellationException) {
            synchronized(stateGate) {
                val engineStateAtCancellation = engineSession?.currentState
                if (engineStateAtCancellation?.phase == Phase.Failed) {
                    val snapshot = state.value
                    commitCaptureStateLocked(
                        snapshot.copy(
                            captureFailure = snapshot.captureFailure ?: snapshot.failureFromEngineState(engineStateAtCancellation),
                            stopReason = snapshot.stopReason ?: StopReason.Error,
                        ),
                    )
                }
            }
        } catch (cause: Throwable) {
            // The state observer can win the race against start throwing the actual failure.
            if (failureStage == "Engine.start" && terminalCause == null) terminalCause = cause
            failCapture(failureStage, cause, problem = (cause as? ScreenCaptureException)?.problem)
        } finally {
            try {
                analytics.finishStartupIfPending(state.value.captureFailure)
                acceptStop(StopReason.System)
                reportCaptureFailure()
                cleanUpCaptureAttempt(grant, projectionBeforeHandoff, engineSession, jpegSubscription, screenWakeLockJob)
            } finally {
                diagnosticsJob?.cancel()
            }
        }
    }

    private fun CoroutineScope.launchJpegSubscription(engineSession: MjpegEngineSession, attemptJob: Job): Job =
        launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                engineSession.consumeFrames { frame ->
                    offerFrame(engineSession, frame)
                    if (state.value.isStopRequested) attemptJob.cancel()
                }
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Throwable) {
                failCapture("Engine.registration", cause)
                attemptJob.cancel()
            }
        }

    private fun offerFrame(engineSession: MjpegEngineSession, frame: MjpegBorrowedJpeg) {
        runCatching {
            val captureGeneration = synchronized(stateGate) {
                refreshEngineStateLocked(engineSession)
                state.value.captureGeneration
            }
            if (captureGeneration != null) {
                val byteCount = frame.byteCount
                http.offerJpeg(captureGeneration, byteCount) { bytes ->
                    check(frame.copyTo(bytes) == byteCount) { "Incomplete JPEG copy" }
                }
            }
        }.onFailure { cause ->
            failCapture("Output.frame", cause)
        }
    }

    private suspend fun runEngineSession(engineSession: MjpegEngineSession): Unit = coroutineScope {
        val initialSettings = desiredImageSettings.value
        val initialParameters = initialSettings.toScreenCaptureParameters()
        val initialQuality = initialSettings.jpegQuality
        if (!engineSession.tryUpdateQuality(initialQuality)) return@coroutineScope

        // Parameter submission must not backpressure terminal-state handling.
        engineSession.stateNotifications.onEach {
            val engineState = synchronized(stateGate) { refreshEngineStateLocked(engineSession) }
            log.v("Engine.state", "state=${engineState.phase.name}")
            val isTerminal = engineState.phase == Phase.Failed || engineState.phase == Phase.Stopped
            if (isTerminal) {
                this@coroutineScope.cancel()
            }
        }.catch { cause ->
            failCapture("Engine.stateObservation", cause)
            this@coroutineScope.cancel()
        }.launchIn(this)

        var lastSubmittedParameters = initialParameters
        var lastSubmittedQuality = initialQuality
        combine(desiredImageSettings, state) { settings, captureState ->
            if (state.value.isStopRequested) return@combine
            val quality = settings.jpegQuality
            if (quality != lastSubmittedQuality && engineSession.tryUpdateQuality(quality)) {
                lastSubmittedQuality = quality
            }
            val canSubmitParameters = when (captureState.status) {
                Status.Active, Status.Reconfiguring, Status.Suspended -> true
                else -> false
            }
            if (!canSubmitParameters || state.value.isStopRequested) return@combine
            val parameters = settings.toScreenCaptureParameters()
            if (parameters == lastSubmittedParameters) return@combine
            if (engineSession.tryUpdate(parameters)) {
                lastSubmittedParameters = parameters
            } else {
                log.d("Engine.imageUpdate", "Parameter update admission closed")
            }
        }.launchIn(this)

        launchStatisticsCollection(engineSession, this)

        // A failed shutdown dispatch can leave both start and the state observer waiting.
        launch {
            engineSession.awaitStopped()
            synchronized(stateGate) { refreshEngineStateLocked(engineSession) }
            this@coroutineScope.cancel()
        }

        when (engineSession.start(initialParameters)) {
            ScreenCaptureStart.Ready -> synchronized(stateGate) {
                if (!state.value.isStopRequested) {
                    commitCaptureStateLocked(state.value.copy(startSucceeded = true))
                    analytics.started({ http.info.value.countActiveConsumers() }, SystemClock.elapsedRealtime())
                    // A pre-start count could suppress the first change after the startup snapshot.
                    analytics.observeConsumers({ http.info }, this)
                }
            }

            ScreenCaptureStart.Stopped -> {
                acceptStop(StopReason.System)
                cancel()
            }
        }
        awaitCancellation()
    }

    private fun launchStatisticsCollection(engineSession: MjpegEngineSession, scope: CoroutineScope) {
        val jpegStatsWithFps = flow {
            var previousPublishedFrameCount: Long? = null
            var previousSampledAtMillis = 0L
            while (true) {
                val jpegStats = engineSession.snapshotJpegStats()
                val sampledAtMillis = SystemClock.elapsedRealtime()
                val currentFps = calculateMjpegCurrentFps(
                    previousPublishedFrameCount,
                    jpegStats.publishedFrameCount,
                    sampledAtMillis - previousSampledAtMillis,
                )
                previousPublishedFrameCount = jpegStats.publishedFrameCount
                previousSampledAtMillis = sampledAtMillis
                emit(jpegStats to currentFps)
                delay(1.seconds)
            }
        }
        combine(engineSession.captureStats, jpegStatsWithFps) { captureStats, (jpegStats, currentFps) ->
            publishSessionStatistics(captureStats, jpegStats, currentFps)
        }.catch { cause ->
            warnStatistics("Statistics observation failed", cause)
            clearCurrentFps()
        }.launchIn(scope)
    }

    private fun warnStatistics(message: String, cause: Throwable) {
        if (statisticsWarning || cause is CancellationException || cause is OutOfMemoryError) return
        statisticsWarning = true
        log.w("Engine.statsObservation", "$message: type=${cause.javaClass.name}")
    }

    private fun clearCurrentFps() {
        val previous = sessionStatistics ?: return
        if (previous.currentFps != null) publishSessionStatistics(previous.captureStats, previous.jpegStats)
    }

    private fun publishSessionStatistics(captureStats: ScreenCaptureStats, jpegStats: JpegStats, currentFps: Double? = null) {
        sessionStatistics = SessionStatistics(captureStats, jpegStats, currentFps)
        onStatisticsChanged()
    }

    /** Stop media promptly. Join the JPEG and wake lock workers before releasing capture foreground. */
    private suspend fun cleanUpCaptureAttempt(
        grant: ScreenCaptureAccess.Grant?,
        projectionBeforeHandoff: MediaProjection?,
        engineSession: MjpegEngineSession?,
        jpegSubscription: Job?,
        screenWakeLockJob: Job?,
    ): Unit = withContext(NonCancellable) {
        var cleanupSucceeded = false
        try {
            jpegSubscription?.cancel()
            val mediaStopResult = runCatching {
                if (engineSession != null) {
                    engineSession.requestStop()
                    engineSession.awaitStopped()
                } else {
                    projectionBeforeHandoff?.stop()
                }
            }
            analytics.mediaStopAttemptFinished(SystemClock.elapsedRealtime())
            mediaStopResult.onFailure(::failMediaStop)
            try {
                if (engineSession != null) {
                    // In-flight encoding can still affect later JPEG snapshots.
                    val finalStats = try {
                        engineSession.captureStats.value to engineSession.snapshotJpegStats()
                    } catch (cause: Throwable) {
                        warnStatistics("Final statistics read failed", cause)
                        null
                    }
                    if (finalStats == null) clearCurrentFps()
                    else publishSessionStatistics(finalStats.first, finalStats.second)
                    synchronized(stateGate) { refreshEngineStateLocked(engineSession) }
                }
            } finally {
                runCatching { captureAccess.finishProjectionCreation(id) }
                    .onFailure { cause ->
                        failCleanup("Cleanup.projectionCreation", cause)
                    }
                jpegSubscription?.join()
                screenWakeLockJob?.join()
            }

            if (state.value.cleanupFailure == null) {
                runCatching { leaveForeground() }
                    .onFailure { cause ->
                        failCleanup("Cleanup.foreground", cause)
                    }
            }

            // Offer reuse only after confirmed startup and a User Stop that the Engine reports as Requested.
            // The callback separately refuses reuse after module failure or shutdown.
            val snapshot = state.value
            val canOfferConsentForReuse = snapshot.cleanupFailure == null && snapshot.startSucceeded && snapshot.captureFailure == null &&
                    snapshot.stopReason == StopReason.User &&
                    snapshot.engineState?.phase == Phase.Stopped && snapshot.engineState.stopReason == ScreenCaptureStopReason.Requested
            if (canOfferConsentForReuse && grant != null) {
                runCatching { saveConsentIfAdmitted(grant) }.onFailure { cause -> failCleanup("Cleanup.consentReuse", cause) }
            }
            cleanupSucceeded = state.value.cleanupFailure == null
        } catch (cause: Throwable) {
            failCleanup("Cleanup.capture", cause)
        } finally {
            reportCaptureFailure()
            completeCleanup(cleanupSucceeded)
        }
    }

    private fun ImageSettings.toScreenCaptureParameters(): ScreenCaptureParameters = ScreenCaptureParameters(
        sourceRegion = sourceRegion,
        crop = effectiveCropInsets,
        outputSize = when (outputSelection) {
            ImageSettings.OutputSelection.Scale -> OutputSize.ScaleFactor(scalePercent / 100.0)
            ImageSettings.OutputSelection.TargetSize -> checkNotNull(targetSize)
        },
        rotation = rotation,
        mirror = mirror,
        colorMode = colorMode,
        frameRate = frameRate,
    )
}

@VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
internal fun calculateMjpegCurrentFps(
    previousPublishedFrameCount: Long?,
    publishedFrameCount: Long,
    sampleIntervalMillis: Long,
): Double? = if (previousPublishedFrameCount != null && publishedFrameCount >= previousPublishedFrameCount && sampleIntervalMillis > 0L) {
    (publishedFrameCount - previousPublishedFrameCount).toDouble() / sampleIntervalMillis.milliseconds.toDouble(DurationUnit.SECONDS)
} else null
