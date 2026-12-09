package io.screenstream.capture.internal.session

import android.media.projection.MediaProjection
import android.os.Build
import android.os.HandlerThread
import io.screenstream.capture.ScreenCaptureDiagnosticEvent
import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.encoder.CaptureInputChange
import io.screenstream.capture.encoder.CaptureRevision
import io.screenstream.capture.encoder.EncoderInputFailure
import io.screenstream.capture.encoder.EncoderInputResult
import io.screenstream.capture.encoder.EncoderSession
import io.screenstream.capture.encoder.EncodingInputSettlement
import io.screenstream.capture.encoder.TransferredInputResult
import io.screenstream.capture.internal.capture.AndroidEglPlatform
import io.screenstream.capture.internal.capture.AndroidGlesPlatform
import io.screenstream.capture.internal.capture.AndroidProjectionPlatform
import io.screenstream.capture.internal.capture.AndroidTargetPlatform
import io.screenstream.capture.internal.capture.CaptureApplyResult
import io.screenstream.capture.internal.capture.CaptureFailureScope
import io.screenstream.capture.internal.capture.CaptureOpenResult
import io.screenstream.capture.internal.capture.CaptureProjectionIdentity
import io.screenstream.capture.internal.capture.CaptureReadResult
import io.screenstream.capture.internal.capture.CaptureSourceIdentity
import io.screenstream.capture.internal.capture.EglPlatform
import io.screenstream.capture.internal.capture.GlesPlatform
import io.screenstream.capture.internal.capture.ProjectionPlatform
import io.screenstream.capture.internal.capture.ProjectionStopCompletion
import io.screenstream.capture.internal.capture.TargetPlatform
import io.screenstream.capture.internal.encoding.EncoderSessionOwner
import io.screenstream.capture.internal.encoding.EncodingInput
import io.screenstream.capture.internal.encoding.EncodingReconcileSubmission
import io.screenstream.capture.internal.metrics.MetricsAttachmentLifecycle
import io.screenstream.capture.internal.metrics.MetricsSnapshot
import io.screenstream.capture.internal.metrics.SessionMetricsOwner
import io.screenstream.capture.internal.metrics.SessionMetricsSourceSelection
import io.screenstream.capture.internal.runtime.AndroidCaptureRuntime
import io.screenstream.capture.internal.runtime.AndroidCaptureRuntime.NANOS_PER_MILLISECOND
import io.screenstream.capture.internal.runtime.AndroidCaptureRuntime.NANOS_PER_SECOND
import io.screenstream.capture.internal.runtime.DelayedEntryScheduler
import io.screenstream.capture.internal.runtime.ElapsedRealtimeClock
import io.screenstream.capture.internal.runtime.HandlerTaskPoster
import io.screenstream.capture.internal.runtime.HandlerThreadPlatform
import io.screenstream.capture.internal.runtime.NonInlineDispatcher
import io.screenstream.capture.internal.session.lifecycle.SessionLifecycle
import io.screenstream.capture.internal.session.production.SessionProduction
import io.screenstream.capture.internal.session.production.SessionProductionRecord
import io.screenstream.capture.internal.session.production.SessionReadBridge
import io.screenstream.capture.internal.session.topology.SessionTopology
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.CancellationException
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicReference

/**
 * Coordinates semantic decisions and owner operations for one screen-capture session.
 *
 * Capture and Encoding links correlate exact operations and resources. Metrics are read as immutable snapshots.
 * Revision-scoped effects require currentness. Stale results can still supply eligible accounting or owner-health
 * evidence.
 *
 * When a decision needs both gates, acquire `publicationGate` before `sessionGate`. Platform, codec, callback, cleanup,
 * clock, dispatch, waiting, payload, and Flow-assignment work must run with both gates released. Methods suffixed
 * `Locked` require `sessionGate`; both Control turns and callbacks use them, and a callback may arrive before its
 * submit call returns.
 */
