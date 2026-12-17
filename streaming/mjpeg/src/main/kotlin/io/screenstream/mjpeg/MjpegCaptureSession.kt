package io.screenstream.mjpeg

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureShutdownException
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.jpeg.JpegBackendMode
import io.screenstream.capture.jpeg.JpegStats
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.koin.core.parameter.parametersOf
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.DurationUnit

/**
 * One inert capture attempt; call [start] once before [requestStop] or [updateImageSettings].
 * Admit a replacement only after successful required capture cleanup. Cancellation requests shutdown;
 * entered cleanup continues in NonCancellable.
 *
 * This session owns capture phase and generation; [http] applies them without entering this session.
 * Register the fresh [initialCaptureGeneration] with HTTP before [start]. JPEG offers carry the generation
 * captured under the state gate, then synchronously copy borrowed bytes outside the gates. The copier is
 * valid only during that callback on its thread; never retain it. Callback failure ends capture.
 * [enterForeground] runs synchronously on Main after consent and before grant delivery. Its true
 * result confirms foreground API completion. [leaveForeground] follows media cleanup and tolerates
 * rollback before promotion. Technical foreground failures throw.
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
    private val onStatisticsChanged: () -> Unit = {},
    private val engineFactory: MjpegEngineFactory = DefaultMjpegEngineFactory,
    private val analytics: MjpegSessionAnalytics? = null,
    private val readForegroundServiceType: () -> Int? = { null },
) : KoinComponent {
    private val log: Logger by inject { parametersOf(this) }

    class SessionStatistics(val captureStats: ScreenCaptureStats, val jpegStats: JpegStats, val currentFps: Double?) {
        val staleProductionReasons: Long get() = saturatingSum(captureStats.staleInputDropCount, jpegStats.staleFrameCount)
        val failedProductionReasons: Long get() = saturatingSum(captureStats.failedInputDropCount, jpegStats.encodingFailureCount)
        val totalProductionReasons: Long get() = saturatingSum(staleProductionReasons, failedProductionReasons)

        private fun saturatingSum(left: Long, right: Long): Long = left + minOf(right, Long.MAX_VALUE - left)
    }

    /** Written by the statistics collector, then by cleanup after that collector has finished. */
    @Volatile
    var sessionStatistics: SessionStatistics? = null
        private set

    /** First accepted Stop cause; later failures do not replace it. */
    enum class StopReason {
        /** The user requested Stop, or consent acquisition returned no grant. */
        User,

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
        /** First acquisition or capture failure. */
        val captureFailure: Failure? = null,
        /** First resource-release failure. */
        val cleanupFailure: Failure? = null,
        /**
         * Outcome of this adapter's cleanup operations, null until they finish; separate from capture success.
         * Engine stop confirms logical shutdown and projection stop, not all internal Engine resource cleanup.
         * Optional screen-wake-lock errors only log and do not affect this outcome.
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

            /** Ready to produce JPEGs; [State.isStreaming] reports confirmed startup. */
            Active,

            Reconfiguring,

            Suspended,

            /** Stop was accepted; adapter cleanup is pending. */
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
         */
        data class Failure(val stage: String, val cause: Throwable)

        /** Retained failure outranks Engine state and successful cleanup, keeping Failed until a new attempt. */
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

        /** Whether capture started successfully and has not accepted Stop or failed. Suspended capture still counts. */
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
            get() = when {
                engineState?.phase == Phase.Suspended && status == Status.Suspended -> when (engineState.problem) {
                    ScreenCaptureProblem.InvalidRequest -> SuspensionProblem.InvalidRequest
                    ScreenCaptureProblem.CaptureUnavailable -> SuspensionProblem.CaptureUnavailable
                    ScreenCaptureProblem.ResourceExhausted -> SuspensionProblem.ResourceExhausted
                    ScreenCaptureProblem.InternalFailure, ScreenCaptureProblem.UnsupportedColorSpace, null ->
                        error("Unexpected suspension problem: ${engineState.problem}")
                }

                else -> null
            }
    }

    private val desiredImageSettings = MutableStateFlow(initialImageSettings)
    private val jpegBackendMode: JpegBackendMode = initialImageSettings.jpegBackendMode
    private lateinit var captureJob: Job

    // Lock order: session state gate → HTTP control monitor → JPEG store monitor. Copy outside all three.
    private val stateGate = Any()
    private var screenWakeLock: PowerManager.WakeLock? = null

    /**
     * Latest read-only snapshot; collection does not start or stop work. Intermediate values may be skipped,
     * while capture failure, cleanup failure and the cleanup outcome remain available.
     */
    val state: StateFlow<State>
        field = MutableStateFlow(State(captureGeneration = initialCaptureGeneration))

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
            synchronized(stateGate) {
                val snapshot = state.value
                if (snapshot.cleanupSucceeded == null) {
                    commitCaptureStateLocked(
                        snapshot.copy(
                            stopReason = snapshot.stopReason ?: if (failure == null) StopReason.System else StopReason.Error,
                            cleanupFailure = snapshot.cleanupFailure ?: failure,
                            cleanupSucceeded = failure == null,
                        )
                    )
                }
            }
        }
    }

    /** Retain the first Stop cause and request cancellation without waiting for JPEG callbacks or cleanup. */
    fun requestStop(reason: StopReason) {
        acceptStop(reason)
        captureJob.cancel()
    }

    @Suppress("DEPRECATION")
    @SuppressLint("WakelockTimeout") // The capture lifetime owns this lock; terminal paths release it directly.
    fun updateScreenAwake(enabled: Boolean) {
        synchronized(stateGate) {
            if (enabled && state.value.isStreaming) {
                try {
                    val wakeLock = screenWakeLock ?: checkNotNull(context.getSystemService(PowerManager::class.java))
                        .newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "ScreenStream:MJPEG:KeepScreenAwake")
                        .also {
                            screenWakeLock = it
                            it.setReferenceCounted(false)
                        }
                    if (!wakeLock.isHeld) wakeLock.acquire()
                } catch (failure: Exception) {
                    log.e("ScreenAwake.acquire", "Could not keep the screen awake", failure)
                }
            } else {
                releaseScreenAwakeLocked()
            }
        }
    }

    private fun releaseScreenAwakeLocked() {
        try {
            screenWakeLock?.let { if (it.isHeld) it.release() }
        } catch (failure: Exception) {
            log.e("ScreenAwake.release", "Could not release the screen wake lock", failure)
        }
    }

    private fun acceptStop(reason: StopReason) {
        synchronized(stateGate) {
            val snapshot = state.value
            commitCaptureStateLocked(snapshot.copy(stopReason = snapshot.stopReason ?: reason))
        }
    }

    private fun failCapture(stage: String, cause: Throwable) {
        synchronized(stateGate) {
            val snapshot = state.value
            commitCaptureStateLocked(
                snapshot.copy(
                    captureFailure = snapshot.captureFailure ?: Failure(stage, cause),
                    stopReason = snapshot.stopReason ?: StopReason.Error,
                )
            )
        }
    }

    private fun failCleanup(stage: String, cause: Throwable) {
        synchronized(stateGate) {
            val snapshot = state.value
            commitCaptureStateLocked(
                snapshot.copy(
                    cleanupFailure = snapshot.cleanupFailure ?: Failure(stage, cause),
                    stopReason = snapshot.stopReason ?: StopReason.Error,
                )
            )
        }
    }

    private fun failMediaStop(cause: Throwable) {
        // A failed terminal publication can leave the selected failure out of the state flow.
        val outcome = (cause as? ScreenCaptureShutdownException)?.outcome
        if (outcome is ScreenCaptureState.Failed) {
            failCapture("Engine.state", IllegalStateException("Engine capture failed: ${outcome.problem}"))
        }
        failCleanup("Cleanup.media", cause)
    }

    private fun completeCleanup(succeeded: Boolean) {
        synchronized(stateGate) {
            val snapshot = state.value
            commitCaptureStateLocked(
                snapshot.copy(
                    cleanupSucceeded = succeeded,
                    stopReason = snapshot.stopReason ?: if (succeeded) StopReason.System else StopReason.Error,
                )
            )
        }
    }

    /** Read fresh facts under the gate; a delayed Flow payload cannot overwrite a newer frame observation. */
    private fun refreshEngineStateLocked(engineSession: MjpegEngineSession): MjpegEngineState {
        val engineState = engineSession.currentState
        val snapshot = state.value
        val stopReason = when (engineState.phase) {
            Phase.Failed -> StopReason.Error
            Phase.Stopped -> StopReason.System
            else -> null
        }
        commitCaptureStateLocked(
            snapshot.copy(
                engineState = engineState,
                captureFailure = snapshot.captureFailure ?: if (engineState.phase == Phase.Failed) failureFromEngineState(engineState) else null,
                stopReason = snapshot.stopReason ?: stopReason,
            )
        )
        return engineState
    }

    private fun failureFromEngineState(engineState: MjpegEngineState): Failure = Failure(
        stage = "Engine.state",
        cause = IllegalStateException("Engine capture failed: ${engineState.problem}"),
    )

    /** Commit the effective phase and generation together; HTTP only applies this session's decision. */
    private fun commitCaptureStateLocked(candidate: State) {
        val previous = state.value
        val captureGeneration = when (candidate.status) {
            Status.Active -> previous.captureGeneration ?: Any()
            Status.WaitingForPermission, Status.Starting, Status.Reconfiguring -> previous.captureGeneration
            Status.Suspended, Status.Failed, Status.Stopping, Status.Stopped -> null
        }
        val next = candidate.copy(captureGeneration = captureGeneration)
        if (previous.stopReason == null && next.stopReason != null) {
            analytics?.stopAccepted(next.stopReason, SystemClock.elapsedRealtime()) { countActiveConsumers() }
        }
        state.value = next
        if (next.isStopRequested) releaseScreenAwakeLocked()
        if (previous.status != next.status || previous.captureGeneration !== captureGeneration) {
            http.updateCaptureStatus(id, next.status, captureGeneration)
        }
    }

    /** Retain the latest dynamic settings through consent and startup. Ignore changes after Stop. */
    fun updateImageSettings(imageSettings: ImageSettings) {
        if (!state.value.isStopRequested) desiredImageSettings.value = imageSettings
    }

    /**
     * Wait without starting or stopping capture. True confirms successful required capture cleanup, including exact
     * JPEG consumer completion, even if capture failed. Cancelling the waiter does not cancel capture or its cleanup.
     */
    suspend fun awaitCleanup(): Boolean = checkNotNull(state.first { it.cleanupSucceeded != null }.cleanupSucceeded)

    private suspend fun CoroutineScope.runCaptureAttempt() {
        var consent: ScreenCaptureAccess.Grant? = null
        var projectionBeforeHandoff: MediaProjection? = null
        var engineSession: MjpegEngineSession? = null
        var jpegSubscription: Job? = null
        var failureStage = "Startup.consent"
        try {
            synchronized(stateGate) {
                val snapshot = state.value
                if (!snapshot.isStopRequested) {
                    http.updateCaptureStatus(id, snapshot.status, snapshot.captureGeneration)
                }
            }
            val prepareForeground = {
                failureStage = "Startup.foreground"
                enterForeground()
            }
            val attemptJob = currentCoroutineContext().job
            val consentResult = analytics?.requestConsent(captureAccess, attemptJob, prepareForeground)
                ?: captureAccess.requestConsent(id, attemptJob, prepareForeground)
            consent = when (consentResult) {
                is ScreenCaptureAccess.ConsentResult.Granted -> consentResult.grant
                is ScreenCaptureAccess.ConsentResult.NotGranted -> {
                    acceptStop(StopReason.User)
                    return
                }
            }

            failureStage = "Startup.projection"
            projectionBeforeHandoff = captureAccess.createProjection(consent, retryAfterRecentForegroundPreparation = false)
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

            failureStage = "Engine.registration"
            // Keep delivery outside the Engine observer scope. A pending callback must not delay requestStop.
            jpegSubscription = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    createdEngineSession.consumeFrames { frame ->
                        offerFrame(createdEngineSession, frame)
                        if (state.value.isStopRequested) attemptJob.cancel()
                    }
                } catch (cause: CancellationException) {
                    throw cause
                } catch (cause: Throwable) {
                    failCapture("Engine.registration", cause)
                    attemptJob.cancel()
                }
            }
            ensureActive()

            failureStage = "Engine.start"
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
                            captureFailure = snapshot.captureFailure ?: failureFromEngineState(engineStateAtCancellation),
                            stopReason = snapshot.stopReason ?: StopReason.Error,
                        )
                    )
                }
            }
        } catch (cause: Throwable) {
            if (failureStage == "Startup.projection" && cause is SecurityException &&
                cause.message == "Media projections require a foreground service of type " +
                "ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION"
            ) {
                @SuppressLint("InlinedApi")
                val requested = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                val actual = runCatching(readForegroundServiceType).getOrNull()
                log.w("Startup.projection", "fgs=$actual requested=$requested attemptId=${id.uuid}")
            }
            failCapture(failureStage, cause)
        } finally {
            analytics?.startupFinished(state.value.captureFailure)
            acceptStop(StopReason.System)
            cleanupCaptureAttempt(consent, projectionBeforeHandoff, engineSession, jpegSubscription)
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
        val initialParameters = initialSettings.captureParameters()
        val initialQuality = initialSettings.jpegQuality
        if (!engineSession.tryUpdateQuality(initialQuality)) return@coroutineScope
        analytics?.observeConsumers({ http.info }, this)
        // Parameter submission must not backpressure terminal-state handling.
        engineSession.states.onEach {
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
            val parameters = settings.captureParameters()
            if (parameters == lastSubmittedParameters) return@combine
            if (engineSession.tryUpdate(parameters)) {
                lastSubmittedParameters = parameters
            } else {
                log.d("Engine.imageUpdate", "Parameter update admission closed")
            }
        }.launchIn(this)

        launchStatisticsCollection(engineSession, this)

        engineSession.diagnosticEvents.onEach { event ->
            val cause = event.cause
            if (event.source == "SessionCoordinator" && event.eventName == "TerminalFailure") {
                log.w(
                    "Engine.terminalFailure",
                    "Engine terminal failure: attemptId=${id.uuid}, causeType=${cause?.javaClass?.name ?: "none"}, " +
                            "framesProduced=${engineSession.snapshotStats().publishedFrameCount}",
                )
            }
        }.launchIn(this)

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
                    analytics?.started({ countActiveConsumers() }, SystemClock.elapsedRealtime())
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
            var previousReceivedAtMillis = 0L
            while (true) {
                val jpegStats = engineSession.snapshotStats()
                val receivedAtMillis = SystemClock.elapsedRealtime()
                val currentFps = calculateMjpegCurrentFps(
                    previousPublishedFrameCount,
                    jpegStats.publishedFrameCount,
                    receivedAtMillis - previousReceivedAtMillis,
                )
                previousPublishedFrameCount = jpegStats.publishedFrameCount
                previousReceivedAtMillis = receivedAtMillis
                log.v("Engine.stats", "frames=${jpegStats.publishedFrameCount}, currentFps=$currentFps")
                emit(jpegStats to currentFps)
                delay(1_000)
            }
        }
        combine(engineSession.captureStats, jpegStatsWithFps) { captureStats, (jpegStats, currentFps) ->
            publishSessionStatistics(captureStats, jpegStats, currentFps)
        }.catch { cause ->
            log.e("Engine.statsObservation", "Statistics observation failed", cause)
        }.launchIn(scope)
    }

    private fun publishSessionStatistics(captureStats: ScreenCaptureStats, jpegStats: JpegStats, currentFps: Double? = null) {
        sessionStatistics = SessionStatistics(captureStats, jpegStats, currentFps)
        onStatisticsChanged()
    }

    private fun countActiveConsumers(): Int = http.info.value.clients.count { it.state == HttpDelivery.ClientInfo.State.Active }

    /** Stop media without waiting for a selected JPEG callback. Foreground release requires both completions. */
    private suspend fun cleanupCaptureAttempt(
        consent: ScreenCaptureAccess.Grant?,
        projectionBeforeHandoff: MediaProjection?,
        engineSession: MjpegEngineSession?,
        jpegSubscription: Job?,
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
            analytics?.mediaStopped(SystemClock.elapsedRealtime())
            val mediaStopSucceeded = mediaStopResult.onFailure(::failMediaStop).isSuccess
            try {
                if (engineSession != null) {
                    // In-flight encoding can still affect later JPEG snapshots.
                    publishSessionStatistics(engineSession.captureStats.value, engineSession.snapshotStats())
                    synchronized(stateGate) { refreshEngineStateLocked(engineSession) }
                }
            } finally {
                runCatching { captureAccess.finishProjectionCreation(id) }
                    .onFailure { cause ->
                        failCleanup("Cleanup.projectionCreation", cause)
                    }
                jpegSubscription?.join()
            }

            val snapshot = state.value
            val canReuseConsent = snapshot.cleanupFailure == null && snapshot.startSucceeded && snapshot.captureFailure == null &&
                    (snapshot.stopReason == StopReason.User || snapshot.stopReason == StopReason.Shutdown) &&
                    snapshot.engineState?.phase == Phase.Stopped && snapshot.engineState.stopReason == ScreenCaptureStopReason.Requested
            if (canReuseConsent && consent != null) {
                runCatching { captureAccess.saveConsentForReuse(consent) }
                    .onFailure { cause ->
                        failCleanup("Cleanup.consentReuse", cause)
                    }
            }
            if (mediaStopSucceeded && state.value.cleanupFailure == null) {
                runCatching { leaveForeground() }
                    .onFailure { cause ->
                        failCleanup("Cleanup.foreground", cause)
                    }
            }
            cleanupSucceeded = state.value.cleanupFailure == null
        } catch (cause: Throwable) {
            failCleanup("Cleanup.capture", cause)
        } finally {
            completeCleanup(cleanupSucceeded)
        }
    }

    private fun ImageSettings.captureParameters(): ScreenCaptureParameters = ScreenCaptureParameters(
        sourceRegion = sourceRegion,
        crop = if (cropEnabled) cropInsets else CropInsetsPx.ZERO,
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
    receiptIntervalMillis: Long,
): Double? = if (previousPublishedFrameCount != null && publishedFrameCount >= previousPublishedFrameCount && receiptIntervalMillis > 0L) {
    (publishedFrameCount - previousPublishedFrameCount).toDouble() / receiptIntervalMillis.milliseconds.toDouble(DurationUnit.SECONDS)
} else null