internal class SessionCoordinator(
    private val metricsSourceSelection: SessionMetricsSourceSelection,
    encoderSession: EncoderSession,
    private val workerDispatcher: NonInlineDispatcher = AndroidCaptureRuntime.workerDispatcher,
    private val handlerThreadPlatform: HandlerThreadPlatform = AndroidCaptureRuntime.handlerThreadPlatform,
    private val handlerTaskPoster: HandlerTaskPoster = AndroidCaptureRuntime.handlerTaskPoster,
    private val delayedEntryScheduler: DelayedEntryScheduler = AndroidCaptureRuntime.delayedEntryScheduler,
    private val elapsedRealtimeClock: ElapsedRealtimeClock = AndroidCaptureRuntime.elapsedRealtimeClock,
    currentEpochMillis: () -> Long = AndroidCaptureRuntime.currentEpochMillis,
    private val platformSdkInt: Int = Build.VERSION.SDK_INT,
    private val projectionPlatform: ProjectionPlatform = AndroidProjectionPlatform,
    private val eglPlatform: EglPlatform = AndroidEglPlatform,
    private val glesPlatform: GlesPlatform = AndroidGlesPlatform,
    private val targetPlatform: TargetPlatform = AndroidTargetPlatform,
    private val sessionGate: Any = Any(),
    private val lifecycle: SessionLifecycle = SessionLifecycle(),
) {
    private class ImmediateControlWake(coordinator: SessionCoordinator, val executor: SessionControlExecutor) {
        val task = Runnable { coordinator.enterImmediateWake(this) }
    }

    /**
     * Runs on the shared scheduler. While it holds its Coordinator reference, it only hands its check to a worker.
     * A rejected handoff or a handoff [Exception] is recorded only while this exact task is current. Startup checks at
     * first Control entry, during startup Control turns, and before first-Active reservation can offer that record as
     * [ScreenCaptureProblem.InternalFailure] before classifying a returned clock sample. Without another check or
     * terminal outcome, startup can stay pending. [detach] drops the Coordinator reference of an obsolete task that
     * stays queued.
     */
    private class StartupDeadlineTask(
        coordinator: SessionCoordinator,
        val deadline: SessionLifecycle.StartupDeadline,
    ) : Runnable {
        private val coordinator = AtomicReference<SessionCoordinator?>(coordinator)

        override fun run() {
            val owner = coordinator.get() ?: return
            // The FutureTask contains any throwable that escapes the check.
            val check = FutureTask(Runnable { coordinator.get()?.runStartupDeadlineCheck(this) }, Unit)
            val failure = try {
                if (owner.workerDispatcher.tryDispatch(check)) return
                IllegalStateException("Startup deadline worker dispatch was rejected")
            } catch (failure: Exception) {
                failure
            }
            owner.recordStartupDeadlineHandoffFailure(this, failure)
        }

        fun detach() {
            coordinator.set(null)
        }
    }

    private val pacingWakeTask = Runnable { enterPacingWake() }

    private class TerminalPublicationCandidate(
        val lifecycle: SessionLifecycle.TerminalPreparation,
        val topology: SessionTopology.TerminalEvidence,
        val production: SessionProduction.TerminalSnapshot,
        val state: ScreenCaptureState,
        val diagnostic: SessionObservationPublisher.DiagnosticRequest?,
    )

    private sealed interface OrdinaryPublication {
        class State(val value: ScreenCaptureState) : OrdinaryPublication

        class Active(
            val value: ScreenCaptureState.Active,
            val reservation: SessionLifecycle.ActiveReservation.Reserved,
            val commit: SessionTopology.ActivePublicationCommit,
        ) : OrdinaryPublication

        class Stats(val value: ScreenCaptureStats) : OrdinaryPublication
    }

    private class OrdinaryPublicationSettlement(
        val canContinueOrdinaryWork: Boolean,
        val startSettlement: SessionLifecycle.StartSettlement?,
    )

    private class TerminalProgress(val wake: ImmediateControlWake?, val tryPublishBeforeControlTransfer: Boolean)

    private val publicationGate = Any()
    private val observations = SessionObservationPublisher(currentEpochMillis)
    private val topology = SessionTopology()
    private val production = SessionProduction(elapsedRealtimeClock.nowNanos())
    private val bootstrapOwnership = BootstrapOwnership()
    private val terminalPublicationCompletion = CompletableDeferred<Unit>()
    private val projectionStopCompletion = ProjectionStopCompletion()

    private val encoderSessionOwner = EncoderSessionOwner(
        encoderSession = encoderSession,
        closeDispatcher = workerDispatcher,
        requestControl = ::signalControl,
        onInputFailure = ::offerEncoderInputFailure,
    )

    private val bootstrap = SessionBootstrap(
        coordinator = this,
        ownership = bootstrapOwnership,
        workerDispatcher = workerDispatcher,
        handlerThreadPlatform = handlerThreadPlatform,
        handlerTaskPoster = handlerTaskPoster,
        metricsSourceSelection = metricsSourceSelection,
        readbackClock = elapsedRealtimeClock,
        platformSdkInt = platformSdkInt,
        projectionPlatform = projectionPlatform,
        eglPlatform = eglPlatform,
        glesPlatform = glesPlatform,
        targetPlatform = targetPlatform,
        encoderSessionOwner = encoderSessionOwner,
        projectionStopCompletion = projectionStopCompletion,
    )

    private var encoderRevision: CaptureRevision? = null
    private var controlExecutor: SessionControlExecutor? = null
    private var controlWorkPending = false
    private var pendingControlWake: ImmediateControlWake? = null
    private var controlTurnInProgress = false
    private var terminalPublicationClaimed = false
    private var terminalControlWakeFailure: ScreenCaptureException? = null
    private var ordinaryPublicationReservation: OrdinaryPublication? = null
    private var pacingWakePostReservation: SessionProduction.PacingWake? = null
    private var startupDeadlineTask: StartupDeadlineTask? = null
    private var startupDeadlineHandoffFailure: Exception? = null
    private lateinit var captureLink: SessionCaptureLink
    private lateinit var metricsOwner: SessionMetricsOwner
    private lateinit var encodingLink: SessionEncodingLink

    internal val state: StateFlow<ScreenCaptureState> = observations.state
    internal val stats: StateFlow<ScreenCaptureStats> = observations.stats
    internal val diagnosticEvents: SharedFlow<ScreenCaptureDiagnosticEvent> = observations.diagnosticEvents

    internal suspend fun stop() {
        requestStop()
        currentCoroutineContext().ensureActive()
        terminalPublicationCompletion.await()
        // Active settlement may have issued startup success while Control still owes its notification.
        lifecycle.startWaiter.awaitCompletion()
        projectionStopCompletion.await()
    }

    internal fun adoptProjection(mediaProjection: MediaProjection) {
        synchronized(sessionGate) {
            check(!lifecycle.isTerminal) { "A terminal Session cannot adopt a projection" }
            bootstrapOwnership.adoptAcceptedProjection(mediaProjection)
        }
    }

    internal suspend fun start(initialParameters: ScreenCaptureParameters) {
        val callerContext = currentCoroutineContext()
        var cancellationBeforeAdmission: CancellationException? = null
        var cancellationProgress: TerminalProgress? = null
        serializePublication {
            synchronized(sessionGate) {
                try {
                    callerContext.ensureActive()
                } catch (cancellation: CancellationException) {
                    if (lifecycle.isFreshStartEligible) {
                        cancellationProgress = offerTerminalAndPlanProgressLocked(SessionLifecycle.TerminalDecision.Requested)
                    }
                    cancellationBeforeAdmission = cancellation
                }
            }
        }
        if (cancellationBeforeAdmission != null) {
            continueTerminalProgress(cancellationProgress)
            throw cancellationBeforeAdmission
        }
        val preAdmissionSampleNanos = checkedNowNanos()
        val deadlineNanos = try {
            Math.addExact(preAdmissionSampleNanos, STARTUP_WINDOW_NANOS)
        } catch (failure: ArithmeticException) {
            throw ScreenCaptureException.create(ScreenCaptureProblem.InternalFailure, failure)
        }
        var startingPublication: OrdinaryPublication.State? = null
        val deadline = serializePublication {
            val acceptedDeadline = synchronized(sessionGate) {
                try {
                    callerContext.ensureActive()
                } catch (cancellation: CancellationException) {
                    if (lifecycle.isFreshStartEligible) {
                        cancellationProgress = offerTerminalAndPlanProgressLocked(SessionLifecycle.TerminalDecision.Requested)
                    }
                    cancellationBeforeAdmission = cancellation
                    return@synchronized null
                }
                val candidate = lifecycle.acceptStart(preAdmissionSampleNanos, deadlineNanos)
                topology.initialize(initialParameters)
                startingPublication = reserveStateLocked(ScreenCaptureState.Starting)
                candidate
            }
            acceptedDeadline
        }
        if (cancellationBeforeAdmission != null) {
            continueTerminalProgress(cancellationProgress)
            throw cancellationBeforeAdmission
        }
        try {
            if (publishOrdinary(checkNotNull(startingPublication)).canContinueOrdinaryWork) {
                scheduleStartupDeadlineCheck(checkNotNull(deadline))
                try {
                    bootstrap.dispatch()
                } catch (failure: Exception) {
                    onBootstrapFailure(bootstrapOwnership, failure)
                }
            }
            awaitStart(lifecycle.startWaiter)
        } catch (cancellation: CancellationException) {
            try {
                callerContext.ensureActive()
            } catch (_: CancellationException) {
                requestStop()
            }
            throw cancellation
        }
    }

    internal fun updateParameters(parameters: ScreenCaptureParameters) {
        var wake: ImmediateControlWake? = null
        var progress: TerminalProgress? = null
        var selectedFailure: ScreenCaptureException? = null
        serializePublication {
            synchronized(sessionGate) {
                check((controlExecutor != null) && (lifecycle.canUpdateParameters)) {
                    "Parameters can be updated only while the Session is running"
                }
                val candidate = topology.prepareParameterUpdate(parameters) ?: return@synchronized
                try {
                    topology.commitParameterUpdate(candidate)
                    lifecycle.pauseProduction()
                } catch (failure: ArithmeticException) {
                    val cause = IllegalStateException("Session revision exhausted", failure)
                    progress = offerTerminalAndPlanProgressLocked(SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.InternalFailure, cause))
                    selectedFailure = ScreenCaptureException.create(ScreenCaptureProblem.InternalFailure, cause)
                }
                if (progress == null) {
                    controlWorkPending = true
                    wake = reserveImmediateControlWakeLocked()
                }
            }
        }
        postControlWake(wake)
        continueTerminalProgress(progress)
        selectedFailure?.let { throw it }
    }

    internal fun requestStop() = offerTerminal(SessionLifecycle.TerminalDecision.Requested)

    internal fun fenceBootstrapIfAdmissionClosed(ownership: BootstrapOwnership): Boolean = synchronized(sessionGate) {
        check(ownership === bootstrapOwnership)
        if (lifecycle.isOrdinaryAdmissionOpen) return@synchronized false
        ownership.fenceFirstControlTransfer()
        true
    }

    internal fun claimControlThreadStart(ownership: BootstrapOwnership, thread: HandlerThread): BootstrapOwnership.LaneStartDecision =
        synchronized(sessionGate) {
            check(ownership === bootstrapOwnership)
            if (!lifecycle.isOrdinaryAdmissionOpen) ownership.fenceFirstControlTransfer()
            ownership.claimControlThreadStart(thread)
        }

    internal fun claimCaptureThreadStart(ownership: BootstrapOwnership, thread: HandlerThread): BootstrapOwnership.LaneStartDecision =
        synchronized(sessionGate) {
            check(ownership === bootstrapOwnership)
            if (!lifecycle.isOrdinaryAdmissionOpen) ownership.fenceFirstControlTransfer()
            ownership.claimCaptureThreadStart(thread)
        }

    /** Transfers the prepared graph from Bootstrap to the runtime owners on admitted first Control entry. */
    internal fun enterFirstControlTask(
        ownership: BootstrapOwnership,
        executor: SessionControlExecutor,
        task: Runnable,
        prepared: SessionBootstrap.PreparedGraph,
    ): BootstrapOwnership.FirstControlEntry {
        val entryNanos = try {
            elapsedRealtimeClock.nowNanos()
        } catch (failure: Exception) {
            offerFailure(ScreenCaptureProblem.InternalFailure, failure)
            Long.MAX_VALUE
        }
        val entry = synchronized(sessionGate) {
            check((ownership === bootstrapOwnership) && (prepared.executor === executor))
            lifecycle.startupDeadlineCandidate?.let { deadline ->
                checkStartupDeadlineOnControlLocked(deadline, entryNanos, "Elapsed realtime regressed before Control entry")
                    ?.let(::offerTerminalLocked)
            }
            if (!lifecycle.isOrdinaryAdmissionOpen) ownership.fenceFirstControlTransfer()
            when (val entry = ownership.enterFirstControlTask(executor, task)) {
                is BootstrapOwnership.FirstControlEntry.TransferAllowed -> {
                    check(controlExecutor == null)
                    captureLink = prepared.captureLink
                    captureLink.bindOwnerLocked(prepared.captureOwner, entry.acceptedProjection)
                    metricsOwner = prepared.metricsOwner
                    encodingLink = prepared.encodingLink
                    controlExecutor = executor
                    controlWorkPending = true
                    ownership.commitFirstControlTransfer()
                    controlTurnInProgress = true
                    entry
                }

                BootstrapOwnership.FirstControlEntry.CutoffInert -> entry
            }
        }
        if (entry === BootstrapOwnership.FirstControlEntry.CutoffInert) tryClaimAndPublishTerminal()
        return entry
    }

    internal fun onBootstrapFailure(ownership: BootstrapOwnership, cause: Exception) {
        if (ownership !== bootstrapOwnership) return
        offerFailure(ScreenCaptureProblem.InternalFailure, cause)
    }

    internal fun onBootstrapDispatchAccepted(ownership: BootstrapOwnership) = recordBootstrapAcceptance(ownership, fromBootstrapDispatch = true)

    internal fun onFirstControlPostAccepted(ownership: BootstrapOwnership) = recordBootstrapAcceptance(ownership, fromBootstrapDispatch = false)

    private fun recordBootstrapAcceptance(ownership: BootstrapOwnership, fromBootstrapDispatch: Boolean) {
        if (ownership !== bootstrapOwnership) return
        var wake: ImmediateControlWake? = null
        synchronized(sessionGate) {
            val result = if (fromBootstrapDispatch) lifecycle.recordBootstrapDispatchAccepted() else lifecycle.recordFirstControlPostAccepted()
            if (result == SessionLifecycle.BootstrapAcceptanceResult.BothAccepted) {
                controlWorkPending = true
                wake = reserveImmediateControlWakeLocked()
            }
        }
        postControlWake(wake)
    }

    internal fun signalControl() {
        val wake = synchronized(sessionGate) {
            if (lifecycle.isTerminal) return
            controlWorkPending = true
            reserveImmediateControlWakeLocked()
        }
        postControlWake(wake)
    }

    internal fun enterControlTurn(candidate: SessionControlExecutor) {
        synchronized(sessionGate) {
            check(controlExecutor === candidate && controlTurnInProgress)
            controlWorkPending = false
        }
        runControlTurn()
    }

    internal fun onControlTurnFailure(candidate: SessionControlExecutor, failure: Exception): Boolean =
        serializePublication {
            synchronized(sessionGate) {
                if (controlExecutor !== candidate || terminalPublicationClaimed) return@synchronized false
                offerTerminalLocked(SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.InternalFailure, failure))
                controlWorkPending = true
                true
            }
        }

    internal fun finishControlTurn(candidate: SessionControlExecutor, allowSuccessorWake: Boolean) {
        val wake = synchronized(sessionGate) {
            check(controlExecutor === candidate && controlTurnInProgress)
            controlTurnInProgress = false
            if (allowSuccessorWake && controlWorkPending) reserveImmediateControlWakeLocked() else null
        }
        postControlWake(wake)
    }

    private fun runControlTurn() {
        checkStartupDeadlineOnControl()
        if (synchronized(sessionGate) { lifecycle.isTerminalPending }) {
            tryClaimAndPublishTerminal()
            return
        }
        ensureMetricsAttachment()
        if (handlePendingTerminal()) return
        adoptPendingParameters()
        if (handlePendingTerminal()) return
        consumeMetrics()
        if (handlePendingTerminal()) return
        updateEncoderCaptureInput()
        consumeLinkFacts()
        if (handlePendingTerminal()) return
        if (handlePendingTerminal()) return
        consumeCaptureResizeAndVisibility()
        if (handlePendingTerminal()) return
        adoptPendingResizeRevision()
        if (handlePendingTerminal()) return
        resolvePlanAndConverge()
        if (handlePendingTerminal()) return
        publishActiveIfReady()
        publishActiveVisibilityIfNeeded()
        publishPausedVisibilityIfNeeded()
        updateEncoderCaptureInput()
        startFreshProduction()
        publishStatsIfDue()
        handlePendingTerminal()
        syncPacingWakeTask()
    }

    private fun ensureMetricsAttachment() {
        val attach = synchronized(sessionGate) {
            lifecycle.isOrdinaryAdmissionOpen && ::metricsOwner.isInitialized && topology.claimMetricsAttachment()
        }
        if (!attach) return
        try {
            metricsOwner.requestAttachment()
        } catch (failure: Exception) {
            offerFailure(ScreenCaptureProblem.InternalFailure, failure)
        }
    }

    private fun adoptPendingParameters() {
        var inputPause: CaptureInputChange.Paused? = null
        var paused: SessionTopology.PausedPublication?
        var publication: OrdinaryPublication.State? = null
        serializePublication {
            synchronized(sessionGate) {
                if (!lifecycle.isOrdinaryAdmissionOpen) return@synchronized
                val candidate = topology.prepareDesiredTransition() ?: return@synchronized
                val previous = candidate.previousParameters
                val next = candidate.parameters
                val frameRateChanged = previous.frameRate != next.frameRate
                val imageContinuityLost = previous.sourceRegion != next.sourceRegion || previous.crop != next.crop ||
                        previous.outputSize != next.outputSize || previous.rotation != next.rotation ||
                        previous.mirror != next.mirror || previous.colorMode != next.colorMode
                paused = topology.commitDesiredTransition(candidate)
                inputPause = CaptureInputChange.Paused(
                    imageContinuityLost = imageContinuityLost,
                    frameRateChanged = frameRateChanged,
                )
                encoderRevision = null
                lifecycle.pauseProduction()
                if (frameRateChanged) production.resetForFrameRateChange() else production.suppressPacingWake()
                paused?.let { pausedCandidate ->
                    val state = pausedCandidate.problem?.let { problem ->
                        ScreenCaptureState.Suspended.create(
                            requestedParameters = pausedCandidate.requestedParameters,
                            problem = problem,
                            lastOutputInfo = pausedCandidate.historicalOutputInfo,
                            isCapturedContentVisible = pausedCandidate.isCapturedContentVisible,
                        )
                    } ?: ScreenCaptureState.Reconfiguring.create(
                        requestedParameters = pausedCandidate.requestedParameters,
                        lastOutputInfo = pausedCandidate.historicalOutputInfo,
                        isCapturedContentVisible = pausedCandidate.isCapturedContentVisible,
                    )
                    topology.commitPausedPublication(pausedCandidate)
                    publication = reserveStateLocked(state)
                }
            }
        }
        publication?.let {
            if (!publishOrdinary(it).canContinueOrdinaryWork) return
        }
        inputPause?.let(encoderSessionOwner::notifyCaptureInputChanged)
    }

    private fun consumeMetrics() {
        var consumedSnapshot: MetricsSnapshot? = null
        var paused: SessionTopology.PausedPublication? = null
        var publication: OrdinaryPublication.State? = null
        var shouldSuspend = false
        var committed = false
        var metricsFailure: Throwable? = null
        var revisionFailure: Exception? = null
        serializePublication {
            synchronized(sessionGate) {
                if (!lifecycle.isOrdinaryAdmissionOpen) return@synchronized
                val snapshot = metricsOwner.readSnapshot()
                consumedSnapshot = snapshot
                when (val decision = topology.prepareMetrics(snapshot, platformSdkInt)) {
                    SessionTopology.MetricsDecision.Duplicate -> return@synchronized
                    SessionTopology.MetricsDecision.BlockedByPendingParameterUpdate -> {
                        controlWorkPending = true
                        return@synchronized
                    }

                    is SessionTopology.MetricsDecision.Failed -> {
                        metricsFailure = decision.cause
                        return@synchronized
                    }

                    is SessionTopology.MetricsDecision.Update -> {
                        val revision = try {
                            topology.commitMetrics(decision)
                        } catch (failure: ArithmeticException) {
                            revisionFailure = failure
                            return@synchronized
                        }
                        committed = true
                        if (revision != null || decision.closesActiveAdmission) {
                            lifecycle.pauseProduction()
                            production.suppressPacingWake()
                            paused = if (decision.hasPublicEffectivePlan && decision.historicalOutputInfo != null) {
                                topology.prepareReconfiguration()
                            } else {
                                null
                            }
                            paused?.let { pausedCandidate ->
                                val state = ScreenCaptureState.Reconfiguring.create(
                                    requestedParameters = pausedCandidate.requestedParameters,
                                    lastOutputInfo = pausedCandidate.historicalOutputInfo,
                                    isCapturedContentVisible = pausedCandidate.isCapturedContentVisible,
                                )
                                topology.commitPausedPublication(pausedCandidate)
                                publication = reserveStateLocked(state)
                            }
                        }
                        shouldSuspend = snapshot.metrics == null && decision.historicalOutputInfo != null
                    }
                }
            }
        }
        metricsFailure?.let {
            offerFailure(ScreenCaptureProblem.InternalFailure, it)
            return
        }
        revisionFailure?.let {
            offerFailure(ScreenCaptureProblem.InternalFailure, it)
            return
        }
        if (!committed) return
        publication?.let {
            if (!publishOrdinary(it).canContinueOrdinaryWork) return
        }
        val snapshot = checkNotNull(consumedSnapshot)
        if (paused != null) invalidateEncoderInputContinuity()
        if (shouldSuspend) suspendForUnavailableMetrics()
        if (snapshot.lifecycle == MetricsAttachmentLifecycle.Completed && snapshot.hasAdoptedHandle) {
            if (snapshot.metrics == null && synchronized(sessionGate) { lifecycle.awaitingFirstActiveReservation }) {
                offerFailure(ScreenCaptureProblem.CaptureUnavailable, null)
            } else if (snapshot.isReady() && synchronized(sessionGate) { topology.claimMetricsCompletionDiagnostic() }
            ) {
                emitDiagnostic("MetricsSource", "CapabilityCheck", null) { "Metrics source completed after readiness" }
            }
        }
    }

    private fun consumeLinkFacts() {
        while (true) {
            if (synchronized(sessionGate) { lifecycle.isTerminalPending }) return
            val read = synchronized(sessionGate) { captureLink.takeReturnedReadLocked() }
            if (read != null) {
                consumeRead(read)
                continue
            }
            val open = synchronized(sessionGate) { captureLink.takeOpenFactLocked() }
            if (open != null) {
                consumeOpen(open)
                continue
            }
            val apply = synchronized(sessionGate) { captureLink.takeApplyFactLocked() }
            if (apply != null) {
                consumeApply(apply)
                continue
            }
            val reconcile = synchronized(sessionGate) { encodingLink.takeReconcileFactLocked() }
            if (reconcile != null) {
                consumeReconcile(reconcile)
                continue
            }
            val encodingFact = synchronized(sessionGate) { encodingLink.takeProductionFactLocked() }
            if (encodingFact != null) {
                consumeTransferredInputResult(encodingFact)
                continue
            }
            return
        }
    }

    private fun consumeCaptureResizeAndVisibility() {
        val resize = synchronized(sessionGate) { captureLink.takeResizeFactLocked() }
        if (resize != null) {
            synchronized(sessionGate) {
                if (lifecycle.isOrdinaryAdmissionOpen) {
                    topology.recordCapturedResize(resize.projectionIdentity, resize.widthPx, resize.heightPx)
                }
            }
        }
        val visibility = synchronized(sessionGate) { captureLink.takeVisibilityLocked() }
        if (visibility != null) {
            synchronized(sessionGate) {
                if (lifecycle.isOrdinaryAdmissionOpen) {
                    topology.recordCapturedContentVisibility(visibility)
                }
            }
        }
    }

    private fun adoptPendingResizeRevision() {
        var paused: SessionTopology.PausedPublication? = null
        var publication: OrdinaryPublication.State? = null
        var failure: Exception? = null
        serializePublication {
            synchronized(sessionGate) {
                if (!lifecycle.isOrdinaryAdmissionOpen) return@synchronized
                when (topology.preparePendingResizeRevision()) {
                    SessionTopology.PendingResizeDecision.None -> return@synchronized
                    SessionTopology.PendingResizeDecision.BlockedByPendingParameterUpdate -> {
                        controlWorkPending = true
                        return@synchronized
                    }

                    SessionTopology.PendingResizeDecision.ReadyToCommit -> Unit
                }
                try {
                    topology.commitPendingResizeRevision()
                } catch (cause: ArithmeticException) {
                    failure = cause
                    return@synchronized
                }
                lifecycle.pauseProduction()
                production.suppressPacingWake()
                paused = topology.prepareReconfiguration()
                paused?.let { pausedCandidate ->
                    val state = ScreenCaptureState.Reconfiguring.create(
                        requestedParameters = pausedCandidate.requestedParameters,
                        lastOutputInfo = pausedCandidate.historicalOutputInfo,
                        isCapturedContentVisible = pausedCandidate.isCapturedContentVisible,
                    )
                    topology.commitPausedPublication(pausedCandidate)
                    publication = reserveStateLocked(state)
                }
            }
        }
        failure?.let { offerFailure(ScreenCaptureProblem.InternalFailure, it) }
        publication?.let {
            if (!publishOrdinary(it).canContinueOrdinaryWork) return
        }
        if (paused != null) invalidateEncoderInputContinuity()
    }

    private fun resolvePlanAndConverge() {
        when (val decision = synchronized(sessionGate) { topology.preparePlanResolution(platformSdkInt) }) {
            SessionTopology.PlanDecision.Suspended,
            SessionTopology.PlanDecision.WaitingForParameterUpdate,
            SessionTopology.PlanDecision.WaitingForMetrics,
            SessionTopology.PlanDecision.Current,
                -> Unit

            is SessionTopology.PlanDecision.Install -> synchronized(sessionGate) {
                if (lifecycle.isOrdinaryAdmissionOpen && decision.isCurrent(topology)) topology.commitResolvedPlan(decision)
            }

            is SessionTopology.PlanDecision.Rejected -> {
                var imageContinuityLost = false
                var progress: TerminalProgress? = null
                var publication: OrdinaryPublication.State? = null
                serializePublication {
                    synchronized(sessionGate) {
                        if (!lifecycle.isOrdinaryAdmissionOpen || !decision.isCurrent(topology)) return@synchronized
                        topology.commitRejectedPlan(decision)
                        if (lifecycle.awaitingFirstActiveReservation || (decision.problem == ScreenCaptureProblem.InternalFailure)) {
                            progress = offerTerminalAndPlanProgressLocked(
                                SessionLifecycle.TerminalDecision.Failed(decision.problem, decision.cause),
                            )
                        } else {
                            lifecycle.pauseProduction()
                            val suspension = topology.prepareSuspension(decision.problem)
                            if (suspension != null && suspension.isCurrent(topology)) {
                                val state = ScreenCaptureState.Suspended.create(
                                    requestedParameters = suspension.requestedParameters,
                                    problem = checkNotNull(suspension.problem),
                                    lastOutputInfo = suspension.historicalOutputInfo,
                                    isCapturedContentVisible = suspension.isCapturedContentVisible,
                                )
                                topology.commitPausedPublication(suspension)
                                publication = reserveStateLocked(state)
                                production.suppressPacingWake()
                                imageContinuityLost = true
                            }
                        }
                    }
                }
                continueTerminalProgress(progress)
                publication?.let {
                    if (!publishOrdinary(it).canContinueOrdinaryWork) return
                }
                if (imageContinuityLost) invalidateEncoderInputContinuity()
                return
            }
        }
        when (val step = synchronized(sessionGate) { topology.nextConvergence(production.hasMaterializedProduction) }) {
            SessionTopology.ConvergenceStep.Waiting, SessionTopology.ConvergenceStep.Ready -> Unit
            is SessionTopology.ConvergenceStep.Open -> dispatchOpen(step)
            is SessionTopology.ConvergenceStep.Apply -> dispatchApply(step)
            is SessionTopology.ConvergenceStep.ReconcileEncoding -> dispatchReconcile(step)
        }
    }

    private fun dispatchOpen(step: SessionTopology.ConvergenceStep.Open) {
        val request = synchronized(sessionGate) {
            if (!lifecycle.isOrdinaryAdmissionOpen || !step.isCurrent(topology)) return
            val prepared = captureLink.prepareOpenLocked(step.plan)
            topology.commitCaptureOpenDispatch(step)
            prepared
        }
        val failure = try {
            if (captureLink.submitOpen(request)) return
            IllegalStateException("Capture Open dispatch was rejected")
        } catch (failure: Exception) {
            failure
        }
        val progress = serializePublication {
            synchronized(sessionGate) {
                val settled = captureLink.settleOpenRejectedLocked(request)
                if (settled) topology.settleCaptureOpenDispatchFailure(step)
                if (settled && lifecycle.isOrdinaryAdmissionOpen) {
                    offerTerminalAndPlanProgressLocked(SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.InternalFailure, failure))
                } else {
                    null
                }
            }
        }
        continueTerminalProgress(progress)
    }

    private fun dispatchApply(step: SessionTopology.ConvergenceStep.Apply) {
        val request = synchronized(sessionGate) {
            if (!lifecycle.isOrdinaryAdmissionOpen || !step.isCurrent(topology)) return
            captureLink.prepareApplyLocked(step.revision, step.plan).also {
                topology.commitCaptureApplyDispatch(step)
            }
        }
        val failure = try {
            if (captureLink.submitApply(request)) return
            IllegalStateException("Capture Apply dispatch was rejected")
        } catch (failure: Exception) {
            failure
        }
        val progress = serializePublication {
            synchronized(sessionGate) {
                val settled = captureLink.settleApplyRejectedLocked(request)
                val isCurrent = settled && lifecycle.isOrdinaryAdmissionOpen && topology.isCurrentCaptureApplyDispatch(step)
                if (settled) topology.rollbackCaptureApplyDispatch(step)
                if (isCurrent) {
                    offerTerminalAndPlanProgressLocked(SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.InternalFailure, failure))
                } else {
                    null
                }
            }
        }
        continueTerminalProgress(progress)
    }

    private fun dispatchReconcile(step: SessionTopology.ConvergenceStep.ReconcileEncoding) {
        val request = synchronized(sessionGate) {
            if (!lifecycle.isOrdinaryAdmissionOpen || !step.isCurrent(topology)) return
            encodingLink.prepareReconcileLocked(step.revision, step.rgbaLayout).also {
                topology.commitEncodingDispatch(step)
            }
        }
        val submission = try {
            encodingLink.executeReconcile(request)
        } catch (failure: Exception) {
            EncodingReconcileSubmission.Rejected(failure)
        }
        var progress: TerminalProgress? = null
        serializePublication {
            synchronized(sessionGate) {
                val recorded = encodingLink.recordReconcileSubmissionLocked(request, submission)
                if (!recorded) {
                    progress = offerTerminalAndPlanProgressLocked(
                        SessionLifecycle.TerminalDecision.Failed(
                            problem = ScreenCaptureProblem.InternalFailure,
                            cause = IllegalStateException("Encoding reconcile identity mismatch"),
                        ),
                    )
                    return@synchronized
                }
                if (submission is EncodingReconcileSubmission.Rejected) {
                    val isCurrent = lifecycle.isOrdinaryAdmissionOpen && topology.isCurrentEncodingDispatch(step)
                    topology.rollbackEncodingDispatch(step)
                    if (isCurrent) {
                        progress =
                            offerTerminalAndPlanProgressLocked(SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.InternalFailure, submission.cause))
                    }
                }
            }
        }
        continueTerminalProgress(progress)
    }

    private fun consumeOpen(fact: SessionCaptureLink.OpenFact) {
        var resizeRevisionPending = false
        var progress: TerminalProgress? = null
        serializePublication {
            synchronized(sessionGate) {
                val candidate = topology.prepareCaptureOpenResultCandidate(fact.request.plan) ?: return@synchronized
                when (val result = fact.result) {
                    is CaptureOpenResult.Opened -> {
                        resizeRevisionPending = topology.commitCaptureOpenResult(
                            candidate = candidate,
                            appliedPlan = fact.request.plan,
                            projectionIdentity = result.projectionIdentity,
                        )
                    }

                    is CaptureOpenResult.Failed -> {
                        topology.commitCaptureOpenFailure(candidate)
                        if (lifecycle.isOrdinaryAdmissionOpen) {
                            progress = offerTerminalAndPlanProgressLocked(SessionLifecycle.TerminalDecision.Failed(result.problem, result.cause))
                        }
                    }

                    CaptureOpenResult.CutoffInert -> {
                        topology.commitCaptureOpenFailure(candidate)
                    }
                }
            }
        }
        continueTerminalProgress(progress)
        if (resizeRevisionPending) signalControl()
    }

    private fun consumeApply(fact: SessionCaptureLink.ApplyFact) {
        var imageContinuityLost = false
        var progress: TerminalProgress? = null
        var publication: OrdinaryPublication.State? = null
        serializePublication {
            synchronized(sessionGate) {
                val candidate = topology.prepareCaptureApplyResultCandidate(fact.request.configRevision, fact.request.plan)
                    ?: return@synchronized
                when (val result = fact.result) {
                    is CaptureApplyResult.Applied -> topology.commitCaptureApplyResult(candidate, fact.request.plan)

                    is CaptureApplyResult.ResourceDenied -> {
                        val isCurrent = lifecycle.isOrdinaryAdmissionOpen && candidate.isCurrent(topology)
                        val firstActive = lifecycle.awaitingFirstActiveReservation
                        topology.commitCaptureApplyResult(candidate, null)
                        if (isCurrent) {
                            if (firstActive) {
                                progress = offerTerminalAndPlanProgressLocked(
                                    SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.ResourceExhausted, result.cause),
                                )
                            } else {
                                lifecycle.pauseProduction()
                                val suspension = topology.prepareSuspension(ScreenCaptureProblem.ResourceExhausted)
                                if (suspension != null && suspension.isCurrent(topology)) {
                                    val state = ScreenCaptureState.Suspended.create(
                                        requestedParameters = suspension.requestedParameters,
                                        problem = checkNotNull(suspension.problem),
                                        lastOutputInfo = suspension.historicalOutputInfo,
                                        isCapturedContentVisible = suspension.isCapturedContentVisible,
                                    )
                                    topology.commitPausedPublication(suspension)
                                    publication = reserveStateLocked(state)
                                    production.suppressPacingWake()
                                    imageContinuityLost = true
                                }
                            }
                        }
                    }

                    is CaptureApplyResult.Failed -> {
                        val isCurrent = lifecycle.isOrdinaryAdmissionOpen && candidate.isCurrent(topology)
                        topology.commitCaptureApplyResult(candidate, null)
                        if (isCurrent || (result.scope == CaptureFailureScope.OwnerInvalidated)) {
                            progress = offerTerminalAndPlanProgressLocked(
                                SessionLifecycle.TerminalDecision.Failed(result.problem, result.cause),
                            )
                        }
                    }

                    CaptureApplyResult.CutoffInert -> topology.commitCaptureApplyResult(candidate, null)
                }
            }
        }
        continueTerminalProgress(progress)
        publication?.let {
            if (!publishOrdinary(it).canContinueOrdinaryWork) return
        }
        if (imageContinuityLost) invalidateEncoderInputContinuity()
    }

    private fun consumeReconcile(fact: SessionEncodingLink.ReconcileFact) {
        var progress: TerminalProgress? = null
        serializePublication {
            synchronized(sessionGate) {
                val candidate = topology.prepareEncodingReconcileResultCandidate(fact.request.configRevision, fact.request.layout)
                    ?: return@synchronized
                when (val failure = fact.failure) {
                    null -> topology.commitEncodingReconcileResult(candidate, ready = true)

                    else -> {
                        val isCurrent = lifecycle.isOrdinaryAdmissionOpen && candidate.isCurrent(topology)
                        topology.commitEncodingReconcileResult(candidate, ready = false)
                        if (isCurrent) {
                            progress = offerTerminalAndPlanProgressLocked(
                                SessionLifecycle.TerminalDecision.Failed(failure.problem, failure.cause),
                            )
                        }
                    }
                }
            }
        }
        continueTerminalProgress(progress)
    }

    private fun publishActiveIfReady() {
        var isFirstActive = false
        var deadline: SessionLifecycle.StartupDeadline? = null
        val candidate = synchronized(sessionGate) {
            val snapshot = metricsOwner.readSnapshot()
            isFirstActive = lifecycle.awaitingFirstActiveReservation
            val assessment = topology.assessActivePublication(platformSdkInt, snapshot) as?
                    SessionTopology.ActiveAssessment.Candidate ?: return@synchronized null
            if (!lifecycle.activePublicationMayProceed(isFirstActive)) return@synchronized null
            if (isFirstActive) {
                deadline = lifecycle.startupDeadlineCandidate ?: return@synchronized null
            }
            assessment
        } ?: return
        val activeState = ScreenCaptureState.Active.create(
            candidate.plan.outputInfo,
            candidate.isCapturedContentVisible,
        )
        var deadlineFailure: SessionLifecycle.ActiveReservation? = null
        val sampledNanos = if (isFirstActive) {
            try {
                elapsedRealtimeClock.nowNanos()
            } catch (failure: Exception) {
                offerFailure(ScreenCaptureProblem.InternalFailure, failure)
                return
            }
        } else {
            null
        }
        var publication: OrdinaryPublication.Active? = null
        var handoffFailure: SessionLifecycle.TerminalDecision.Failed? = null
        serializePublication {
            synchronized(sessionGate) {
                val snapshot = metricsOwner.readSnapshot()
                if (!candidate.acceptsSnapshot(topology, snapshot) ||
                    !lifecycle.activePublicationMayProceed(isFirstActive)
                ) return@synchronized
                handoffFailure = deadline?.let(::startupDeadlineHandoffFailureLocked)
                if (handoffFailure != null) return@synchronized
                when (val reservation = lifecycle.reserveActive(isFirstActive, deadline, sampledNanos)) {
                    is SessionLifecycle.ActiveReservation.Reserved -> {
                        if (reservation.token.isFirstActive) detachStartupDeadlineTaskLocked()
                        val commit = topology.commitActivePublication(candidate, reservation.token.isFirstActive)
                        publication = reserveActiveLocked(activeState, reservation, commit)
                    }

                    SessionLifecycle.ActiveReservation.ClockRegressed, SessionLifecycle.ActiveReservation.DeadlineExpired -> deadlineFailure = reservation
                    SessionLifecycle.ActiveReservation.Stale -> Unit
                }
            }
        }
        handoffFailure?.let {
            offerTerminal(it)
            return
        }
        if (deadlineFailure === SessionLifecycle.ActiveReservation.ClockRegressed) {
            offerFailure(
                problem = ScreenCaptureProblem.InternalFailure,
                cause = IllegalStateException("Elapsed realtime regressed before Active publication"),
            )
            return
        }
        if (deadlineFailure === SessionLifecycle.ActiveReservation.DeadlineExpired) {
            offerFailure(ScreenCaptureProblem.CaptureUnavailable, null)
            return
        }
        val exactPublication = publication ?: return
        val publicationSettlement = publishOrdinary(exactPublication)
        if (!publicationSettlement.canContinueOrdinaryWork) return
        when (val exact = exactPublication.commit.diagnostic) {
            SessionTopology.ActiveTargetDiagnostic.None -> Unit
            is SessionTopology.ActiveTargetDiagnostic.Selected -> emitDiagnostic("SurfaceTarget", "CapabilityCheck", null) {
                "Selected ${exact.targetMode.name} target"
            }

            is SessionTopology.ActiveTargetDiagnostic.Changed -> emitDiagnostic("SurfaceTarget", "RuntimeModeChanged", null) {
                "Surface target changed from ${exact.previous.name} to ${exact.current.name}"
            }
        }
        publicationSettlement.startSettlement?.complete()
    }

    private fun publishActiveVisibilityIfNeeded() {
        val candidate = synchronized(sessionGate) { topology.prepareActiveVisibility() } ?: return
        val state = ScreenCaptureState.Active.create(
            outputInfo = candidate.outputInfo,
            isCapturedContentVisible = candidate.isCapturedContentVisible,
        )
        var publication: OrdinaryPublication.State? = null
        serializePublication {
            synchronized(sessionGate) {
                if (!lifecycle.isOrdinaryAdmissionOpen || !candidate.isCurrent(topology)) return@synchronized
                topology.commitActiveVisibility(candidate)
                publication = reserveStateLocked(state)
            }
        }
        publication?.let(::publishOrdinary)
    }

    private fun suspendForUnavailableMetrics() {
        val candidate = synchronized(sessionGate) {
            lifecycle.pauseProduction()
            topology.prepareSuspension(ScreenCaptureProblem.CaptureUnavailable)
        } ?: run {
            if (synchronized(sessionGate) { lifecycle.awaitingFirstActiveReservation }) {
                offerFailure(ScreenCaptureProblem.CaptureUnavailable, null)
            }
            return
        }
        var publication: OrdinaryPublication.State? = null
        serializePublication {
            synchronized(sessionGate) {
                if (!lifecycle.isOrdinaryAdmissionOpen || !candidate.isCurrent(topology)) return@synchronized
                val state = ScreenCaptureState.Suspended.create(
                    requestedParameters = candidate.requestedParameters,
                    problem = checkNotNull(candidate.problem),
                    lastOutputInfo = candidate.historicalOutputInfo,
                    isCapturedContentVisible = candidate.isCapturedContentVisible,
                )
                topology.commitPausedPublication(candidate)
                production.suppressPacingWake()
                publication = reserveStateLocked(state)
            }
        }
        publication?.let {
            if (!publishOrdinary(it).canContinueOrdinaryWork) return
        }
        invalidateEncoderInputContinuity()
    }

    private fun publishPausedVisibilityIfNeeded() {
        val candidate = synchronized(sessionGate) { topology.preparePausedVisibility() } ?: return
        var publication: OrdinaryPublication.State? = null
        serializePublication {
            synchronized(sessionGate) {
                if (!lifecycle.isOrdinaryAdmissionOpen || !candidate.isCurrent(topology)) return@synchronized
                val state = candidate.problem?.let { problem ->
                    ScreenCaptureState.Suspended.create(
                        requestedParameters = candidate.requestedParameters,
                        problem = problem,
                        lastOutputInfo = candidate.historicalOutputInfo,
                        isCapturedContentVisible = candidate.isCapturedContentVisible,
                    )
                } ?: ScreenCaptureState.Reconfiguring.create(
                    requestedParameters = candidate.requestedParameters,
                    lastOutputInfo = candidate.historicalOutputInfo,
                    isCapturedContentVisible = candidate.isCapturedContentVisible,
                )
                topology.commitPausedPublication(candidate)
                publication = reserveStateLocked(state)
            }
        }
        publication?.let(::publishOrdinary)
    }

    private fun startFreshProduction() {
        val readiness = synchronized(sessionGate) { topology.prepareProductionReadiness() } ?: return
        val nowNanos = try {
            elapsedRealtimeClock.nowNanos()
        } catch (failure: Exception) {
            offerFailure(ScreenCaptureProblem.InternalFailure, failure)
            return
        }
        val pacing: SessionProduction.FreshGrantDecision
        val reservation = synchronized(sessionGate) {
            val mayRun = lifecycle.canRunProduction(
                sessionReady = topology.allowsProductionFor(readiness.revision),
                revisionCurrent = topology.isRevisionSettled(readiness.revision),
            ) && readiness.isCurrent(topology) && captureLink.sourceOpportunityAvailableLocked() &&
                    !production.hasMaterializedProduction && encodingLink.isProductionSlotFree
            if (!mayRun) return
            pacing = production.prepareFreshGrant(readiness.parameters.frameRate, nowNanos)
            if (pacing !is SessionProduction.FreshGrantDecision.Grant) return@synchronized null
            val record = production.allocateRecord(readiness.revision, checkNotNull(encoderRevision))
            encodingLink.prepareProductionLocked(record)
        }
        when (pacing) {
            SessionProduction.FreshGrantDecision.InvalidEvidence ->
                return offerFailure(ScreenCaptureProblem.InternalFailure, IllegalStateException("Invalid fresh cadence evidence"))

            is SessionProduction.FreshGrantDecision.Deferred -> return armPacingWake(pacing.targetNanos, readiness.revision)
            is SessionProduction.FreshGrantDecision.Grant -> Unit
        }
        val request = checkNotNull(reservation)
        val record = request.record
        val acquireResult = try {
            encodingLink.executeAcquire()
        } catch (failure: Exception) {
            EncoderInputFailure(ScreenCaptureProblem.InternalFailure, failure)
        }
        val acquireRecorded = synchronized(sessionGate) { encodingLink.recordAcquireReturnedLocked(request, acquireResult) }
        if (!acquireRecorded) {
            offerFailure(ScreenCaptureProblem.InternalFailure, IllegalStateException("Encoding input identity mismatch"))
            return
        }
        val input = when (acquireResult) {
            is EncodingInput -> acquireResult
            EncoderInputResult.Busy -> return
            is EncoderInputFailure -> {
                offerCurrentProductionFailure(readiness, acquireResult.problem, acquireResult.cause)
                return
            }
        }
        var constructionFailure: Exception? = null
        val read = synchronized(sessionGate) {
            val isCurrent = lifecycle.canRunProduction(
                sessionReady = topology.allowsProductionFor(readiness.revision),
                revisionCurrent = topology.isRevisionSettled(readiness.revision),
            ) && readiness.isCurrent(topology)
            if (!isCurrent) return@synchronized null
            try {
                production.createUninstalledRead(
                    record = record,
                    input = input,
                    expectedByteCount = readiness.plan.rgbaLayout.byteCount,
                ) { bridge, result -> onCaptureReadReturned(captureLink, bridge, result) }
            } catch (failure: Exception) {
                constructionFailure = failure
                null
            }
        }
        if (read == null) {
            val settlement = discardInput(record, input)
            if (settlement !== EncodingInputSettlement.Settled) {
                val failure = (settlement as? EncoderInputFailure)?.cause
                offerCurrentProductionFailure(
                    readiness = readiness,
                    problem = ScreenCaptureProblem.InternalFailure,
                    cause = failure ?: IllegalStateException("Stale encoding input discard failed"),
                )
            } else {
                constructionFailure?.let {
                    offerCurrentProductionFailure(readiness, ScreenCaptureProblem.InternalFailure, it)
                }
            }
            return
        }
        // Record allocation and bridge construction changed the production generation.
        val grant = synchronized(sessionGate) { production.prepareFreshGrant(readiness.parameters.frameRate, nowNanos) }
        when (grant) {
            SessionProduction.FreshGrantDecision.InvalidEvidence -> {
                discardReadConstruction(record, input, read)
                offerFailure(ScreenCaptureProblem.InternalFailure, IllegalStateException("Invalid fresh cadence evidence"))
            }

            is SessionProduction.FreshGrantDecision.Deferred -> {
                if (discardReadConstruction(record, input, read)) {
                    armPacingWake(grant.targetNanos, readiness.revision)
                } else {
                    offerFailure(ScreenCaptureProblem.InternalFailure, IllegalStateException("Input discard failed"))
                }
            }

            is SessionProduction.FreshGrantDecision.Grant -> installAndSubmitRead(readiness, read, grant)
        }
    }

    private fun installAndSubmitRead(
        readiness: SessionTopology.ProductionReadiness,
        read: SessionReadBridge,
        grant: SessionProduction.FreshGrantDecision.Grant,
    ) {
        val request = synchronized(sessionGate) {
            val mayRun = lifecycle.canRunProduction(
                sessionReady = topology.allowsProductionFor(readiness.revision),
                revisionCurrent = topology.isRevisionSettled(readiness.revision),
            )
            if (!mayRun || !readiness.isCurrent(topology) || !grant.isCurrent(production)) return@synchronized null
            val installed = captureLink.installReadLocked(read) ?: return@synchronized null
            production.commitFreshRead(read, grant)
            installed
        }
        if (request == null) {
            if (!discardReadConstruction(read.record, read.input, read)) {
                offerFailure(ScreenCaptureProblem.InternalFailure, IllegalStateException("Input discard failed"))
            }
            return
        }
        val accepted = try {
            captureLink.submitRead(request)
        } catch (failure: Exception) {
            settleRejectedRead(read, failure)
            return
        }
        if (!accepted) settleRejectedRead(read, IllegalStateException("Capture Read dispatch was rejected"))
    }

    private fun settleRejectedRead(read: SessionReadBridge, failure: Exception) {
        val request = synchronized(sessionGate) { captureLink.recordReadDispatchRejectionLocked(read) }
        if (request == null) {
            val detached = synchronized(sessionGate) { captureLink.settleDetachedReadDispatchRejectionLocked(read) }
            if (detached) discardInput(read.record, read.input)
            return
        }
        val settlement = discardInput(read.record, read.input)
        var progress: TerminalProgress? = null
        serializePublication {
            synchronized(sessionGate) {
                val isCurrent = lifecycle.canRunProduction(
                    sessionReady = topology.allowsProductionFor(read.record.configRevision),
                    revisionCurrent = topology.isRevisionSettled(read.record.configRevision),
                ) && production.currentRecordMatches(read.record)
                check(production.clearProduction(read, read.record) === read.record)
                check(captureLink.settleRejectedReadLocked(request, restoreOpportunity = false))
                val settlementFailure = (settlement as? EncoderInputFailure)?.cause
                if (isCurrent) {
                    progress = offerTerminalAndPlanProgressLocked(
                        SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.InternalFailure, settlementFailure ?: failure),
                    )
                }
            }
        }
        continueTerminalProgress(progress)
    }

    private fun discardReadConstruction(record: SessionProductionRecord, input: EncodingInput, read: SessionReadBridge?): Boolean {
        val result = discardInput(record, input)
        if (read != null && result === EncodingInputSettlement.Settled) {
            synchronized(sessionGate) { production.clearUninstalledRead(read) }
        }
        return result === EncodingInputSettlement.Settled
    }

    private fun consumeRead(read: SessionReadBridge) {
        // A terminal contender closes ordinary admission. A selected fill can still count before the
        // terminal claim, and admission closure alone does not make its revision stale.
        val result = read.requireClaimedResult()
        var semanticCurrent = false
        var canEncodeCurrentRead: Boolean
        var settlementRequest: SessionEncodingLink.ProductionRequest? = null
        var settlementBeginFailure: EncoderInputFailure? = null
        synchronized(sessionGate) {
            val sessionReady = topology.allowsProductionFor(read.record.configRevision)
            val revisionCurrent = topology.isRevisionSettled(read.record.configRevision)
            val productionCurrent = production.currentRecordMatches(read.record) && production.currentReadMatches(read)
            semanticCurrent = sessionReady && revisionCurrent && productionCurrent
            canEncodeCurrentRead = lifecycle.canRunProduction(sessionReady = sessionReady, revisionCurrent = revisionCurrent) && productionCurrent
            when (result) {
                is CaptureReadResult.Filled -> {
                    production.recordReadback(result.readbackDurationNanos)
                    if (canEncodeCurrentRead) {
                        if (!production.clearReadKeepProduction(read, read.record)) {
                            settlementBeginFailure = EncoderInputFailure(
                                problem = ScreenCaptureProblem.InternalFailure,
                                cause = IllegalStateException("Fresh read identity changed"),
                            )
                        } else {
                            settlementRequest = encodingLink.beginSettlementLocked(read.record, read.input, isEncodeSettlement = true)
                            if (settlementRequest == null) {
                                settlementBeginFailure = EncoderInputFailure(
                                    problem = ScreenCaptureProblem.InternalFailure,
                                    cause = IllegalStateException("Encoding input settlement identity mismatch"),
                                )
                                production.clearProduction(null, read.record)
                            }
                        }
                    } else {
                        if (!semanticCurrent) production.recordStaleProductionDrop()
                        settlementRequest = encodingLink.beginSettlementLocked(read.record, read.input, isEncodeSettlement = false)
                        if (settlementRequest == null) {
                            settlementBeginFailure = EncoderInputFailure(
                                problem = ScreenCaptureProblem.InternalFailure,
                                cause = IllegalStateException("Encoding input settlement identity mismatch"),
                            )
                        }
                        production.clearProduction(read, read.record)
                    }
                }

                is CaptureReadResult.Failed -> {
                    production.recordFailedProductionDrop()
                    settlementRequest = encodingLink.beginSettlementLocked(read.record, read.input, isEncodeSettlement = false)
                    if (settlementRequest == null) {
                        settlementBeginFailure = EncoderInputFailure(
                            ScreenCaptureProblem.InternalFailure,
                            IllegalStateException("Encoding input settlement identity mismatch"),
                        )
                    }
                    production.clearProduction(read, read.record)
                }

                is CaptureReadResult.CutoffInert -> {
                    settlementRequest = encodingLink.beginSettlementLocked(read.record, read.input, isEncodeSettlement = false)
                    if (settlementRequest == null) {
                        settlementBeginFailure = EncoderInputFailure(
                            problem = ScreenCaptureProblem.InternalFailure,
                            cause = IllegalStateException("Encoding input settlement identity mismatch"),
                        )
                    }
                    production.clearProduction(read, read.record)
                }
            }
        }

        val settlement = settlementRequest?.let { executeBegunInputSettlement(read, it) } ?: checkNotNull(settlementBeginFailure)
        var progress: TerminalProgress? = null
        serializePublication {
            synchronized(sessionGate) {
                val exactCurrent = semanticCurrent && lifecycle.canRunProduction(
                    sessionReady = topology.allowsProductionFor(read.record.configRevision),
                    revisionCurrent = topology.isRevisionSettled(read.record.configRevision),
                )
                val admission = settlementRequest?.let {
                    encodingLink.recordSettlementOutcomeLocked(read.record, read.input, settlement)
                }
                val failure = when (admission) {
                    SessionEncodingLink.SettlementAdmission.CallbackWithoutTransfer -> EncoderInputFailure(
                        ScreenCaptureProblem.InternalFailure,
                        (settlement as? EncoderInputFailure)?.cause ?: IllegalStateException("Encoding callback without transferred input"),
                    )

                    SessionEncodingLink.SettlementAdmission.Mismatch -> EncoderInputFailure(
                        ScreenCaptureProblem.InternalFailure,
                        IllegalStateException("Encoding settlement return identity mismatch"),
                    )

                    else -> settlement as? EncoderInputFailure
                }
                if (failure != null && result !is CaptureReadResult.Failed) production.recordFailedProductionDrop()
                if (settlement !== EncodingInputSettlement.Transferred || admission == SessionEncodingLink.SettlementAdmission.Mismatch) {
                    production.clearProduction(null, read.record)
                }
                val admissionOpen = lifecycle.isOrdinaryAdmissionOpen
                val semanticFailure = when {
                    result is CaptureReadResult.Failed &&
                            (exactCurrent || (result.scope == CaptureFailureScope.OwnerInvalidated)) -> result.problem to result.cause

                    failure != null &&
                            (exactCurrent || (admissionOpen && admission == SessionEncodingLink.SettlementAdmission.CallbackWithoutTransfer)) ->
                        failure.problem to failure.cause

                    admissionOpen && admission == SessionEncodingLink.SettlementAdmission.DuplicateCallback ->
                        ScreenCaptureProblem.InternalFailure to IllegalStateException("Encoding production return correlation mismatch")

                    else -> null
                }
                semanticFailure?.let { (problem, cause) ->
                    progress = offerTerminalAndPlanProgressLocked(
                        SessionLifecycle.TerminalDecision.Failed(problem, cause),
                    )
                }
            }
        }
        continueTerminalProgress(progress)
    }

    /** Presentation time comes from the capture grant, even when loan submission occurs later. */
    private fun executeBegunInputSettlement(
        read: SessionReadBridge,
        request: SessionEncodingLink.ProductionRequest,
    ): EncodingInputSettlement = try {
        if (request.isEncodeSettlement == true) {
            read.input.submit(read.record.captureRevision, read.captureGrantNanos, request)
        } else {
            read.input.discard()
        }
    } catch (failure: Exception) {
        EncoderInputFailure(ScreenCaptureProblem.InternalFailure, failure)
    }

    private fun discardInput(record: SessionProductionRecord, input: EncodingInput): EncodingInputSettlement {
        val request = synchronized(sessionGate) {
            encodingLink.beginSettlementLocked(record, input, isEncodeSettlement = false)
        }
        if (request == null) {
            return EncoderInputFailure(
                problem = ScreenCaptureProblem.InternalFailure,
                cause = IllegalStateException("Encoding input settlement identity mismatch"),
            )
        }
        val result = try {
            input.discard()
        } catch (failure: Exception) {
            EncoderInputFailure(ScreenCaptureProblem.InternalFailure, failure)
        }
        val admission = synchronized(sessionGate) {
            encodingLink.recordSettlementOutcomeLocked(record, input, result)
        }
        return if (admission == SessionEncodingLink.SettlementAdmission.Recorded) result else EncoderInputFailure(
            problem = ScreenCaptureProblem.InternalFailure,
            cause = IllegalStateException("Encoding settlement return identity mismatch"),
        )
    }

    private fun consumeTransferredInputResult(fact: SessionEncodingLink.ProductionFact) {
        val record = fact.request.record
        when (val result = fact.result) {
            EncodingInputSettlement.Settled -> synchronized(sessionGate) { production.clearProduction(null, record) }

            TransferredInputResult.TargetReadinessInvalidated -> {
                // Layout invalidation applies even when the completed frame is obsolete.
                var publication: OrdinaryPublication.State? = null
                serializePublication {
                    synchronized(sessionGate) {
                        production.clearProduction(null, record)
                        if (!lifecycle.isOrdinaryAdmissionOpen) return@synchronized
                        val invalidatesActivePlan = topology.invalidateEncodingReadiness()
                        if (invalidatesActivePlan) {
                            lifecycle.pauseProduction()
                            production.suppressPacingWake()
                            val paused = checkNotNull(topology.prepareReconfiguration())
                            val state = ScreenCaptureState.Reconfiguring.create(
                                requestedParameters = paused.requestedParameters,
                                lastOutputInfo = paused.historicalOutputInfo,
                                isCapturedContentVisible = paused.isCapturedContentVisible,
                            )
                            topology.commitPausedPublication(paused)
                            publication = reserveStateLocked(state)
                        }
                    }
                }
                publication?.let {
                    if (!publishOrdinary(it).canContinueOrdinaryWork) return
                }
                invalidateEncoderInputContinuity()
            }

            is EncoderInputFailure -> {
                var progress: TerminalProgress? = null
                serializePublication {
                    synchronized(sessionGate) {
                        val isCurrent = lifecycle.canRunProduction(
                            sessionReady = topology.allowsProductionFor(record.configRevision),
                            revisionCurrent = topology.isRevisionSettled(record.configRevision),
                        ) && production.currentRecordMatches(record)
                        production.clearProduction(null, record)
                        if (isCurrent) {
                            progress = offerTerminalAndPlanProgressLocked(
                                SessionLifecycle.TerminalDecision.Failed(result.problem, result.cause),
                            )
                        }
                    }
                }
                continueTerminalProgress(progress)
            }

        }
    }

    private fun armPacingWake(targetNanos: Long, revision: Long) {
        synchronized(sessionGate) {
            if (!lifecycle.isOrdinaryAdmissionOpen || !topology.isRevisionSettled(revision)) return
            production.armPacingWake(targetNanos, revision)
        }
        syncPacingWakeTask()
    }

    private fun enterPacingWake() {
        val isCurrent = synchronized(sessionGate) {
            val wake = pacingWakePostReservation
            pacingWakePostReservation = null
            wake != null && production.clearPacingWake(wake) && lifecycle.isOrdinaryAdmissionOpen && topology.isRevisionSettled(wake.configRevision)
        }
        if (isCurrent) signalControl()
    }

    /**
     * Revalidate the post reservation and logical wake after sampling the clock, before posting the delay rounded
     * up to milliseconds. Entry can race the post return.
     */
    private fun syncPacingWakeTask() {
        var removeExisting = false
        var wakeToPost: SessionProduction.PacingWake? = null
        synchronized(sessionGate) {
            val logical = if (lifecycle.isOrdinaryAdmissionOpen) {
                production.currentPacingWake()
            } else {
                production.suppressPacingWake()
                null
            }
            val reservedWake = pacingWakePostReservation
            if (reservedWake !== logical) {
                pacingWakePostReservation = logical
                removeExisting = reservedWake != null
                wakeToPost = logical
            }
        }
        val executor = controlExecutor
        if (removeExisting && executor != null) executor.removeCallbacks(pacingWakeTask)
        val wake = wakeToPost ?: return
        if (executor == null) {
            settlePacingSchedulingFailure(wake, IllegalStateException("Control executor unavailable for pacing wake"))
            return
        }
        val remainingNanos = try {
            maxOf(0L, Math.subtractExact(wake.targetNanos, elapsedRealtimeClock.nowNanos()))
        } catch (failure: Exception) {
            settlePacingSchedulingFailure(wake, failure)
            return
        }
        val stillPending = synchronized(sessionGate) {
            pacingWakePostReservation === wake && production.currentPacingWake() === wake
        }
        if (!stillPending) return
        val accepted = try {
            executor.postDelayed(pacingWakeTask, nanosToCeilingMillis(remainingNanos))
        } catch (failure: Exception) {
            settlePacingSchedulingFailure(wake, failure)
            return
        }
        if (!accepted) {
            settlePacingSchedulingFailure(wake, IllegalStateException("Delayed Control pacing wake was rejected"))
        }
    }

    private fun settlePacingSchedulingFailure(wake: SessionProduction.PacingWake, failure: Exception) {
        val shouldFail = synchronized(sessionGate) {
            if (pacingWakePostReservation !== wake) return@synchronized false
            if (production.currentPacingWake() !== wake) return@synchronized false
            pacingWakePostReservation = null
            production.clearPacingWake(wake)
        }
        if (shouldFail) offerFailure(ScreenCaptureProblem.InternalFailure, failure)
    }

    private fun publishStatsIfDue() {
        val nowNanos = try {
            elapsedRealtimeClock.nowNanos()
        } catch (failure: Exception) {
            offerFailure(ScreenCaptureProblem.InternalFailure, failure)
            return
        }
        val candidate = try {
            synchronized(sessionGate) {
                if (!lifecycle.canRunProduction(sessionReady = topology.allowsProduction, revisionCurrent = true)) return
                production.prepareStatsPublication(nowNanos)
            }
        } catch (failure: Exception) {
            offerFailure(ScreenCaptureProblem.InternalFailure, failure)
            return
        } ?: return
        var publication: OrdinaryPublication.Stats? = null
        serializePublication {
            synchronized(sessionGate) {
                if (!lifecycle.canRunProduction(sessionReady = topology.allowsProduction, revisionCurrent = true) || !candidate.isCurrent(production)) {
                    return@synchronized
                }
                production.commitStatsPublication(candidate)
                publication = reserveStatsLocked(candidate.stats)
            }
        }
        publication?.let(::publishOrdinary)
    }

    private fun invalidateEncoderInputContinuity() {
        synchronized(sessionGate) { encoderRevision = null }
        encoderSessionOwner.notifyCaptureInputChanged(CaptureInputChange.Paused(imageContinuityLost = true, frameRateChanged = false))
    }

    private fun updateEncoderCaptureInput() {
        val revision = synchronized(sessionGate) {
            val readiness = topology.prepareProductionReadiness()
            val active =
                readiness != null && lifecycle.canRunProduction(
                    topology.allowsProductionFor(readiness.revision),
                    topology.isRevisionSettled(readiness.revision),
                )
            if (!active) {
                if (encoderRevision == null) return
                encoderRevision = null
                return@synchronized null
            }
            val previous = encoderRevision
            if (previous != null && previous.status == CaptureRevision.Status.Active) return
            val configRevision = readiness.revision
            lateinit var next: CaptureRevision
            next = CaptureRevision(
                outputInfo = readiness.plan.outputInfo,
                readStatus = {
                    synchronized(sessionGate) {
                        when {
                            !topology.isRevisionSettled(configRevision) -> CaptureRevision.Status.Obsolete
                            !lifecycle.isOrdinaryAdmissionOpen -> CaptureRevision.Status.Closed
                            encoderRevision !== next || !topology.allowsProductionFor(configRevision) -> CaptureRevision.Status.Obsolete
                            else -> CaptureRevision.Status.Active
                        }
                    }
                },
                failure = ::offerFailure,
            ) { source, event, message, cause ->
                emitDiagnostic(source, event, cause) { message }
            }
            encoderRevision = next
            next
        }
        val change = if (revision == null) {
            CaptureInputChange.Paused(imageContinuityLost = false, frameRateChanged = false)
        } else {
            CaptureInputChange.Active(revision)
        }
        encoderSessionOwner.notifyCaptureInputChanged(change)
    }

    private fun handlePendingTerminal(): Boolean {
        val pending = synchronized(sessionGate) { lifecycle.isTerminalPending }
        if (pending) tryClaimAndPublishTerminal()
        return pending
    }

    private fun tryClaimAndPublishTerminal() {
        while (true) {
            if (synchronized(sessionGate) { terminalPublicationClaimed || ordinaryPublicationReservation != null }) return
            // Defer terminal claim while the cutoff hook is in progress. A caught Exception completes the
            // attempt without authorizing physical close.
            if (!encoderSessionOwner.tryFinishCutoffAttempt()) return

            var returnedDuringClaim: SessionReadBridge? = null
            val terminalPublication = serializePublication {
                synchronized(sessionGate) {
                    if (terminalPublicationClaimed) return@synchronized null
                    if (ordinaryPublicationReservation != null) return@synchronized null
                    if (::captureLink.isInitialized) {
                        captureLink.takeReturnedReadLocked()?.let {
                            returnedDuringClaim = it
                            return@synchronized null
                        }
                    }

                    val lifecyclePreparation = lifecycle.prepareTerminal() ?: return@synchronized null
                    val topologyEvidence = topology.prepareTerminalEvidence()
                    val productionSnapshot = production.prepareTerminal()
                    val preparation = TerminalPublicationCandidate(
                        lifecycle = lifecyclePreparation,
                        topology = topologyEvidence,
                        production = productionSnapshot,
                        state = terminalState(lifecyclePreparation.decision, topologyEvidence),
                        diagnostic = terminalDiagnostic(lifecyclePreparation.decision),
                    )

                    if (!lifecycle.isTerminalPreparationCurrent(preparation.lifecycle) ||
                        !preparation.topology.belongsTo(topology) ||
                        !preparation.production.isCurrent(production)
                    ) return@synchronized null
                    val currentRead = preparation.production.installedRead
                    if (::captureLink.isInitialized || ::encodingLink.isInitialized) {
                        check(::captureLink.isInitialized && ::encodingLink.isInitialized)
                        check(captureLink.prevalidateTerminalFreezeLocked(currentRead))
                        check(encodingLink.canFreezeTerminalLocked(currentRead?.record, currentRead?.input))
                    }

                    // Freeze detaches an installed read for exact late settlement and drops unselected input facts.
                    if (::captureLink.isInitialized) {
                        captureLink.freezeTerminalLocked(currentRead)
                        encodingLink.freezeTerminalLocked(currentRead?.record, currentRead?.input)
                    }
                    lifecycle.commitTerminal(preparation.lifecycle)
                    production.commitTerminal(preparation.production)
                    topology.invalidateActiveTopology()
                    pacingWakePostReservation = null
                    terminalPublicationClaimed = true
                    preparation
                }
            }
            if (terminalPublication == null) {
                val exactReturnedDuringClaim = returnedDuringClaim
                if (exactReturnedDuringClaim != null) {
                    consumeRead(exactReturnedDuringClaim)
                    continue
                }
                if (synchronized(sessionGate) { controlWorkPending && controlExecutor != null }) signalControl()
                return
            }

            observations.publishTerminal(
                finalStats = terminalPublication.production.finalStats,
                diagnosticRequest = terminalPublication.diagnostic,
                terminalState = terminalPublication.state,
            )
            terminalPublication.lifecycle.startSettlement?.complete()
            // The terminal claim rules out a new wake failure. A previously reserved failure still wins even if
            // its dispatcher has not notified the shared wait yet.
            val wakeFailure = synchronized(sessionGate) { terminalControlWakeFailure }
            if (wakeFailure == null) {
                terminalPublicationCompletion.complete(Unit)
            } else {
                terminalPublicationCompletion.completeExceptionally(wakeFailure)
            }
            controlExecutor?.removeCallbacks(pacingWakeTask)
            bootstrap.requestBootstrapRetirement()
            if (::metricsOwner.isInitialized) {
                metricsOwner.retire()
            }
            if (::captureLink.isInitialized) {
                captureLink.retire()
            }
            encoderSessionOwner.retire()
            controlExecutor?.requestQuit()
            return
        }
    }

    private fun terminalState(decision: SessionLifecycle.TerminalDecision, evidence: SessionTopology.TerminalEvidence): ScreenCaptureState = when (decision) {
        SessionLifecycle.TerminalDecision.Requested ->
            ScreenCaptureState.Stopped.create(ScreenCaptureStopReason.Requested, evidence.requestedParameters, evidence.lastOutputInfo)

        SessionLifecycle.TerminalDecision.ProjectionStopped ->
            ScreenCaptureState.Stopped.create(ScreenCaptureStopReason.ProjectionStopped, evidence.requestedParameters, evidence.lastOutputInfo)

        is SessionLifecycle.TerminalDecision.Failed ->
            ScreenCaptureState.Failed.create(decision.problem, evidence.requestedParameters, evidence.lastOutputInfo)
    }

    private fun terminalDiagnostic(decision: SessionLifecycle.TerminalDecision): SessionObservationPublisher.DiagnosticRequest? = when (decision) {
        SessionLifecycle.TerminalDecision.Requested, SessionLifecycle.TerminalDecision.ProjectionStopped -> null
        is SessionLifecycle.TerminalDecision.Failed -> SessionObservationPublisher.DiagnosticRequest(
            source = "SessionCoordinator",
            eventName = "TerminalFailure",
            message = "Session failed: ${decision.problem.name}",
            cause = decision.cause,
        )
    }

    private fun offerEncoderInputFailure(cause: Exception, ifCurrent: (() -> Unit) -> Unit) {
        val progress = serializePublication {
            synchronized(sessionGate) {
                if (!lifecycle.isOrdinaryAdmissionOpen) return@synchronized null
                var admitted: TerminalProgress? = null
                ifCurrent {
                    admitted = offerTerminalAndPlanProgressLocked(SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.InternalFailure, cause))
                }
                admitted
            }
        }
        continueTerminalProgress(progress)
    }

    private fun offerFailure(problem: ScreenCaptureProblem, cause: Throwable?) =
        offerTerminal(SessionLifecycle.TerminalDecision.Failed(problem, cause))

    private fun offerCurrentProductionFailure(readiness: SessionTopology.ProductionReadiness, problem: ScreenCaptureProblem, cause: Throwable?) {
        val progress = serializePublication {
            synchronized(sessionGate) {
                val isCurrent = lifecycle.canRunProduction(
                    sessionReady = topology.allowsProductionFor(readiness.revision),
                    revisionCurrent = topology.isRevisionSettled(readiness.revision),
                ) && readiness.isCurrent(topology)
                if (!isCurrent) return@synchronized null
                offerTerminalAndPlanProgressLocked(SessionLifecycle.TerminalDecision.Failed(problem, cause))
            }
        }
        continueTerminalProgress(progress)
    }

    private fun offerTerminalLocked(decision: SessionLifecycle.TerminalDecision): Boolean {
        val offer = (lifecycle.offerTerminal(decision) as? SessionLifecycle.TerminalOffer.Accepted) ?: return false
        if (offer.closesOrdinaryAdmission) {
            detachStartupDeadlineTaskLocked()
            startupDeadlineHandoffFailure = null
            encoderSessionOwner.closeAdmission()
            if (controlExecutor == null) bootstrapOwnership.fenceFirstControlTransfer()
        }
        return true
    }

    private fun offerTerminalAndPlanProgressLocked(decision: SessionLifecycle.TerminalDecision): TerminalProgress? {
        check(Thread.holdsLock(publicationGate) && Thread.holdsLock(sessionGate))
        if (!offerTerminalLocked(decision)) return null
        if (controlExecutor == null) return TerminalProgress(wake = null, tryPublishBeforeControlTransfer = true)
        controlWorkPending = true
        return TerminalProgress(wake = reserveImmediateControlWakeLocked(), tryPublishBeforeControlTransfer = false)
    }

    private fun continueTerminalProgress(progress: TerminalProgress?) {
        if (progress == null) return
        postControlWake(progress.wake)
        if (progress.tryPublishBeforeControlTransfer) tryClaimAndPublishTerminal()
    }

    private fun checkStartupDeadlineOnControl() {
        val deadline = synchronized(sessionGate) { lifecycle.startupDeadlineCandidate } ?: return
        val nowNanos = try {
            elapsedRealtimeClock.nowNanos()
        } catch (failure: Exception) {
            offerFailure(ScreenCaptureProblem.InternalFailure, failure)
            return
        }
        val failure = synchronized(sessionGate) {
            checkStartupDeadlineOnControlLocked(deadline, nowNanos, "Elapsed realtime regressed on Control")
        }
        failure?.let(::offerTerminal)
    }

    private fun checkStartupDeadlineOnControlLocked(
        deadline: SessionLifecycle.StartupDeadline,
        nowNanos: Long,
        regressionMessage: String,
    ): SessionLifecycle.TerminalDecision.Failed? =
        startupDeadlineHandoffFailureLocked(deadline) ?: when (lifecycle.checkStartupDeadline(deadline, nowNanos)) {
            SessionLifecycle.StartupCheck.ClockRegressed ->
                SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.InternalFailure, IllegalStateException(regressionMessage))

            SessionLifecycle.StartupCheck.DeadlineExpired ->
                SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.CaptureUnavailable, null)

            SessionLifecycle.StartupCheck.WithinWindow, SessionLifecycle.StartupCheck.Stale -> null
        }

    private fun startupDeadlineHandoffFailureLocked(deadline: SessionLifecycle.StartupDeadline): SessionLifecycle.TerminalDecision.Failed? =
        startupDeadlineHandoffFailure
            ?.takeIf { lifecycle.isStartupDeadlineCurrent(deadline) }
            ?.let { SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.InternalFailure, it) }

    /**
     * Uses a relative scheduler delay derived from the exact elapsed-realtime deadline. The worker check
     * samples again on entry and may rearm if early. Startup checks on Control can independently report expiry.
     */
    private fun scheduleStartupDeadlineCheck(deadline: SessionLifecycle.StartupDeadline) {
        if (!synchronized(sessionGate) { lifecycle.isStartupDeadlineCurrent(deadline) }) return
        val nowNanos = try {
            elapsedRealtimeClock.nowNanos()
        } catch (failure: Exception) {
            offerStartupDeadlineFailure(deadline, failure)
            return
        }
        if (nowNanos < deadline.preAdmissionSampleNanos) {
            offerStartupDeadlineFailure(deadline, IllegalStateException("Elapsed realtime regressed while arming"))
            return
        }
        val task = synchronized(sessionGate) {
            if (!lifecycle.isStartupDeadlineCurrent(deadline)) return
            check(startupDeadlineTask == null)
            StartupDeadlineTask(this, deadline).also { startupDeadlineTask = it }
        }
        val accepted = try {
            delayedEntryScheduler.trySchedule(task, maxOf(0L, deadline.deadlineNanos - nowNanos))
        } catch (failure: Exception) {
            offerStartupDeadlineFailure(deadline, failure)
            return
        }
        if (!accepted) {
            offerStartupDeadlineFailure(deadline, IllegalStateException("Startup deadline scheduling was rejected"))
        }
    }

    private fun detachStartupDeadlineTaskLocked() {
        startupDeadlineTask?.detach()
        startupDeadlineTask = null
    }

    private fun claimStartupDeadlineTaskLocked(task: StartupDeadlineTask): Boolean {
        if (startupDeadlineTask !== task) return false
        detachStartupDeadlineTaskLocked()
        return lifecycle.isStartupDeadlineCurrent(task.deadline)
    }

    private fun recordStartupDeadlineHandoffFailure(task: StartupDeadlineTask, cause: Exception) {
        synchronized(sessionGate) {
            if (!claimStartupDeadlineTaskLocked(task)) return
            startupDeadlineHandoffFailure = cause
        }
    }

    private fun runStartupDeadlineCheck(task: StartupDeadlineTask) {
        if (!synchronized(sessionGate) { claimStartupDeadlineTaskLocked(task) }) return
        val deadline = task.deadline
        val nowNanos = try {
            elapsedRealtimeClock.nowNanos()
        } catch (failure: Exception) {
            offerStartupDeadlineFailure(deadline, failure)
            return
        }
        var rearm = false
        val progress = serializePublication {
            synchronized(sessionGate) {
                when (lifecycle.checkStartupDeadline(deadline, nowNanos)) {
                    SessionLifecycle.StartupCheck.ClockRegressed -> offerTerminalAndPlanProgressLocked(
                        SessionLifecycle.TerminalDecision.Failed(
                            ScreenCaptureProblem.InternalFailure,
                            IllegalStateException("Elapsed realtime regressed at startup deadline"),
                        ),
                    )

                    SessionLifecycle.StartupCheck.DeadlineExpired -> offerTerminalAndPlanProgressLocked(
                        SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.CaptureUnavailable, null),
                    )

                    SessionLifecycle.StartupCheck.WithinWindow -> {
                        rearm = true
                        null
                    }

                    SessionLifecycle.StartupCheck.Stale -> null
                }
            }
        }
        continueTerminalProgress(progress)
        if (rearm) scheduleStartupDeadlineCheck(deadline)
    }

    private fun offerStartupDeadlineFailure(deadline: SessionLifecycle.StartupDeadline, cause: Exception) {
        val progress = serializePublication {
            synchronized(sessionGate) {
                if (!lifecycle.isStartupDeadlineCurrent(deadline)) return@synchronized null
                offerTerminalAndPlanProgressLocked(SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.InternalFailure, cause))
            }
        }
        continueTerminalProgress(progress)
    }

    private fun reserveImmediateControlWakeLocked(): ImmediateControlWake? {
        val executor = controlExecutor ?: return null
        if (lifecycle.isTerminal || ordinaryPublicationReservation != null || controlTurnInProgress || pendingControlWake != null) return null
        return ImmediateControlWake(this, executor).also { pendingControlWake = it }
    }

    private fun postControlWake(wake: ImmediateControlWake?) {
        if (wake == null) return
        val accepted = try {
            wake.executor.post(wake.task)
        } catch (failure: Exception) {
            settleRejectedWake(wake, failure)
            return
        }
        if (!accepted) {
            settleRejectedWake(wake, IllegalStateException("Control wake dispatch was rejected"))
        }
    }

    private fun enterImmediateWake(wake: ImmediateControlWake) {
        val entered = synchronized(sessionGate) {
            if (pendingControlWake !== wake) return@synchronized false
            pendingControlWake = null
            if (lifecycle.isTerminal) return@synchronized false
            check(!controlTurnInProgress)
            controlTurnInProgress = true
            true
        }
        if (entered) wake.executor.enterTurn()
    }

    /**
     * Clears only a matching pending wake. Later entry of its Runnable is inert. A turn that already entered has
     * consumed the reservation. The first required wake failure while terminal is pending fails the shared shutdown
     * wait and preserves the selected run outcome.
     */
    private fun settleRejectedWake(wake: ImmediateControlWake, failure: Exception) {
        val shutdownFailure = ScreenCaptureException.create(ScreenCaptureProblem.InternalFailure, failure)
        val failRun = synchronized(sessionGate) {
            if (pendingControlWake !== wake) return
            pendingControlWake = null
            when {
                lifecycle.isOrdinaryAdmissionOpen -> true
                lifecycle.isTerminalPending && terminalControlWakeFailure == null -> {
                    terminalControlWakeFailure = shutdownFailure
                    false
                }

                else -> return
            }
        }
        if (failRun) {
            offerFailure(ScreenCaptureProblem.InternalFailure, failure)
        } else {
            terminalPublicationCompletion.completeExceptionally(shutdownFailure)
        }
    }

    private fun checkedNowNanos(): Long {
        val nowNanos = try {
            elapsedRealtimeClock.nowNanos()
        } catch (failure: Exception) {
            throw ScreenCaptureException.create(ScreenCaptureProblem.InternalFailure, failure)
        }
        if (nowNanos < 0L) {
            throw ScreenCaptureException.create(
                ScreenCaptureProblem.InternalFailure,
                IllegalStateException("Elapsed realtime must be nonnegative"),
            )
        }
        return nowNanos
    }

    private fun nanosToCeilingMillis(nanos: Long): Long {
        check(nanos >= 0L)
        val whole = nanos / NANOS_PER_MILLISECOND
        return if (nanos % NANOS_PER_MILLISECOND == 0L) whole else whole + 1L
    }

    private fun emitDiagnostic(source: String, eventName: String, cause: Throwable?, message: () -> String) {
        try {
            observations.tryPublishDiagnostic(SessionObservationPublisher.DiagnosticRequest(source, eventName, message(), cause))
        } catch (_: Exception) {
        }
    }

    private suspend fun awaitStart(waiter: SessionLifecycle.StartWaiter) {
        when (val outcome = waiter.awaitCompletion()) {
            SessionLifecycle.StartOutcome.Succeeded -> Unit
            SessionLifecycle.StartOutcome.Stopped -> throw CancellationException("Screen capture start was stopped")
            is SessionLifecycle.StartOutcome.Failed -> throw outcome.failure
        }
    }

    internal fun onCaptureOpenReturned(link: SessionCaptureLink, result: CaptureOpenResult) {
        if (link !== captureLink) return
        var failure: Exception? = null
        val recorded = synchronized(sessionGate) {
            val fact = link.recordOpenReturnedLocked(result)
            if (fact == null && lifecycle.isOrdinaryAdmissionOpen) {
                failure = IllegalStateException("Capture Open return correlation mismatch")
            }
            fact != null
        }
        if (recorded) signalControl()
        failure?.let { offerFailure(ScreenCaptureProblem.InternalFailure, it) }
    }

    internal fun onCaptureApplyReturned(link: SessionCaptureLink, result: CaptureApplyResult) {
        if (link !== captureLink) return
        var failure: Exception? = null
        val recorded = synchronized(sessionGate) {
            val fact = link.recordApplyReturnedLocked(result)
            if (fact == null && lifecycle.isOrdinaryAdmissionOpen) {
                failure = IllegalStateException("Capture Apply return correlation mismatch")
            }
            fact != null
        }
        if (recorded) signalControl()
        failure?.let { offerFailure(ScreenCaptureProblem.InternalFailure, it) }
    }

    internal fun onCaptureReadReturned(link: SessionCaptureLink, read: SessionReadBridge, result: CaptureReadResult) {
        if (link !== captureLink) return
        var detachedSettlementClaimed = false
        var failure: Exception? = null
        val admission = synchronized(sessionGate) {
            val recorded = link.recordReadReturnedLocked(read, result, allowSourceOpportunityRestore = lifecycle.isOrdinaryAdmissionOpen)
            if (recorded == SessionCaptureLink.ReadReturnAdmission.Detached) {
                detachedSettlementClaimed = read.claimDetachedSettlementLocked()
            } else if (recorded == SessionCaptureLink.ReadReturnAdmission.MismatchOrDuplicate && lifecycle.isOrdinaryAdmissionOpen) {
                failure = IllegalStateException("Capture Read return correlation mismatch")
            }
            recorded
        }
        if (detachedSettlementClaimed) {
            discardInput(read.record, read.input)
            return
        }
        if (admission == SessionCaptureLink.ReadReturnAdmission.Recorded) signalControl()
        failure?.let { offerFailure(ScreenCaptureProblem.InternalFailure, it) }
    }

    internal fun onCaptureSourceAvailable(link: SessionCaptureLink, identity: CaptureSourceIdentity) {
        if (link !== captureLink) return
        val accepted = synchronized(sessionGate) {
            lifecycle.isOrdinaryAdmissionOpen && link.recordSourceAvailableLocked(identity)
        }
        if (accepted) signalControl()
    }

    internal fun onCaptureProjectionStopped(link: SessionCaptureLink, identity: CaptureProjectionIdentity) {
        if (link !== captureLink) return
        val isCorrelatedProjection = synchronized(sessionGate) { link.matchOrRecordProjectionIdentityLocked(identity) }
        if (isCorrelatedProjection) offerTerminal(SessionLifecycle.TerminalDecision.ProjectionStopped)
    }

    internal fun onCapturedContentResize(link: SessionCaptureLink, identity: CaptureProjectionIdentity, widthPx: Int, heightPx: Int) {
        if (link !== captureLink) return
        val accepted = synchronized(sessionGate) {
            lifecycle.isOrdinaryAdmissionOpen && link.recordResizeFactLocked(identity, widthPx, heightPx) != null
        }
        if (accepted) signalControl()
    }

    internal fun onCapturedContentVisibilityChanged(link: SessionCaptureLink, identity: CaptureProjectionIdentity, isVisible: Boolean) {
        if (link !== captureLink) return
        val accepted = synchronized(sessionGate) {
            lifecycle.isOrdinaryAdmissionOpen && link.recordVisibilityLocked(identity, isVisible)
        }
        if (accepted) signalControl()
    }

    internal fun onCaptureNotificationException(link: SessionCaptureLink, failure: Exception) {
        if (link === captureLink) offerFailure(ScreenCaptureProblem.InternalFailure, failure)
    }

    internal fun onEncodingPreparationResult(
        link: SessionEncodingLink,
        request: SessionEncodingLink.ReconcileRequest,
        preparationFailure: EncoderInputFailure?,
    ) {
        if (link !== encodingLink) return
        var failure: Exception? = null
        val admission = synchronized(sessionGate) {
            val recorded = link.recordReconcileCallbackLocked(request, preparationFailure)
            if (recorded == SessionEncodingLink.FactAdmission.MismatchOrDuplicate && lifecycle.isOrdinaryAdmissionOpen) {
                failure = IllegalStateException("Encoding reconcile return correlation mismatch")
            }
            recorded
        }
        if (admission == SessionEncodingLink.FactAdmission.Recorded) signalControl()
        failure?.let { offerFailure(ScreenCaptureProblem.InternalFailure, it) }
    }

    internal fun onTransferredInputResult(link: SessionEncodingLink, request: SessionEncodingLink.ProductionRequest, result: TransferredInputResult) {
        if (link !== encodingLink) return
        var failure: Exception? = null
        val admission = synchronized(sessionGate) {
            val recorded = link.recordProductionCallbackLocked(request, result)
            if (recorded == SessionEncodingLink.FactAdmission.MismatchOrDuplicate && lifecycle.isOrdinaryAdmissionOpen) {
                failure = IllegalStateException("Encoding production return correlation mismatch")
            }
            recorded
        }
        if (admission == SessionEncodingLink.FactAdmission.Recorded) signalControl()
        failure?.let { offerFailure(ScreenCaptureProblem.InternalFailure, it) }
    }

    private fun offerTerminal(decision: SessionLifecycle.TerminalDecision) {
        val progress = serializePublication {
            synchronized(sessionGate) {
                offerTerminalAndPlanProgressLocked(decision)
            }
        }
        continueTerminalProgress(progress)
    }

    private fun reserveStateLocked(state: ScreenCaptureState): OrdinaryPublication.State {
        check(Thread.holdsLock(publicationGate) && Thread.holdsLock(sessionGate))
        check(ordinaryPublicationReservation == null)
        return OrdinaryPublication.State(state).also { ordinaryPublicationReservation = it }
    }

    private fun reserveStatsLocked(stats: ScreenCaptureStats): OrdinaryPublication.Stats {
        check(Thread.holdsLock(publicationGate) && Thread.holdsLock(sessionGate))
        check(ordinaryPublicationReservation == null)
        return OrdinaryPublication.Stats(stats).also { ordinaryPublicationReservation = it }
    }

    private fun reserveActiveLocked(
        state: ScreenCaptureState.Active,
        reservation: SessionLifecycle.ActiveReservation.Reserved,
        commit: SessionTopology.ActivePublicationCommit,
    ): OrdinaryPublication.Active {
        check(Thread.holdsLock(publicationGate) && Thread.holdsLock(sessionGate))
        check(ordinaryPublicationReservation == null)
        return OrdinaryPublication.Active(state, reservation, commit).also { ordinaryPublicationReservation = it }
    }

    private fun publishOrdinary(publication: OrdinaryPublication): OrdinaryPublicationSettlement {
        // Off-gate Flow assignment can run collectors inline. The exact reservation defers immediate wakes and
        // terminal claim through assignment. Active settlement revalidates topology and Metrics before reopening
        // production.
        try {
            when (publication) {
                is OrdinaryPublication.State -> observations.publishState(publication.value)
                is OrdinaryPublication.Active -> observations.publishState(publication.value)
                is OrdinaryPublication.Stats -> observations.publishStats(publication.value)
            }
        } catch (failure: Exception) {
            val beforeControl = serializePublication {
                synchronized(sessionGate) {
                    check(ordinaryPublicationReservation === publication)
                    ordinaryPublicationReservation = null
                    if (controlExecutor != null) return@synchronized false
                    offerTerminalLocked(SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.InternalFailure, failure))
                    true
                }
            }
            if (!beforeControl) throw failure
            tryClaimAndPublishTerminal()
            return OrdinaryPublicationSettlement(canContinueOrdinaryWork = false, startSettlement = null)
        }

        var finishTerminal = false
        var startSettlement: SessionLifecycle.StartSettlement? = null
        val canContinue = serializePublication {
            synchronized(sessionGate) {
                check(ordinaryPublicationReservation === publication)
                ordinaryPublicationReservation = null
                val ordinaryAdmissionOpen = lifecycle.isOrdinaryAdmissionOpen
                var mayContinueOrdinaryWork = ordinaryAdmissionOpen
                if (publication is OrdinaryPublication.Active) {
                    val snapshot = metricsOwner.readSnapshot()
                    val canResumeProduction = ordinaryAdmissionOpen && !controlWorkPending &&
                            publication.commit.isCurrent(topology, snapshot)
                    mayContinueOrdinaryWork = canResumeProduction
                    startSettlement = lifecycle.settleActive(publication.reservation.token, canResumeProduction)
                    topology.settleActivePublication(canResumeProduction)
                    controlWorkPending = true
                }
                finishTerminal = lifecycle.isTerminalPending
                mayContinueOrdinaryWork && !finishTerminal
            }
        }
        if (finishTerminal) tryClaimAndPublishTerminal()
        return OrdinaryPublicationSettlement(canContinue, startSettlement)
    }

    private inline fun <T> serializePublication(block: () -> T): T = synchronized(publicationGate, block)

    private companion object {
        private const val STARTUP_WINDOW_NANOS: Long = 10L * NANOS_PER_SECOND
    }
}
