package io.screenstream.capture.internal.session

import android.media.projection.MediaProjection
import android.os.Build
import android.os.HandlerThread
import io.screenstream.capture.ScreenCaptureDiagnosticEvent
import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.internal.capture.AndroidEglPlatform
import io.screenstream.capture.internal.capture.AndroidGlesPlatform
import io.screenstream.capture.internal.capture.AndroidProjectionPlatform
import io.screenstream.capture.internal.capture.AndroidTargetPlatform
import io.screenstream.capture.internal.capture.CaptureApplyResult
import io.screenstream.capture.internal.capture.CaptureFailureScope
import io.screenstream.capture.internal.capture.CaptureOpenResult
import io.screenstream.capture.internal.capture.CapturePostResult
import io.screenstream.capture.internal.capture.CaptureProjectionIdentity
import io.screenstream.capture.internal.capture.CaptureReadResult
import io.screenstream.capture.internal.capture.CaptureSourceIdentity
import io.screenstream.capture.internal.capture.EglPlatform
import io.screenstream.capture.internal.capture.GlesPlatform
import io.screenstream.capture.internal.capture.ProjectionPlatform
import io.screenstream.capture.internal.capture.ProjectionStopCompletion
import io.screenstream.capture.internal.capture.TargetPlatform
import io.screenstream.capture.internal.metrics.MetricsAttachmentLifecycle
import io.screenstream.capture.internal.metrics.MetricsSnapshot
import io.screenstream.capture.internal.metrics.SessionMetricsSourceSelection
import io.screenstream.capture.internal.runtime.AndroidCaptureRuntime
import io.screenstream.capture.internal.runtime.DelayedEntryScheduler
import io.screenstream.capture.internal.runtime.ElapsedRealtimeClock
import io.screenstream.capture.internal.runtime.HandlerTaskPoster
import io.screenstream.capture.internal.runtime.HandlerThreadPlatform
import io.screenstream.capture.internal.runtime.NANOS_PER_MILLISECOND
import io.screenstream.capture.internal.runtime.NANOS_PER_SECOND
import io.screenstream.capture.internal.runtime.NonInlineDispatcher
import io.screenstream.capture.internal.session.frame.CaptureReadBridge
import io.screenstream.capture.internal.session.frame.FrameProduction
import io.screenstream.capture.internal.session.frame.FrameRecord
import io.screenstream.capture.sink.BorrowResult
import io.screenstream.capture.sink.CaptureInputChange
import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.sink.Handback
import io.screenstream.capture.sink.InputFailure
import io.screenstream.capture.sink.RgbaLoan
import io.screenstream.capture.sink.RgbaSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.CancellationException
import java.util.concurrent.FutureTask

/**
 * Coordinates semantic decisions and owner operations for one screen-capture session.
 *
 * The capture link and sink slot correlate exact operations and resources. Metrics are read as immutable snapshots.
 * Revision-scoped effects require currentness. Stale results can still supply eligible accounting or owner-health
 * evidence.
 *
 * `sessionGate` protects shared decisions and publication reservations. Platform, plugin, callback, cleanup,
 * clock, dispatch, waiting, payload, and Flow-assignment work must run outside it. Methods suffixed
 * `Locked` require `sessionGate`. Both Control turns and callbacks use them, and a callback may arrive before its
 * submit call returns.
 */
internal class SessionCoordinator(
    metricsSourceSelection: SessionMetricsSourceSelection,
    sinkSession: RgbaSession,
    private val workerDispatcher: NonInlineDispatcher = AndroidCaptureRuntime.workerDispatcher,
    handlerThreadPlatform: HandlerThreadPlatform = AndroidCaptureRuntime.handlerThreadPlatform,
    handlerTaskPoster: HandlerTaskPoster = AndroidCaptureRuntime.handlerTaskPoster,
    private val delayedEntryScheduler: DelayedEntryScheduler = AndroidCaptureRuntime.delayedEntryScheduler,
    private val elapsedRealtimeClock: ElapsedRealtimeClock = AndroidCaptureRuntime.elapsedRealtimeClock,
    currentEpochMillis: () -> Long = AndroidCaptureRuntime.currentEpochMillis,
    private val platformSdkInt: Int = Build.VERSION.SDK_INT,
    projectionPlatform: ProjectionPlatform = AndroidProjectionPlatform,
    eglPlatform: EglPlatform = AndroidEglPlatform,
    glesPlatform: GlesPlatform = AndroidGlesPlatform,
    targetPlatform: TargetPlatform = AndroidTargetPlatform,
    private val sessionGate: Any = Any(),
    private val lifecycle: SessionLifecycle = SessionLifecycle(),
    sinkAdmission: SinkAdmission = SinkAdmission(sessionGate, lifecycle),
    private val afterMetricsSuspensionPrepared: (() -> Unit)? = null,
) {
    private class ImmediateControlWake(private val coordinator: SessionCoordinator, val lane: ControlLane) : Runnable {
        override fun run() = coordinator.enterImmediateWake(this)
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
        @Volatile
        private var coordinator: SessionCoordinator? = coordinator

        override fun run() {
            val owner = coordinator ?: return
            // The worker rechecks detachment. The FutureTask contains any throwable that escapes the check.
            val workerTask = FutureTask(Runnable { coordinator?.runStartupDeadlineCheck(this) }, Unit)
            val handoffFailure = try {
                if (owner.workerDispatcher.tryDispatch(workerTask)) return
                IllegalStateException("Startup deadline worker dispatch was rejected")
            } catch (failure: Exception) {
                failure
            }
            owner.recordStartupDeadlineHandoffFailure(this, handoffFailure)
        }

        fun detach() {
            coordinator = null
        }
    }

    private val pacingWakeTask = Runnable { enterPacingWake() }
    private val readReturnCallback: (CaptureReadBridge, CaptureReadResult) -> Unit = { read, result ->
        onCaptureReadReturned(graph.captureLink, read, result)
    }

    private class TerminalPublication(
        val lifecycle: SessionLifecycle.TerminalPreparation,
        val production: FrameProduction.TerminalSnapshot,
        val state: ScreenCaptureState.Terminal,
        val retiringBootstrap: SessionBootstrap?,
    )

    private sealed interface OrdinaryPublication {
        class State(val value: ScreenCaptureState) : OrdinaryPublication

        class Active(
            val value: ScreenCaptureState.Active,
            val reservation: SessionLifecycle.ActiveReservation.Reserved,
            val commit: SessionConfiguration.ActivePublicationCommit,
        ) : OrdinaryPublication

        class Stats(val value: ScreenCaptureStats) : OrdinaryPublication
    }

    private class OrdinaryPublicationSettlement(
        val canContinueOrdinaryWork: Boolean,
        val startSettlement: SessionLifecycle.StartSettlement?,
    )

    private class TerminalActions(val wake: ImmediateControlWake?, val tryPublishBeforeControlTransfer: Boolean)

    private sealed interface ReturnedReadSelection {
        data class Selected(
            val read: CaptureReadBridge,
            val result: CaptureReadResult,
            val semanticCurrent: Boolean,
            val request: SinkCallbacks.ProductionRequest,
        ) : ReturnedReadSelection

        class Quarantined(val actions: TerminalActions?) : ReturnedReadSelection
    }

    private class QuarantinedRead(
        val bridge: CaptureReadBridge,
        val production: FrameProduction.QuarantinedRead,
        val slot: SinkFrameSlot.QuarantinedProduction,
    )

    private sealed interface HandbackOutcome {
        class Returned(val settlement: Handback) : HandbackOutcome
        class Threw(val failure: Exception) : HandbackOutcome
        class CorrelationMismatch(val failure: Exception, val returnedNormally: Boolean) : HandbackOutcome
    }

    private val observations = SessionFlowPublisher(currentEpochMillis)
    private val configuration = SessionConfiguration()
    private val production = FrameProduction(elapsedRealtimeClock.nowNanos())
    private val bootstrapOwnership = BootstrapOwnership()
    private val terminalPublicationCompletion = CompletableDeferred<TerminalReceipt>()
    private val projectionStopCompletion = ProjectionStopCompletion()

    private val sink = SinkBinding(sessionGate, sinkSession, sinkAdmission, workerDispatcher, this, observations)
    private val frameSlot = sink.frameSlot

    // Retain the builder only until transfer or the terminal claim that takes over pre-transfer retirement.
    private var bootstrap: SessionBootstrap? = SessionBootstrap(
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
        projectionStopCompletion = projectionStopCompletion,
    )

    private var sinkRevision: CaptureRevision? = null

    // A rate-only pause clears the revision, but a later geometry change still owes the sink a loss signal.
    private var sinkImageContinuityIntact = false
    private var installedGraph: SessionGraph? = null
    private val graph: SessionGraph get() = checkNotNull(installedGraph)
    private var controlWorkPending = false
    private var pendingControlWake: ImmediateControlWake? = null
    private var controlTurnInProgress = false
    private var terminalClaimFailure: Exception? = null
    private var terminalControlWakeFailure: TerminalReceipt.Failed? = null
    private var ordinaryPublicationReservation: OrdinaryPublication? = null
    private var quarantinedRead: QuarantinedRead? = null
    private var pacingWakePostReservation: FrameProduction.PacingWake? = null
    private var startupDeadlineTask: StartupDeadlineTask? = null
    private var startupDeadlineHandoffFailure: Exception? = null

    internal val state: StateFlow<ScreenCaptureState> = observations.state
    internal val stats: StateFlow<ScreenCaptureStats> = observations.stats
    internal val diagnosticEvents: SharedFlow<ScreenCaptureDiagnosticEvent> = observations.diagnosticEvents

    internal fun adoptProjection(mediaProjection: MediaProjection) {
        synchronized(sessionGate) {
            check(!lifecycle.isTerminalClaimed) { "A terminal Session cannot adopt a projection" }
            bootstrapOwnership.adoptProjection(mediaProjection)
        }
    }

    internal suspend fun start(initial: ScreenCaptureParameters): ScreenCaptureStart {
        val callerContext = currentCoroutineContext()
        val callerJob = callerContext[Job]
        var cancellationBeforeAdmission: CancellationException? = null
        var cancellationActions: TerminalActions? = null
        synchronized(sessionGate) {
            try {
                callerJob?.ensureActive()
            } catch (cancellation: CancellationException) {
                if (lifecycle.isFreshStartEligible) {
                    cancellationActions = offerTerminalAndPlanActionsLocked(SessionLifecycle.TerminalDecision.Requested)
                }
                cancellationBeforeAdmission = cancellation
            }
        }
        if (cancellationBeforeAdmission != null) {
            runTerminalActions(cancellationActions)
            throw cancellationBeforeAdmission
        }
        val preAdmissionSampleNanos = checkedNowNanos()
        val deadlineNanos = try {
            Math.addExact(preAdmissionSampleNanos, STARTUP_WINDOW_NANOS)
        } catch (failure: ArithmeticException) {
            throw ScreenCaptureException.create(ScreenCaptureProblem.InternalFailure, failure)
        }
        var startingPublication: OrdinaryPublication.State? = null
        var bootstrapToDispatch: SessionBootstrap? = null
        val deadline = synchronized(sessionGate) {
            try {
                callerJob?.ensureActive()
            } catch (cancellation: CancellationException) {
                if (lifecycle.isFreshStartEligible) {
                    cancellationActions = offerTerminalAndPlanActionsLocked(SessionLifecycle.TerminalDecision.Requested)
                }
                cancellationBeforeAdmission = cancellation
                return@synchronized null
            }
            val acceptedDeadline = lifecycle.acceptStart(preAdmissionSampleNanos, deadlineNanos)
            configuration.initialize(initial)
            startingPublication = reserveStateLocked(ScreenCaptureState.Starting)
            // A racing terminal claim can take the retirement obligation before this dispatch enters.
            bootstrapToDispatch = bootstrap
            acceptedDeadline
        }
        if (cancellationBeforeAdmission != null) {
            runTerminalActions(cancellationActions)
            throw cancellationBeforeAdmission
        }
        try {
            if (publishOrdinary(checkNotNull(startingPublication)).canContinueOrdinaryWork) {
                scheduleStartupDeadlineCheck(checkNotNull(deadline))
                try {
                    checkNotNull(bootstrapToDispatch).dispatch()
                } catch (failure: Exception) {
                    onBootstrapFailure(bootstrapOwnership, failure)
                }
            }
            callerContext.ensureActive()
            val outcome = lifecycle.startWaiter.awaitCompletion()
            callerContext.ensureActive()
            return when (outcome) {
                SessionLifecycle.StartOutcome.Succeeded -> ScreenCaptureStart.Ready
                SessionLifecycle.StartOutcome.Stopped -> ScreenCaptureStart.Stopped
                is SessionLifecycle.StartOutcome.Failed -> throw outcome.failure
            }
        } catch (cancellation: CancellationException) {
            try {
                callerContext.ensureActive()
            } catch (_: CancellationException) {
                requestStop()
            }
            throw cancellation
        }
    }

    internal fun tryUpdate(parameters: ScreenCaptureParameters): Boolean = admitParameters(parameters, retry = false)

    internal fun tryRetrySuspended(expected: ScreenCaptureParameters): Boolean = admitParameters(expected, retry = true)

    private fun admitParameters(parameters: ScreenCaptureParameters, retry: Boolean): Boolean {
        var actions: TerminalActions? = null
        var revisionFailure: ScreenCaptureException? = null
        val wake = synchronized(sessionGate) {
            val admission = try {
                if (retry) {
                    configuration.admitRetry(parameters, lifecycle.canUpdateParameters)
                } else {
                    configuration.admitUpdate(parameters, lifecycle.canUpdateParameters)
                }
            } catch (failure: ArithmeticException) {
                val cause = IllegalStateException("Session revision exhausted", failure)
                actions = offerTerminalAndPlanActionsLocked(SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.InternalFailure, cause))
                revisionFailure = ScreenCaptureException.create(ScreenCaptureProblem.InternalFailure, cause)
                return@synchronized null
            }
            when (admission) {
                SessionConfiguration.Admission.Rejected -> return false
                SessionConfiguration.Admission.Unchanged -> return true
                SessionConfiguration.Admission.Revised -> {
                    lifecycle.pauseProduction()
                    controlWorkPending = true
                    reserveImmediateControlWakeLocked()
                }
            }
        }
        // Admission is durable even if the wake cannot be posted.
        postControlWake(wake)
        runTerminalActions(actions)
        revisionFailure?.let { throw it }
        return true
    }

    internal fun requestStop() = offerTerminal(SessionLifecycle.TerminalDecision.Requested)

    internal suspend fun awaitStopped(): ScreenCaptureState.Terminal {
        currentCoroutineContext().ensureActive()
        return terminalPublicationCompletion.await().awaitStopped(lifecycle.startWaiter, projectionStopCompletion)
    }

    internal fun fenceBootstrapIfAdmissionClosed(ownership: BootstrapOwnership): Boolean = synchronized(sessionGate) {
        check(ownership === bootstrapOwnership)
        if (lifecycle.isOrdinaryAdmissionOpen) return@synchronized false
        ownership.fenceFirstControlTransfer()
        true
    }

    internal fun claimLaneStart(
        ownership: BootstrapOwnership,
        lane: BootstrapOwnership.Lane,
        thread: HandlerThread,
    ): BootstrapOwnership.LaneStartDecision = synchronized(sessionGate) {
        check(ownership === bootstrapOwnership)
        if (!lifecycle.isOrdinaryAdmissionOpen) ownership.fenceFirstControlTransfer()
        ownership.claimLaneStart(lane, thread)
    }

    internal fun reserveFirstControlPost(
        ownership: BootstrapOwnership,
        task: SessionBootstrap.FirstControlTask,
        prepared: SessionGraph,
    ): Boolean = synchronized(sessionGate) {
        check(ownership === bootstrapOwnership)
        if (!lifecycle.isOrdinaryAdmissionOpen) {
            ownership.fenceFirstControlTransfer()
            return@synchronized false
        }
        ownership.reserveFirstControlPost(task, prepared)
        true
    }

    /**
     * Claims the exact first Control task. If cutoff has not won and the startup check passes, transfers the prepared
     * graph and records first-turn entry. Returns `null` for a revoked or stale task. If the claimed task cannot
     * transfer, drives any pending terminal handling inline and returns [BootstrapOwnership.FirstControlEntry.CutoffInert]
     * if that handling returns normally.
     */
    internal fun enterFirstControlTask(
        ownership: BootstrapOwnership,
        task: SessionBootstrap.FirstControlTask,
    ): BootstrapOwnership.FirstControlEntry? {
        val deadline: SessionLifecycle.StartupDeadline?
        val entry = synchronized(sessionGate) {
            check(ownership === bootstrapOwnership)
            if (!lifecycle.isOrdinaryAdmissionOpen) ownership.fenceFirstControlTransfer()
            val claimed = ownership.claimFirstControlEntry(task) ?: return null
            deadline = lifecycle.currentStartupDeadline
            claimed
        }
        if (entry is BootstrapOwnership.FirstControlEntry.TransferAllowed) {
            val exactDeadline = checkNotNull(deadline)
            val clockSample = readStartupClock()
            val transferred = synchronized(sessionGate) {
                if (!lifecycle.isStartupDeadlineCurrent(exactDeadline)) return@synchronized false
                val failure = checkStartupDeadlineOnControlLocked(
                    exactDeadline,
                    clockSample,
                    "Elapsed realtime regressed before Control entry",
                )
                if (failure != null) {
                    offerTerminalLocked(failure)
                    return@synchronized false
                }
                val prepared = entry.graph
                check(installedGraph == null)
                ownership.prevalidateFirstControlTransfer(entry.projection)
                prepared.bindProjectionLocked(entry.projection)
                ownership.commitFirstControlTransfer()
                installedGraph = prepared
                bootstrap = null
                controlWorkPending = true
                controlTurnInProgress = true
                true
            }
            if (transferred) return entry
        }
        tryClaimAndPublishTerminal()
        return BootstrapOwnership.FirstControlEntry.CutoffInert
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

    private fun checkStartupDeadlineOnControl() {
        val deadline = synchronized(sessionGate) { lifecycle.currentStartupDeadline } ?: return
        val clockSample = readStartupClock()
        val actions = synchronized(sessionGate) {
            if (!lifecycle.isStartupDeadlineCurrent(deadline)) return@synchronized null
            checkStartupDeadlineOnControlLocked(deadline, clockSample, "Elapsed realtime regressed on Control")
                ?.let(::offerTerminalAndPlanActionsLocked)
        }
        runTerminalActions(actions)
    }

    private fun readStartupClock(): Result<Long> = try {
        Result.success(elapsedRealtimeClock.nowNanos())
    } catch (failure: Exception) {
        Result.failure(failure)
    }

    private fun checkStartupDeadlineOnControlLocked(
        deadline: SessionLifecycle.StartupDeadline,
        clockSample: Result<Long>,
        regressionMessage: String,
    ): SessionLifecycle.TerminalDecision.Failed? {
        val nowNanos = clockSample.getOrElse { cause ->
            return SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.InternalFailure, cause)
        }
        return startupDeadlineHandoffFailureLocked(deadline) ?: when (lifecycle.checkStartupDeadline(deadline, nowNanos)) {
            SessionLifecycle.StartupCheck.ClockRegressed ->
                SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.InternalFailure, IllegalStateException(regressionMessage))

            SessionLifecycle.StartupCheck.DeadlineExpired ->
                SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.CaptureUnavailable, null)

            SessionLifecycle.StartupCheck.WithinWindow, SessionLifecycle.StartupCheck.Stale -> null
        }
    }

    private fun startupDeadlineHandoffFailureLocked(deadline: SessionLifecycle.StartupDeadline): SessionLifecycle.TerminalDecision.Failed? =
        startupDeadlineHandoffFailure
            ?.takeIf { lifecycle.isStartupDeadlineCurrent(deadline) }
            ?.let { SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.InternalFailure, it) }

    /**
     * Schedules a relative delay from the exact elapsed-realtime deadline. A current worker check resamples elapsed
     * realtime and rearms if its sample is early. Control checks startup independently.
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
            offerStartupDeadlineFailure(deadline, failure, expectedTask = task)
            return
        }
        if (!accepted) {
            offerStartupDeadlineFailure(deadline, IllegalStateException("Startup deadline scheduling was rejected"), expectedTask = task)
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
        val actions = synchronized(sessionGate) {
            when (lifecycle.checkStartupDeadline(deadline, nowNanos)) {
                SessionLifecycle.StartupCheck.ClockRegressed -> offerTerminalAndPlanActionsLocked(
                    SessionLifecycle.TerminalDecision.Failed(
                        ScreenCaptureProblem.InternalFailure,
                        IllegalStateException("Elapsed realtime regressed at startup deadline"),
                    ),
                )

                SessionLifecycle.StartupCheck.DeadlineExpired -> offerTerminalAndPlanActionsLocked(
                    SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.CaptureUnavailable, null),
                )

                SessionLifecycle.StartupCheck.WithinWindow -> {
                    rearm = true
                    null
                }

                SessionLifecycle.StartupCheck.Stale -> null
            }
        }
        runTerminalActions(actions)
        if (rearm) scheduleStartupDeadlineCheck(deadline)
    }

    private fun offerStartupDeadlineFailure(
        deadline: SessionLifecycle.StartupDeadline,
        cause: Exception,
        expectedTask: StartupDeadlineTask? = null,
    ) {
        val actions = synchronized(sessionGate) {
            if (!lifecycle.isStartupDeadlineCurrent(deadline)) return@synchronized null
            if (expectedTask != null && startupDeadlineTask !== expectedTask) return@synchronized null
            offerTerminalAndPlanActionsLocked(SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.InternalFailure, cause))
        }
        runTerminalActions(actions)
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
        val wholeMillis = nanos / NANOS_PER_MILLISECOND
        return if (nanos % NANOS_PER_MILLISECOND == 0L) wholeMillis else wholeMillis + 1L
    }

    internal fun requestControlTurn() {
        val wake = synchronized(sessionGate) {
            if (lifecycle.isTerminalClaimed) return
            controlWorkPending = true
            reserveImmediateControlWakeLocked()
        }
        postControlWake(wake)
    }

    /** First entry and subsequent wakes have already claimed this turn under the session gate. */
    internal fun enterControlTurn(lane: ControlLane) {
        var allowSuccessor = false
        try {
            synchronized(sessionGate) {
                check(graph.controlLane === lane && controlTurnInProgress)
                controlWorkPending = false
            }
            runControlTurn()
            allowSuccessor = true
        } catch (failure: Exception) {
            synchronized(sessionGate) {
                // A claim failure must escape without authorizing another attempt.
                if (installedGraph?.controlLane !== lane || lifecycle.isTerminalClaimed || terminalClaimFailure === failure) throw failure
                offerTerminalLocked(SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.InternalFailure, failure))
                controlWorkPending = true
                allowSuccessor = true
            }
        } finally {
            val wake = synchronized(sessionGate) {
                check(graph.controlLane === lane && controlTurnInProgress)
                controlTurnInProgress = false
                terminalClaimFailure = null
                if (allowSuccessor && controlWorkPending) reserveImmediateControlWakeLocked() else null
            }
            postControlWake(wake)
        }
    }

    private fun runControlTurn() {
        checkStartupDeadlineOnControl()
        if (handlePendingTerminal()) return
        requestMetricsAttachmentIfNeeded()
        if (handlePendingTerminal()) return
        adoptPendingParameters()
        if (handlePendingTerminal()) return
        consumeMetrics()
        if (handlePendingTerminal()) return
        updateSinkCaptureInput()
        if (handlePendingTerminal()) return
        consumeOperationResults()
        if (handlePendingTerminal()) return
        consumeCaptureResizeAndVisibility()
        if (handlePendingTerminal()) return
        adoptPendingResizeRevision()
        if (handlePendingTerminal()) return
        if (synchronized(sessionGate) { !configuration.allowsProduction }) {
            resolvePlanAndConverge()
            if (handlePendingTerminal()) return
            publishActiveIfReady()
        }
        if (handlePendingTerminal()) return
        publishActiveVisibilityIfNeeded()
        if (handlePendingTerminal()) return
        publishPausedVisibilityIfNeeded()
        if (handlePendingTerminal()) return
        updateSinkCaptureInput()
        if (handlePendingTerminal()) return
        startFreshProduction()
        if (handlePendingTerminal()) return
        publishStatsIfDue()
        if (handlePendingTerminal()) return
        syncPacingWakeTask()
    }

    private fun reserveImmediateControlWakeLocked(): ImmediateControlWake? {
        val lane = installedGraph?.controlLane ?: return null
        if (lifecycle.isTerminalClaimed || ordinaryPublicationReservation != null || controlTurnInProgress || pendingControlWake != null) return null
        return ImmediateControlWake(this, lane).also { pendingControlWake = it }
    }

    private fun postControlWake(wake: ImmediateControlWake?) {
        if (wake == null) return
        val accepted = try {
            wake.lane.post(wake)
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
            if (lifecycle.isTerminalClaimed) return@synchronized false
            check(!controlTurnInProgress)
            controlTurnInProgress = true
            true
        }
        if (entered) enterControlTurn(wake.lane)
    }

    /**
     * Clears only a matching pending wake. Later entry of its Runnable is inert. A turn that already entered has
     * consumed the reservation. The first required wake failure while terminal is pending fails the shared shutdown
     * wait and preserves the selected run outcome.
     */
    private fun settleRejectedWake(wake: ImmediateControlWake, failure: Exception) {
        val cause = ScreenCaptureException.create(ScreenCaptureProblem.InternalFailure, failure)
        val receipt = synchronized(sessionGate) {
            if (pendingControlWake !== wake) return
            pendingControlWake = null
            when {
                lifecycle.isOrdinaryAdmissionOpen -> null
                lifecycle.hasPendingTerminalDecision && terminalControlWakeFailure == null -> {
                    // Freeze the absence of a claim now, even if a later turn publishes before notification.
                    TerminalReceipt.Failed(null, cause).also { terminalControlWakeFailure = it }
                }

                else -> return
            }
        }
        if (receipt == null) {
            offerFailure(ScreenCaptureProblem.InternalFailure, failure)
        } else {
            completeTerminalPublication(receipt)
        }
    }

    private fun requestMetricsAttachmentIfNeeded() {
        val attach = synchronized(sessionGate) {
            lifecycle.isOrdinaryAdmissionOpen && configuration.claimMetricsAttachment()
        }
        if (!attach) return
        try {
            graph.metricsAttachment.requestAttachment()
        } catch (failure: Exception) {
            offerFailure(ScreenCaptureProblem.InternalFailure, failure)
        }
    }

    private fun adoptPendingParameters() {
        val pause: CaptureInputChange.Paused
        val publication = synchronized(sessionGate) {
            if (!lifecycle.isOrdinaryAdmissionOpen) return
            val adoption = configuration.adoptPendingParameters() ?: return
            pause = CaptureInputChange.Paused(
                imageContinuityLost = adoption.imageContinuityLost,
                frameRateChanged = adoption.frameRateChanged,
            )
            sinkRevision = null
            if (adoption.imageContinuityLost) sinkImageContinuityIntact = false
            lifecycle.pauseProduction()
            if (adoption.frameRateChanged) production.resetForFrameRateChange() else production.suppressPacingWake()
            adoption.pausedPublication?.let(::reservePausedStateLocked)
        }
        if (publication != null && !publishOrdinary(publication).canContinueOrdinaryWork) return
        sink.notifyCaptureInputChanged(pause)
    }

    private fun consumeMetrics() {
        var committedSnapshot: MetricsSnapshot? = null
        var revisionAdvanced = false
        var shouldSuspend = false
        var failure: Throwable? = null
        val publication = synchronized(sessionGate) {
            if (!lifecycle.isOrdinaryAdmissionOpen) return
            val snapshot = graph.metricsAttachment.readSnapshot()
            when (val decision = configuration.prepareMetrics(snapshot, platformSdkInt)) {
                SessionConfiguration.MetricsDecision.Duplicate -> return
                SessionConfiguration.MetricsDecision.BlockedByPendingParameterUpdate -> {
                    controlWorkPending = true
                    return
                }

                is SessionConfiguration.MetricsDecision.Failed -> {
                    failure = decision.cause
                    null
                }

                is SessionConfiguration.MetricsDecision.Update -> {
                    val revision = try {
                        configuration.commitMetrics(decision)
                    } catch (cause: ArithmeticException) {
                        failure = cause
                        return@synchronized null
                    }
                    committedSnapshot = snapshot
                    revisionAdvanced = revision != null
                    // Only an Active reservation establishes output history. Earlier temporary loss keeps startup pending.
                    shouldSuspend = snapshot.metrics == null && decision.historicalOutputInfo != null
                    if (!revisionAdvanced && !decision.losesActiveMetricsReadiness) return@synchronized null
                    lifecycle.pauseProduction()
                    production.suppressPacingWake()
                    if (decision.hasActiveOutputPlan && decision.historicalOutputInfo != null) {
                        configuration.prepareReconfiguration()?.let(::reservePausedStateLocked)
                    } else {
                        null
                    }
                }
            }
        }
        failure?.let { return offerFailure(ScreenCaptureProblem.InternalFailure, it) }
        val snapshot = committedSnapshot ?: return
        publication?.let {
            if (!publishOrdinary(it).canContinueOrdinaryWork) return
            invalidateSinkInputContinuity()
        }
        if (shouldSuspend) suspendForUnavailableMetrics()
        // Suspension normally signals the loss itself, but an update can supersede it before publication.
        if (revisionAdvanced && publication == null) invalidateSinkInputContinuity(onlyIfIntact = true)
        if (synchronized(sessionGate) { !lifecycle.isOrdinaryAdmissionOpen }) return
        if (snapshot.lifecycle == MetricsAttachmentLifecycle.Completed && snapshot.hasAdoptedHandle) {
            if (snapshot.metrics == null && synchronized(sessionGate) { lifecycle.isAwaitingFirstActiveReservation }) {
                offerFailure(ScreenCaptureProblem.CaptureUnavailable, null)
            } else if (snapshot.isReady() && synchronized(sessionGate) { configuration.claimMetricsCompletionDiagnostic() }
            ) {
                emitDiagnostic("MetricsSource", "CapabilityCheck", null) { "Metrics source completed with usable metrics" }
            }
        }
    }

    private fun consumeOperationResults() {
        while (true) {
            val read = synchronized(sessionGate) {
                if (!lifecycle.isOrdinaryAdmissionOpen) return
                selectReturnedReadLocked()
            }
            when (read) {
                is ReturnedReadSelection.Selected -> {
                    consumeRead(read)
                    continue
                }

                is ReturnedReadSelection.Quarantined -> {
                    runTerminalActions(read.actions)
                    return
                }

                null -> Unit
            }
            val open = synchronized(sessionGate) { graph.captureLink.takeOpenFactLocked() }
            if (open != null) {
                consumeOpen(open)
                continue
            }
            val apply = synchronized(sessionGate) { graph.captureLink.takeApplyFactLocked() }
            if (apply != null) {
                consumeApply(apply)
                continue
            }
            val preparation = synchronized(sessionGate) { sink.takePreparationFactLocked() }
            if (preparation != null) {
                consumePreparation(preparation)
                continue
            }
            val completion = synchronized(sessionGate) { frameSlot.takeCompletionFactLocked() }
            if (completion != null) {
                consumeDeferredHandback(completion)
                continue
            }
            return
        }
    }

    private fun consumeCaptureResizeAndVisibility() {
        synchronized(sessionGate) {
            if (!lifecycle.isOrdinaryAdmissionOpen) return
            val link = graph.captureLink
            link.takeResizeFactLocked()?.let { resize ->
                configuration.recordCapturedContentResize(resize.widthPx, resize.heightPx)
            }
            link.takeVisibilityLocked()?.let(configuration::recordCapturedContentVisibility)
        }
    }

    private fun adoptPendingResizeRevision() {
        var shouldSignalContinuityLoss = false
        var failure: Exception? = null
        val publication = synchronized(sessionGate) {
            if (!lifecycle.isOrdinaryAdmissionOpen) return
            when (configuration.preparePendingResizeRevision()) {
                SessionConfiguration.PendingResizeDecision.None -> return
                SessionConfiguration.PendingResizeDecision.BlockedByPendingParameterUpdate -> {
                    controlWorkPending = true
                    return
                }

                SessionConfiguration.PendingResizeDecision.ReadyToCommit -> Unit
            }
            try {
                configuration.commitPendingResizeRevision()
            } catch (cause: ArithmeticException) {
                failure = cause
                return@synchronized null
            }
            lifecycle.pauseProduction()
            production.suppressPacingWake()
            val reserved = configuration.prepareReconfiguration()?.let(::reservePausedStateLocked)
            shouldSignalContinuityLoss = reserved != null || sinkImageContinuityIntact
            reserved
        }
        failure?.let { return offerFailure(ScreenCaptureProblem.InternalFailure, it) }
        if (publication != null && !publishOrdinary(publication).canContinueOrdinaryWork) return
        if (shouldSignalContinuityLoss) invalidateSinkInputContinuity()
    }

    private fun resolvePlanAndConverge() {
        when (val decision = synchronized(sessionGate) { configuration.preparePlanResolution(platformSdkInt) }) {
            SessionConfiguration.PlanDecision.Suspended,
            SessionConfiguration.PlanDecision.WaitingForParameterUpdate,
            SessionConfiguration.PlanDecision.WaitingForMetrics,
            SessionConfiguration.PlanDecision.Current,
                -> Unit

            is SessionConfiguration.PlanDecision.Resolved -> synchronized(sessionGate) {
                if (lifecycle.isOrdinaryAdmissionOpen && decision.isCurrent(configuration)) configuration.commitResolvedPlan(decision)
            }

            is SessionConfiguration.PlanDecision.Rejected -> {
                var shouldSignalContinuityLoss = false
                var actions: TerminalActions? = null
                var publication: OrdinaryPublication.State? = null
                synchronized(sessionGate) {
                    if (!lifecycle.isOrdinaryAdmissionOpen || !decision.isCurrent(configuration)) return@synchronized
                    configuration.commitRejectedPlan(decision)
                    if (lifecycle.isAwaitingFirstActiveReservation || (decision.problem == ScreenCaptureProblem.InternalFailure)) {
                        actions = offerTerminalAndPlanActionsLocked(
                            SessionLifecycle.TerminalDecision.Failed(decision.problem, decision.cause),
                        )
                    } else {
                        lifecycle.pauseProduction()
                        val suspension = configuration.prepareSuspension(decision.problem)
                        if (suspension != null && suspension.isCurrent(configuration)) {
                            publication = reservePausedStateLocked(suspension)
                            production.suppressPacingWake()
                            shouldSignalContinuityLoss = true
                        }
                    }
                }
                runTerminalActions(actions)
                publication?.let {
                    if (!publishOrdinary(it).canContinueOrdinaryWork) return
                }
                if (shouldSignalContinuityLoss) invalidateSinkInputContinuity()
                return
            }
        }
        val step = synchronized(sessionGate) {
            configuration.nextConvergenceStep(production.hasTrackedFrame || frameSlot.hasUnresolvedHandbackLocked)
        }
        when (step) {
            SessionConfiguration.ConvergenceStep.Waiting, SessionConfiguration.ConvergenceStep.Ready -> Unit
            is SessionConfiguration.ConvergenceStep.Open -> dispatchOpen(step)
            is SessionConfiguration.ConvergenceStep.Apply -> dispatchApply(step)
            is SessionConfiguration.ConvergenceStep.PrepareSink -> dispatchPreparation(step)
        }
    }

    private fun dispatchOpen(step: SessionConfiguration.ConvergenceStep.Open) {
        val request = synchronized(sessionGate) {
            if (!lifecycle.isOrdinaryAdmissionOpen || !step.isCurrent(configuration)) return
            val prepared = graph.captureLink.prepareOpenLocked(step.plan)
            configuration.commitCaptureOpenDispatch(step)
            prepared
        }
        val rejection = graph.captureLink.submitOpen(request) as? CapturePostResult.Rejected ?: return
        val failure = rejection.cause ?: IllegalStateException("Capture Open dispatch was rejected")
        val actions = synchronized(sessionGate) {
            val requestCleared = graph.captureLink.clearRejectedOpenLocked(request)
            if (requestCleared) configuration.settleCaptureOpenDispatchFailure(step)
            if (requestCleared && lifecycle.isOrdinaryAdmissionOpen) {
                offerTerminalAndPlanActionsLocked(SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.InternalFailure, failure))
            } else {
                null
            }
        }
        runTerminalActions(actions)
        rejection.acknowledgeSettlement()
    }

    private fun dispatchApply(step: SessionConfiguration.ConvergenceStep.Apply) {
        val request = synchronized(sessionGate) {
            if (!lifecycle.isOrdinaryAdmissionOpen || !step.isCurrent(configuration)) return
            graph.captureLink.prepareApplyLocked(step.revision, step.plan).also {
                configuration.commitCaptureApplyDispatch(step)
            }
        }
        val rejection = graph.captureLink.submitApply(request) as? CapturePostResult.Rejected ?: return
        val actions = synchronized(sessionGate) {
            if (!graph.captureLink.clearRejectedApplyLocked(request)) return
            configuration.rollbackCaptureApplyDispatch(step)
            if (lifecycle.isOrdinaryAdmissionOpen) {
                offerTerminalAndPlanActionsLocked(
                    SessionLifecycle.TerminalDecision.Failed(
                        ScreenCaptureProblem.InternalFailure,
                        rejection.cause ?: IllegalStateException("Capture Apply dispatch was rejected"),
                    ),
                )
            } else {
                null
            }
        }
        rejection.acknowledgeSettlement()
        runTerminalActions(actions)
    }

    private fun dispatchPreparation(step: SessionConfiguration.ConvergenceStep.PrepareSink) {
        val preparation = synchronized(sessionGate) {
            if (!lifecycle.isOrdinaryAdmissionOpen || !step.isCurrent(configuration)) return
            sink.reservePreparationLocked(step.preparationId).also {
                configuration.commitPreparationDispatch(step)
            }
        }
        sink.invokePrepare(preparation)
    }

    private fun consumeOpen(fact: CaptureLink.OpenFact) {
        var actions: TerminalActions? = null
        synchronized(sessionGate) {
            val candidate = configuration.matchPendingOpen(fact.request.plan) ?: return@synchronized
            when (val result = fact.result) {
                is CaptureOpenResult.Opened -> {
                    configuration.commitCaptureOpenSuccess(
                        candidate = candidate,
                        appliedPlan = fact.request.plan,
                    )
                    graph.captureLink.recordOpenCommittedLocked()
                }

                is CaptureOpenResult.Failed -> {
                    configuration.commitCaptureOpenFailure(candidate)
                    if (lifecycle.isOrdinaryAdmissionOpen) {
                        actions = offerTerminalAndPlanActionsLocked(
                            SessionLifecycle.TerminalDecision.Failed(result.problem, result.cause, result.retirementFailure),
                        )
                    }
                }

                CaptureOpenResult.CutoffInert -> {
                    configuration.commitCaptureOpenFailure(candidate)
                }
            }
        }
        runTerminalActions(actions)
    }

    private fun consumeApply(fact: CaptureLink.ApplyFact) {
        var shouldSignalContinuityLoss = false
        var actions: TerminalActions? = null
        var publication: OrdinaryPublication.State? = null
        synchronized(sessionGate) {
            val candidate = configuration.matchPendingApply(fact.request.configRevision, fact.request.plan)
                ?: return@synchronized
            when (val result = fact.result) {
                is CaptureApplyResult.Applied -> configuration.commitCaptureApplyResult(candidate, fact.request.plan)

                is CaptureApplyResult.ResourceDenied -> {
                    val isCurrent = lifecycle.isOrdinaryAdmissionOpen && candidate.isCurrent(configuration)
                    val isAwaitingFirstActive = lifecycle.isAwaitingFirstActiveReservation
                    configuration.commitCaptureApplyResult(candidate, null)
                    if (isCurrent) {
                        if (isAwaitingFirstActive) {
                            actions = offerTerminalAndPlanActionsLocked(
                                SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.ResourceExhausted, result.cause),
                            )
                        } else {
                            lifecycle.pauseProduction()
                            val suspension = configuration.prepareSuspension(ScreenCaptureProblem.ResourceExhausted)
                            if (suspension != null && suspension.isCurrent(configuration)) {
                                publication = reservePausedStateLocked(suspension)
                                production.suppressPacingWake()
                                shouldSignalContinuityLoss = true
                            }
                        }
                    }
                }

                is CaptureApplyResult.Failed -> {
                    val isCurrent = lifecycle.isOrdinaryAdmissionOpen && candidate.isCurrent(configuration)
                    configuration.commitCaptureApplyResult(candidate, null)
                    if (isCurrent || (result.scope == CaptureFailureScope.OwnerInvalidated)) {
                        actions = offerTerminalAndPlanActionsLocked(
                            SessionLifecycle.TerminalDecision.Failed(result.problem, result.cause),
                        )
                    }
                }

                CaptureApplyResult.CutoffInert -> configuration.commitCaptureApplyResult(candidate, null)
            }
        }
        runTerminalActions(actions)
        publication?.let {
            if (!publishOrdinary(it).canContinueOrdinaryWork) return
        }
        if (shouldSignalContinuityLoss) invalidateSinkInputContinuity()
    }

    private fun consumePreparation(fact: SinkBinding.PreparationFact) {
        val actions = synchronized(sessionGate) {
            val candidate = configuration.matchPendingPreparation(fact.preparationId) ?: return
            val failure = fact.failure
            val isCurrent = lifecycle.isOrdinaryAdmissionOpen && candidate.isCurrent(configuration)
            configuration.commitPreparationResult(candidate, ready = failure == null)
            if (failure != null && isCurrent) {
                offerTerminalAndPlanActionsLocked(SessionLifecycle.TerminalDecision.Failed(failure.problem, failure.cause))
            } else {
                null
            }
        }
        runTerminalActions(actions)
    }

    internal fun onCaptureOpenReturned(link: CaptureLink, result: CaptureOpenResult) {
        if (link !== graph.captureLink) return
        var failure: Exception? = null
        val recorded = synchronized(sessionGate) {
            val fact = link.recordOpenReturnedLocked(result)
            if (fact == null && lifecycle.isOrdinaryAdmissionOpen) {
                failure = IllegalStateException("Capture Open return correlation mismatch")
            }
            fact != null
        }
        if (recorded) requestControlTurn()
        failure?.let { offerFailure(ScreenCaptureProblem.InternalFailure, it) }
    }

    internal fun onCaptureApplyReturned(link: CaptureLink, result: CaptureApplyResult) {
        if (link !== graph.captureLink) return
        var failure: Exception? = null
        val recorded = synchronized(sessionGate) {
            val fact = link.recordApplyReturnedLocked(result)
            if (fact == null && lifecycle.isOrdinaryAdmissionOpen) {
                failure = IllegalStateException("Capture Apply return correlation mismatch")
            }
            fact != null
        }
        if (recorded) requestControlTurn()
        failure?.let { offerFailure(ScreenCaptureProblem.InternalFailure, it) }
    }

    internal fun onCaptureReadReturned(link: CaptureLink, read: CaptureReadBridge, result: CaptureReadResult) {
        if (link !== graph.captureLink) return
        var detachedSettlementClaimed = false
        var failure: Exception? = null
        val admission = synchronized(sessionGate) {
            val recorded = link.recordReadReturnedLocked(read, result, allowSourceOpportunityRestore = lifecycle.isOrdinaryAdmissionOpen)
            if (recorded == CaptureLink.ReadReturnAdmission.Detached) {
                detachedSettlementClaimed = read.claimDetachedSettlementLocked()
            } else if (recorded == CaptureLink.ReadReturnAdmission.MismatchOrDuplicate && lifecycle.isOrdinaryAdmissionOpen) {
                failure = IllegalStateException("Capture Read return correlation mismatch")
            }
            recorded
        }
        if (detachedSettlementClaimed) {
            discardLoan(read.record, read.loan)
            sink.dispatchCloseIfReady()
            return
        }
        if (admission == CaptureLink.ReadReturnAdmission.Recorded) requestControlTurn()
        failure?.let { offerFailure(ScreenCaptureProblem.InternalFailure, it) }
    }

    internal fun onCaptureSourceAvailable(link: CaptureLink, identity: CaptureSourceIdentity) {
        if (link !== graph.captureLink) return
        val accepted = synchronized(sessionGate) {
            lifecycle.isOrdinaryAdmissionOpen && link.recordSourceAvailableLocked(identity)
        }
        if (accepted) requestControlTurn()
    }

    internal fun onCaptureProjectionStopped(link: CaptureLink, identity: CaptureProjectionIdentity) {
        val actions = synchronized(sessionGate) {
            if (link !== graph.captureLink || !link.matchesProjectionIdentityLocked(identity)) return@synchronized null
            offerTerminalAndPlanActionsLocked(SessionLifecycle.TerminalDecision.ProjectionStopped)
        }
        runTerminalActions(actions)
    }

    internal fun onCapturedContentResize(link: CaptureLink, identity: CaptureProjectionIdentity, widthPx: Int, heightPx: Int) {
        val shouldWake = synchronized(sessionGate) {
            if (link !== graph.captureLink) return@synchronized false
            lifecycle.isOrdinaryAdmissionOpen && link.recordResizeFactLocked(identity, widthPx, heightPx) != null &&
                    link.isOpenCommittedLocked()
        }
        if (shouldWake) requestControlTurn()
    }

    internal fun onCapturedContentVisibilityChanged(link: CaptureLink, identity: CaptureProjectionIdentity, isVisible: Boolean) {
        val shouldWake = synchronized(sessionGate) {
            if (link !== graph.captureLink) return@synchronized false
            lifecycle.isOrdinaryAdmissionOpen && link.recordVisibilityLocked(identity, isVisible) && link.isOpenCommittedLocked()
        }
        if (shouldWake) requestControlTurn()
    }

    internal fun onCaptureNotificationException(link: CaptureLink, failure: Exception) {
        if (synchronized(sessionGate) { link === graph.captureLink }) offerFailure(ScreenCaptureProblem.InternalFailure, failure)
    }

    private fun publishActiveIfReady() {
        var isFirstActive = false
        var deadline: SessionLifecycle.StartupDeadline? = null
        val candidate = synchronized(sessionGate) {
            val snapshot = graph.metricsAttachment.readSnapshot()
            isFirstActive = lifecycle.isAwaitingFirstActiveReservation
            val assessment = configuration.assessActivePublication(snapshot) as?
                    SessionConfiguration.ActiveAssessment.Candidate ?: return@synchronized null
            if (!lifecycle.canAttemptActivePublication(isFirstActive)) return@synchronized null
            if (isFirstActive) {
                deadline = lifecycle.currentStartupDeadline ?: return@synchronized null
            }
            assessment
        } ?: return
        val activeState = ScreenCaptureState.Active.create(
            candidate.plan.outputInfo,
            candidate.isCapturedContentVisible,
        )
        val exactDeadline = deadline
        val clockSample = exactDeadline?.let { readStartupClock() }
        var publication: OrdinaryPublication.Active? = null
        var actions: TerminalActions? = null
        synchronized(sessionGate) {
            val sampledNanos = if (exactDeadline != null) {
                if (!lifecycle.isStartupDeadlineCurrent(exactDeadline)) return@synchronized
                checkNotNull(clockSample).getOrElse { cause ->
                    actions = offerTerminalAndPlanActionsLocked(
                        SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.InternalFailure, cause),
                    )
                    return@synchronized
                }
            } else {
                null
            }
            val snapshot = graph.metricsAttachment.readSnapshot()
            if (!candidate.acceptsReservationSnapshot(configuration, snapshot) ||
                !lifecycle.canAttemptActivePublication(isFirstActive)
            ) return@synchronized
            exactDeadline?.let(::startupDeadlineHandoffFailureLocked)?.let { failure ->
                actions = offerTerminalAndPlanActionsLocked(failure)
                return@synchronized
            }
            when (val reservation = lifecycle.reserveActive(isFirstActive, exactDeadline, sampledNanos)) {
                is SessionLifecycle.ActiveReservation.Reserved -> {
                    if (reservation.token.isFirstActive) detachStartupDeadlineTaskLocked()
                    val commit = configuration.commitActivePublication(candidate, reservation.token.isFirstActive)
                    publication = reserveActiveLocked(activeState, reservation, commit)
                }

                SessionLifecycle.ActiveReservation.ClockRegressed -> actions = offerTerminalAndPlanActionsLocked(
                    SessionLifecycle.TerminalDecision.Failed(
                        ScreenCaptureProblem.InternalFailure,
                        IllegalStateException("Elapsed realtime regressed before Active publication"),
                    ),
                )

                SessionLifecycle.ActiveReservation.DeadlineExpired -> actions = offerTerminalAndPlanActionsLocked(
                    SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.CaptureUnavailable, null),
                )

                SessionLifecycle.ActiveReservation.Stale -> Unit
            }
        }
        runTerminalActions(actions)
        val exactPublication = publication ?: return
        val publicationSettlement = publishOrdinary(exactPublication)
        publicationSettlement.startSettlement?.complete()
        if (!publicationSettlement.canContinueOrdinaryWork) return
        when (val diagnostic = exactPublication.commit.diagnostic) {
            SessionConfiguration.ActiveTargetDiagnostic.None -> Unit
            is SessionConfiguration.ActiveTargetDiagnostic.Selected -> emitDiagnostic("SurfaceTarget", "CapabilityCheck", null) {
                "Selected ${diagnostic.targetMode.name} target"
            }

            is SessionConfiguration.ActiveTargetDiagnostic.Changed -> emitDiagnostic("SurfaceTarget", "RuntimeModeChanged", null) {
                "Surface target changed from ${diagnostic.previous.name} to ${diagnostic.current.name}"
            }
        }
    }

    private fun publishActiveVisibilityIfNeeded() {
        val candidate = synchronized(sessionGate) { configuration.prepareActiveVisibility() } ?: return
        val state = ScreenCaptureState.Active.create(
            outputInfo = candidate.outputInfo,
            isCapturedContentVisible = candidate.isCapturedContentVisible,
        )
        var publication: OrdinaryPublication.State? = null
        synchronized(sessionGate) {
            if (!lifecycle.isOrdinaryAdmissionOpen || !candidate.isCurrent(configuration)) return@synchronized
            configuration.commitActiveVisibility(candidate)
            publication = reserveStateLocked(state)
        }
        publication?.let(::publishOrdinary)
    }

    private fun suspendForUnavailableMetrics() {
        val candidate = synchronized(sessionGate) {
            if (!lifecycle.isOrdinaryAdmissionOpen) return
            lifecycle.pauseProduction()
            configuration.prepareSuspension(ScreenCaptureProblem.CaptureUnavailable)
        } ?: return
        afterMetricsSuspensionPrepared?.invoke()
        val publication = synchronized(sessionGate) {
            if (!lifecycle.isOrdinaryAdmissionOpen || !candidate.isCurrent(configuration) ||
                !configuration.matchesAcceptedAndAdoptedRevision(candidate.revision)
            ) return
            production.suppressPacingWake()
            reservePausedStateLocked(candidate)
        }
        if (!publishOrdinary(publication).canContinueOrdinaryWork) return
        invalidateSinkInputContinuity()
    }

    private fun publishPausedVisibilityIfNeeded() {
        val candidate = synchronized(sessionGate) { configuration.preparePausedVisibility() } ?: return
        val publication = synchronized(sessionGate) {
            if (!lifecycle.isOrdinaryAdmissionOpen || !candidate.isCurrent(configuration)) return
            reservePausedStateLocked(candidate)
        }
        publishOrdinary(publication)
    }

    private fun reservePausedStateLocked(candidate: SessionConfiguration.PausedPublication): OrdinaryPublication.State {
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
        configuration.commitPausedPublication(candidate)
        return reserveStateLocked(state)
    }

    private fun reserveStateLocked(state: ScreenCaptureState): OrdinaryPublication.State {
        check(Thread.holdsLock(sessionGate))
        check(ordinaryPublicationReservation == null)
        return OrdinaryPublication.State(state).also { ordinaryPublicationReservation = it }
    }

    private fun reserveStatsLocked(stats: ScreenCaptureStats): OrdinaryPublication.Stats {
        check(Thread.holdsLock(sessionGate))
        check(ordinaryPublicationReservation == null)
        return OrdinaryPublication.Stats(stats).also { ordinaryPublicationReservation = it }
    }

    private fun reserveActiveLocked(
        state: ScreenCaptureState.Active,
        reservation: SessionLifecycle.ActiveReservation.Reserved,
        commit: SessionConfiguration.ActivePublicationCommit,
    ): OrdinaryPublication.Active {
        check(Thread.holdsLock(sessionGate))
        check(ordinaryPublicationReservation == null)
        return OrdinaryPublication.Active(state, reservation, commit).also { ordinaryPublicationReservation = it }
    }

    private fun publishOrdinary(publication: OrdinaryPublication): OrdinaryPublicationSettlement {
        // Off-gate Flow assignment can run collectors inline. The exact reservation defers immediate wakes and
        // terminal claim through assignment. Active settlement revalidates configuration and Metrics before reopening
        // production.
        try {
            when (publication) {
                is OrdinaryPublication.State -> observations.publishState(publication.value)
                is OrdinaryPublication.Active -> observations.publishState(publication.value)
                is OrdinaryPublication.Stats -> observations.publishStats(publication.value)
            }
        } catch (failure: Exception) {
            val beforeControlTransfer = synchronized(sessionGate) {
                check(ordinaryPublicationReservation === publication)
                ordinaryPublicationReservation = null
                if (installedGraph != null) return@synchronized false
                offerTerminalLocked(SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.InternalFailure, failure))
                true
            }
            if (!beforeControlTransfer) throw failure
            tryClaimAndPublishTerminal()
            return OrdinaryPublicationSettlement(canContinueOrdinaryWork = false, startSettlement = null)
        } catch (failure: Throwable) {
            synchronized(sessionGate) {
                if (ordinaryPublicationReservation === publication) ordinaryPublicationReservation = null
            }
            throw failure
        }

        var terminalPending = false
        var startSettlement: SessionLifecycle.StartSettlement? = null
        val canContinue = synchronized(sessionGate) {
            check(ordinaryPublicationReservation === publication)
            ordinaryPublicationReservation = null
            val ordinaryAdmissionOpen = lifecycle.isOrdinaryAdmissionOpen
            var mayContinueOrdinaryWork = ordinaryAdmissionOpen
            if (publication is OrdinaryPublication.Active) {
                val snapshot = graph.metricsAttachment.readSnapshot()
                val canResumeProduction = ordinaryAdmissionOpen && !controlWorkPending &&
                        publication.commit.isCurrent(configuration, snapshot)
                mayContinueOrdinaryWork = canResumeProduction
                startSettlement = lifecycle.settleActive(publication.reservation.token, canResumeProduction)
                configuration.settleActivePublication(canResumeProduction)
                if (ordinaryAdmissionOpen && !canResumeProduction) controlWorkPending = true
            }
            terminalPending = lifecycle.hasPendingTerminalDecision
            mayContinueOrdinaryWork && !terminalPending
        }
        if (terminalPending) tryClaimAndPublishTerminal()
        return OrdinaryPublicationSettlement(canContinue, startSettlement)
    }

    private fun emitDiagnostic(source: String, eventName: String, cause: Throwable?, message: () -> String) {
        try {
            observations.tryPublishDiagnostic(SessionFlowPublisher.DiagnosticRequest(source, eventName, message(), cause))
        } catch (_: Exception) {
        }
    }

    private fun invalidateSinkInputContinuity(onlyIfIntact: Boolean = false) {
        val change = synchronized(sessionGate) {
            if (!lifecycle.isOrdinaryAdmissionOpen || (onlyIfIntact && !sinkImageContinuityIntact)) return
            sinkRevision = null
            sinkImageContinuityIntact = false
            CaptureInputChange.Paused(imageContinuityLost = true, frameRateChanged = false)
        }
        sink.notifyCaptureInputChanged(change)
    }

    private fun updateSinkCaptureInput() {
        val change = synchronized(sessionGate) {
            if (!lifecycle.isOrdinaryAdmissionOpen) return
            val active = lifecycle.canRunProduction(activeConfirmed = configuration.allowsProduction, revisionCurrent = configuration.hasProductionReadiness)
            if (!active) {
                if (sinkRevision == null) return
                sinkRevision = null
                return@synchronized CaptureInputChange.Paused(imageContinuityLost = false, frameRateChanged = false)
            }
            // Adoption and readiness loss clear the old revision before production can resume.
            if (sinkRevision != null) return
            val readiness = checkNotNull(configuration.prepareProductionReadiness())
            val next = sink.newRevision(readiness.revision, readiness.plan.outputInfo)
            sinkRevision = next
            sinkImageContinuityIntact = true
            CaptureInputChange.Active(next)
        }
        sink.notifyCaptureInputChanged(change)
    }

    internal fun sinkRevisionStatusLocked(configRevision: Long, revision: CaptureRevision): CaptureRevision.Status =
        when {
            !configuration.matchesAcceptedAndAdoptedRevision(configRevision) -> CaptureRevision.Status.Obsolete
            !lifecycle.isOrdinaryAdmissionOpen -> CaptureRevision.Status.Closed
            sinkRevision !== revision || !configuration.allowsProduction -> CaptureRevision.Status.Obsolete
            else -> CaptureRevision.Status.Active
        }

    internal fun offerLayoutFailure(preparationId: PreparationId, cause: Exception) {
        val actions = synchronized(sessionGate) {
            if (!lifecycle.isOrdinaryAdmissionOpen || !sink.isPreparationLiveLocked(preparationId)) return
            offerTerminalAndPlanActionsLocked(SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.InternalFailure, cause))
        }
        runTerminalActions(actions)
    }

    private fun canStartProductionLocked(readiness: SessionConfiguration.ProductionReadiness): Boolean =
        lifecycle.canRunProduction(activeConfirmed = configuration.allowsProduction, revisionCurrent = readiness.isCurrent(configuration))

    private fun hasSourceAndProductionSlotLocked(): Boolean =
        graph.captureLink.hasSourceOpportunityLocked() && !production.hasTrackedFrame && frameSlot.isFreeLocked

    private fun startFreshProduction() {
        val readiness = synchronized(sessionGate) {
            if (!hasSourceAndProductionSlotLocked()) return
            configuration.prepareProductionReadiness()
        } ?: return
        val nowNanos = try {
            elapsedRealtimeClock.nowNanos()
        } catch (failure: Exception) {
            offerFailure(ScreenCaptureProblem.InternalFailure, failure)
            return
        }
        val pacing: FrameProduction.FreshGrantDecision
        // Keep the lender and record local. A sink can retain the submission long after handback.
        lateinit var lender: () -> BorrowResult
        lateinit var record: FrameRecord
        val reservation = synchronized(sessionGate) {
            if (!canStartProductionLocked(readiness) || !hasSourceAndProductionSlotLocked()) return
            pacing = production.prepareFreshGrant(readiness.parameters.frameRate, nowNanos)
            if (pacing !is FrameProduction.FreshGrantDecision.Grant) return@synchronized null
            lender = sink.lenderLocked(readiness.preparationId)
            record = production.allocateRecord(readiness.revision, checkNotNull(sinkRevision))
            frameSlot.reserveBorrowLocked(record, readiness.preparationId, pacing.grantNanos)
        }
        when (pacing) {
            FrameProduction.FreshGrantDecision.InvalidEvidence ->
                return offerFailure(ScreenCaptureProblem.InternalFailure, IllegalStateException("Invalid fresh cadence evidence"))

            is FrameProduction.FreshGrantDecision.Deferred -> return armPacingWake(pacing.targetNanos, readiness.revision)
            is FrameProduction.FreshGrantDecision.Grant -> Unit
        }
        val request = checkNotNull(reservation)
        val borrowResult = try {
            lender()
        } catch (failure: Exception) {
            InputFailure(ScreenCaptureProblem.InternalFailure, failure)
        }
        val borrowResultRecorded = synchronized(sessionGate) { frameSlot.recordBorrowResultLocked(request, borrowResult) }
        if (!borrowResultRecorded) {
            offerFailure(ScreenCaptureProblem.InternalFailure, IllegalStateException("Sink loan identity mismatch"))
            return
        }
        val loan = when (borrowResult) {
            is RgbaLoan -> borrowResult
            BorrowResult.Busy -> return
            is InputFailure -> {
                offerCurrentProductionFailure(readiness, borrowResult.problem, borrowResult.cause)
                return
            }
        }
        var constructionFailure: Exception? = null
        val read = synchronized(sessionGate) {
            if (!canStartProductionLocked(readiness)) return@synchronized null
            try {
                production.createUninstalledRead(
                    record = record,
                    loan = loan,
                    layout = readiness.plan.rgbaLayout,
                    readReturnCallback = readReturnCallback,
                )
            } catch (failure: Exception) {
                constructionFailure = failure
                null
            }
        }
        if (read == null) {
            discardLoanBeforeInstallation(readiness, record, loan, null, constructionFailure)
            return
        }
        installAndSubmitRead(readiness, read, pacing)
    }

    private fun installAndSubmitRead(
        readiness: SessionConfiguration.ProductionReadiness,
        read: CaptureReadBridge,
        grant: FrameProduction.FreshGrantDecision.Grant,
    ) {
        val request = synchronized(sessionGate) {
            if (!canStartProductionLocked(readiness) || !grant.isCurrent(production)) return@synchronized null
            val installed = graph.captureLink.installReadLocked(read) ?: return@synchronized null
            production.commitFreshRead(read, grant)
            installed
        }
        if (request == null) {
            discardLoanBeforeInstallation(readiness, read.record, read.loan, read)
            return
        }
        val rejection = graph.captureLink.submitRead(request) as? CapturePostResult.Rejected ?: return
        settleRejectedRead(read, rejection)
    }

    private fun settleRejectedRead(read: CaptureReadBridge, rejection: CapturePostResult.Rejected) {
        val failure = SessionLifecycle.TerminalDecision.Failed(
            ScreenCaptureProblem.InternalFailure,
            rejection.cause ?: IllegalStateException("Capture Read dispatch was rejected"),
        )
        val (request, actions) = synchronized(sessionGate) {
            val exactRequest = graph.captureLink.recordReadDispatchRejectionLocked(read)
            if (exactRequest == null && !graph.captureLink.claimDetachedReadRejectionLocked(read)) return
            val actions = if (exactRequest != null && lifecycle.isOrdinaryAdmissionOpen) {
                offerTerminalAndPlanActionsLocked(failure)
            } else {
                null
            }
            exactRequest to actions
        }

        var handback: HandbackOutcome? = null
        try {
            handback = discardLoan(read.record, read.loan)
        } finally {
            if (request != null) synchronized(sessionGate) {
                // Capture proved non-entry. Drop its exact bookkeeping even if the sink retains an unresolved loan.
                val productionCleared = production.clearProduction(read, read.record) === read.record
                val requestCleared = graph.captureLink.clearRejectedReadLocked(request)
                val outcome = handback
                check(outcome == null || (productionCleared && requestCleared))
            }
        }
        if (request == null) sink.dispatchCloseIfReady()
        if (handback !is HandbackOutcome.CorrelationMismatch) rejection.acknowledgeSettlement()
        runTerminalActions(actions)
    }

    private fun discardLoanBeforeInstallation(
        readiness: SessionConfiguration.ProductionReadiness,
        record: FrameRecord,
        loan: RgbaLoan,
        read: CaptureReadBridge?,
        constructionFailure: Exception? = null,
    ) {
        val outcome = discardLoan(record, loan)
        val actions = synchronized(sessionGate) {
            if (read != null && (outcome is HandbackOutcome.Returned ||
                        (outcome is HandbackOutcome.CorrelationMismatch && outcome.returnedNormally))
            ) {
                production.clearUninstalledRead(read)
            }
            val canProduce = canStartProductionLocked(readiness)
            if (!lifecycle.isOrdinaryAdmissionOpen) return@synchronized null
            val handbackFailure = when (outcome) {
                is HandbackOutcome.Returned -> if (canProduce) handbackFailureOrNull(outcome) else null
                is HandbackOutcome.Threw, is HandbackOutcome.CorrelationMismatch -> handbackFailureOrNull(outcome)
            }
            val decision = when {
                handbackFailure != null -> SessionLifecycle.TerminalDecision.Failed(handbackFailure.problem, handbackFailure.cause)
                canProduce && constructionFailure != null -> SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.InternalFailure, constructionFailure)
                else -> return@synchronized null
            }
            offerTerminalAndPlanActionsLocked(decision)
        }
        runTerminalActions(actions)
    }

    private fun selectReturnedReadLocked(): ReturnedReadSelection? {
        val read = graph.captureLink.peekReturnedReadLocked() ?: return null
        val request = frameSlot.requestForLoanLocked(read.record, read.loan)
        if (!graph.captureLink.matchesReturnedReadLocked(read) || !production.matchesInstalledRead(read) || request == null) {
            graph.captureLink.quarantineReturnedReadLocked(read)
            quarantinedRead = QuarantinedRead(read, production.quarantineRead(), frameSlot.quarantineProductionLocked())
            val failure = IllegalStateException("Capture Read and sink loan correlation mismatch")
            return ReturnedReadSelection.Quarantined(
                offerTerminalAndPlanActionsLocked(SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.InternalFailure, failure)),
            )
        }

        check(graph.captureLink.takeReturnedReadLocked() === read)
        val result = read.requireClaimedResultLocked()
        val activeConfirmed = configuration.allowsProduction
        val revisionCurrent = configuration.matchesAcceptedAndAdoptedRevision(read.record.configRevision)
        // Admission closure alone does not make a selected fill stale.
        val configurationCurrentAtSelection = activeConfirmed && revisionCurrent
        val submit = result is CaptureReadResult.Filled && lifecycle.canRunProduction(activeConfirmed, revisionCurrent)
        frameSlot.beginHandbackLocked(request, submit = submit)
        when (result) {
            is CaptureReadResult.Filled -> {
                production.recordReadback(result.readbackDurationNanos)
                if (!configurationCurrentAtSelection) production.recordStaleInputDrop()
            }

            is CaptureReadResult.Failed -> production.recordFailedInputDrop()
            CaptureReadResult.CutoffInert -> Unit
        }
        if (submit) {
            production.clearReadKeepingRecord(read, read.record)
        } else {
            production.clearProduction(read, read.record)
        }
        return ReturnedReadSelection.Selected(read, result, configurationCurrentAtSelection, request)
    }

    private fun consumeRead(selection: ReturnedReadSelection.Selected) {
        val (read, result, configurationCurrentAtSelection, request) = selection
        val outcome = executeInputHandback(request) {
            if (request.isSubmitReserved) read.loan.submit(request) else read.loan.discard()
        }
        val actions = synchronized(sessionGate) {
            val isStillEligible = configurationCurrentAtSelection && lifecycle.canRunProduction(
                activeConfirmed = configuration.allowsProduction,
                revisionCurrent = configuration.matchesAcceptedAndAdoptedRevision(read.record.configRevision),
            )
            val settlement = (outcome as? HandbackOutcome.Returned)?.settlement
            val admission = settlement?.let {
                frameSlot.recordHandbackReturnLocked(read.record, read.loan, it)
            }
            val failure = when (admission) {
                SinkFrameSlot.HandbackAdmission.CallbackWithoutDeferral -> SessionLifecycle.HandbackFailure(
                    ScreenCaptureProblem.InternalFailure,
                    (settlement as? InputFailure)?.cause ?: IllegalStateException("Sink callback without transferred loan"),
                )

                SinkFrameSlot.HandbackAdmission.Mismatch -> SessionLifecycle.HandbackFailure(
                    ScreenCaptureProblem.InternalFailure,
                    IllegalStateException("Sink settlement return identity mismatch"),
                )

                else -> handbackFailureOrNull(outcome)
            }
            if (failure != null && result !is CaptureReadResult.Failed) production.recordFailedInputDrop()
            if (settlement !== Handback.Deferred || admission == SinkFrameSlot.HandbackAdmission.Mismatch) {
                production.clearProduction(null, read.record)
            }
            val admissionOpen = lifecycle.isOrdinaryAdmissionOpen
            val decision = when {
                result is CaptureReadResult.Failed && (isStillEligible || result.scope == CaptureFailureScope.OwnerInvalidated) ->
                    SessionLifecycle.TerminalDecision.Failed(result.problem, result.cause)

                failure != null && (isStillEligible || (admissionOpen &&
                        (outcome is HandbackOutcome.Threw || admission == SinkFrameSlot.HandbackAdmission.CallbackWithoutDeferral))) ->
                    SessionLifecycle.TerminalDecision.Failed(failure.problem, failure.cause)

                admissionOpen && admission == SinkFrameSlot.HandbackAdmission.DuplicateCallback ->
                    SessionLifecycle.TerminalDecision.Failed(
                        ScreenCaptureProblem.InternalFailure,
                        IllegalStateException("Sink production return correlation mismatch"),
                    )

                else -> null
            }
            decision?.let(::offerTerminalAndPlanActionsLocked)
        }
        runTerminalActions(actions)
    }

    private inline fun executeInputHandback(
        request: SinkCallbacks.ProductionRequest,
        handback: () -> Handback,
    ): HandbackOutcome {
        var returnedNormally = false
        try {
            val outcome = HandbackOutcome.Returned(handback())
            returnedNormally = true
            return outcome
        } catch (failure: Exception) {
            return HandbackOutcome.Threw(failure)
        } finally {
            if (!returnedNormally) synchronized(sessionGate) { frameSlot.markHandbackUnresolvedLocked(request) }
        }
    }

    private fun discardLoan(record: FrameRecord, loan: RgbaLoan): HandbackOutcome {
        val request = synchronized(sessionGate) {
            frameSlot.tryBeginHandbackLocked(record, loan, submit = false)
        } ?: return HandbackOutcome.CorrelationMismatch(IllegalStateException("Sink loan settlement identity mismatch"), returnedNormally = false)

        val outcome = executeInputHandback(request) { loan.discard() }
        if (outcome !is HandbackOutcome.Returned) return outcome
        val admission = synchronized(sessionGate) {
            frameSlot.recordHandbackReturnLocked(record, loan, outcome.settlement)
        }
        return if (admission == SinkFrameSlot.HandbackAdmission.Recorded) {
            outcome
        } else {
            HandbackOutcome.CorrelationMismatch(IllegalStateException("Sink settlement return identity mismatch"), returnedNormally = true)
        }
    }

    private fun handbackFailureOrNull(outcome: HandbackOutcome): SessionLifecycle.HandbackFailure? = when (outcome) {
        is HandbackOutcome.Returned -> (outcome.settlement as? InputFailure)?.let {
            SessionLifecycle.HandbackFailure(it.problem, it.cause)
        }

        is HandbackOutcome.Threw -> SessionLifecycle.HandbackFailure(ScreenCaptureProblem.InternalFailure, outcome.failure)
        is HandbackOutcome.CorrelationMismatch -> SessionLifecycle.HandbackFailure(ScreenCaptureProblem.InternalFailure, outcome.failure)
    }

    private fun consumeDeferredHandback(fact: SinkFrameSlot.CompletionFact) {
        val record = fact.record
        when (val result = fact.result) {
            Handback.Done -> synchronized(sessionGate) { production.clearProduction(null, record) }

            null -> {
                // Layout invalidation applies even when the completed frame is obsolete.
                var publication: OrdinaryPublication.State? = null
                synchronized(sessionGate) {
                    production.clearProduction(null, record)
                    if (!lifecycle.isOrdinaryAdmissionOpen) return
                    sink.invalidateReadinessLocked(fact.preparationId)
                    val invalidatesActivePlan = configuration.invalidateSinkReadiness(fact.preparationId)
                    if (invalidatesActivePlan) {
                        lifecycle.pauseProduction()
                        production.suppressPacingWake()
                        val paused = checkNotNull(configuration.prepareReconfiguration())
                        publication = reservePausedStateLocked(paused)
                    }
                }
                publication?.let {
                    if (!publishOrdinary(it).canContinueOrdinaryWork) return
                }
                invalidateSinkInputContinuity()
            }

            is InputFailure -> {
                var actions: TerminalActions? = null
                synchronized(sessionGate) {
                    val isCurrent = lifecycle.canRunProduction(
                        activeConfirmed = configuration.allowsProduction,
                        revisionCurrent = configuration.matchesAcceptedAndAdoptedRevision(record.configRevision),
                    ) && production.currentRecordMatches(record)
                    production.clearProduction(null, record)
                    if (isCurrent) {
                        actions = offerTerminalAndPlanActionsLocked(
                            SessionLifecycle.TerminalDecision.Failed(result.problem, result.cause),
                        )
                    }
                }
                runTerminalActions(actions)
            }
        }
    }

    private fun armPacingWake(targetNanos: Long, revision: Long) {
        synchronized(sessionGate) {
            if (!lifecycle.isOrdinaryAdmissionOpen || !configuration.matchesAcceptedAndAdoptedRevision(revision)) return
            production.armPacingWake(targetNanos, revision)
        }
        syncPacingWakeTask()
    }

    private fun enterPacingWake() {
        val isCurrent = synchronized(sessionGate) {
            val wake = pacingWakePostReservation
            pacingWakePostReservation = null
            wake != null && production.clearPacingWake(wake) && lifecycle.isOrdinaryAdmissionOpen &&
                    configuration.matchesAcceptedAndAdoptedRevision(wake.configRevision)
        }
        if (isCurrent) requestControlTurn()
    }

    /**
     * Revalidates the post reservation and logical wake after sampling the clock, then posts the delay rounded up
     * to milliseconds. Runs on Control, so the callback cannot enter before this turn ends.
     */
    private fun syncPacingWakeTask() {
        var removeExisting = false
        var wakeToPost: FrameProduction.PacingWake? = null
        synchronized(sessionGate) {
            val logicalWake = if (lifecycle.isOrdinaryAdmissionOpen) {
                production.currentPacingWake()
            } else {
                production.suppressPacingWake()
                null
            }
            val reservedWake = pacingWakePostReservation
            if (reservedWake !== logicalWake) {
                pacingWakePostReservation = logicalWake
                removeExisting = reservedWake != null
                wakeToPost = logicalWake
            }
        }
        val lane = graph.controlLane
        if (removeExisting) lane.removeCallbacks(pacingWakeTask)
        val wake = wakeToPost ?: return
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
            lane.postDelayed(pacingWakeTask, nanosToCeilingMillis(remainingNanos))
        } catch (failure: Exception) {
            settlePacingSchedulingFailure(wake, failure)
            return
        }
        if (!accepted) {
            settlePacingSchedulingFailure(wake, IllegalStateException("Delayed Control pacing wake was rejected"))
        }
    }

    private fun settlePacingSchedulingFailure(wake: FrameProduction.PacingWake, failure: Exception) {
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
                if (!lifecycle.canRunProduction(activeConfirmed = configuration.allowsProduction, revisionCurrent = true)) return
                production.prepareStatsPublication(nowNanos)
            }
        } catch (failure: Exception) {
            offerFailure(ScreenCaptureProblem.InternalFailure, failure)
            return
        } ?: return
        var publication: OrdinaryPublication.Stats? = null
        synchronized(sessionGate) {
            if (!lifecycle.canRunProduction(activeConfirmed = configuration.allowsProduction, revisionCurrent = true) || !candidate.isCurrent(production)) {
                return@synchronized
            }
            production.commitStatsPublication(candidate)
            publication = reserveStatsLocked(candidate.stats)
        }
        publication?.let(::publishOrdinary)
    }

    private fun handlePendingTerminal(): Boolean {
        val pending = synchronized(sessionGate) {
            if (lifecycle.isOrdinaryAdmissionOpen) return false
            lifecycle.hasPendingTerminalDecision
        }
        if (pending) tryClaimAndPublishTerminal()
        return true
    }

    private fun tryClaimAndPublishTerminal() {
        if (synchronized(sessionGate) { lifecycle.isTerminalClaimed || ordinaryPublicationReservation != null }) return
        // Defer terminal claim while cutoff is in progress. A caught cutoff Exception does not authorize physical close.
        if (!sink.tryFinishCutoffAttempt()) return

        val terminalPublication = try {
            claimTerminalPublication()
        } catch (failure: Exception) {
            synchronized(sessionGate) {
                if (controlTurnInProgress) terminalClaimFailure = failure
            }
            throw failure
        }
        if (terminalPublication == null) {
            if (synchronized(sessionGate) { controlWorkPending }) requestControlTurn()
            return
        }
        publishTerminal(terminalPublication)
    }

    private fun claimTerminalPublication(): TerminalPublication? {
        while (true) {
            var readSelection: ReturnedReadSelection? = null
            val terminalPublication = synchronized(sessionGate) {
                if (lifecycle.isTerminalClaimed) return@synchronized null
                if (ordinaryPublicationReservation != null) return@synchronized null
                val sessionGraph = installedGraph
                if (sessionGraph != null) {
                    selectReturnedReadLocked()?.let {
                        readSelection = it
                        return@synchronized null
                    }
                }

                val lifecyclePreparation = lifecycle.prepareTerminal() ?: return@synchronized null
                val configurationEvidence = configuration.prepareTerminalEvidence()
                val quarantine = quarantinedRead
                val productionSnapshot = production.prepareTerminal(quarantine?.production)
                val candidate = TerminalPublication(
                    lifecycle = lifecyclePreparation,
                    production = productionSnapshot,
                    state = terminalState(lifecyclePreparation.decision, configurationEvidence),
                    retiringBootstrap = if (sessionGraph == null) checkNotNull(bootstrap) else null,
                )

                if (!lifecycle.isTerminalPreparationCurrent(candidate.lifecycle) ||
                    !configurationEvidence.belongsTo(configuration) ||
                    !candidate.production.isCurrent(production)
                ) return@synchronized null
                val readToDetach = candidate.production.installedRead.takeIf { quarantine == null }
                if (sessionGraph != null) {
                    check(sessionGraph.captureLink.canFreezeTerminalLocked(readToDetach, quarantine?.bridge))
                }
                check(frameSlot.canFreezeTerminalLocked(readToDetach?.record, readToDetach?.loan, quarantine?.slot))

                // Detach the exact outstanding read. Quarantined evidence and physical loans survive freeze.
                sessionGraph?.captureLink?.commitTerminalFreezeLocked(readToDetach)
                sink.freezeTerminalLocked(configuration.settledRevision)
                production.commitTerminal(candidate.production)
                configuration.invalidateActiveConfiguration()
                sinkRevision = null
                pacingWakePostReservation = null
                lifecycle.commitTerminal(candidate.lifecycle)
                bootstrap = null
                candidate
            }
            when (val read = readSelection) {
                is ReturnedReadSelection.Selected -> consumeRead(read)
                is ReturnedReadSelection.Quarantined -> runTerminalActions(read.actions)
                null -> return terminalPublication
            }
        }
    }

    private fun publishTerminal(terminalPublication: TerminalPublication) {
        val assignmentFailure = observations.publishTerminal(
            finalStats = terminalPublication.production.finalStats,
            terminalState = terminalPublication.state,
        ) {
            terminalDiagnostic(terminalPublication.lifecycle.decision)
        }
        // The claim fixes startup independently of publication. A wake failure reserved before claim still
        // wins even if the rejecting thread has not notified waiters yet.
        terminalPublication.lifecycle.startSettlement?.complete()
        val receipt = synchronized(sessionGate) { terminalControlWakeFailure } ?: if (assignmentFailure != null) {
            val cause = ScreenCaptureException.create(ScreenCaptureProblem.InternalFailure, assignmentFailure)
            TerminalReceipt.Failed(terminalPublication.state, cause)
        } else {
            TerminalReceipt.Published(terminalPublication.state)
        }
        completeTerminalPublication(receipt)

        fun attemptRetirement(action: () -> Unit) {
            try {
                action()
            } catch (_: Exception) {
                // Each owner retains its own release obligations. Continue the independent retirement requests.
            }
        }

        val retiringBootstrap = terminalPublication.retiringBootstrap
        if (retiringBootstrap != null) {
            attemptRetirement { retiringBootstrap.requestRetirement() }
        } else {
            val sessionGraph = graph
            attemptRetirement { sessionGraph.captureLink.requestRetirement() }
            attemptRetirement { sessionGraph.controlLane.removeCallbacks(pacingWakeTask) }
            attemptRetirement { sessionGraph.metricsAttachment.retire() }
        }
        attemptRetirement { sink.requestRetirement() }
        installedGraph?.controlLane?.let { lane -> attemptRetirement { lane.requestQuit() } }
    }

    private fun completeTerminalPublication(receipt: TerminalReceipt) {
        try {
            terminalPublicationCompletion.complete(receipt)
        } catch (failure: Exception) {
            if (!terminalPublicationCompletion.isCompleted) throw failure
        }
    }

    private fun terminalState(
        decision: SessionLifecycle.TerminalDecision,
        evidence: SessionConfiguration.TerminalEvidence,
    ): ScreenCaptureState.Terminal = when (decision) {
        SessionLifecycle.TerminalDecision.Requested ->
            ScreenCaptureState.Stopped.create(ScreenCaptureStopReason.Requested, evidence.requestedParameters, evidence.lastOutputInfo)

        SessionLifecycle.TerminalDecision.ProjectionStopped ->
            ScreenCaptureState.Stopped.create(ScreenCaptureStopReason.ProjectionStopped, evidence.requestedParameters, evidence.lastOutputInfo)

        is SessionLifecycle.TerminalDecision.Failed ->
            ScreenCaptureState.Failed.create(decision.problem, evidence.requestedParameters, evidence.lastOutputInfo)
    }

    private fun terminalDiagnostic(decision: SessionLifecycle.TerminalDecision): SessionFlowPublisher.DiagnosticRequest? = when (decision) {
        SessionLifecycle.TerminalDecision.Requested, SessionLifecycle.TerminalDecision.ProjectionStopped -> null
        is SessionLifecycle.TerminalDecision.Failed -> SessionFlowPublisher.DiagnosticRequest(
            source = "SessionCoordinator",
            eventName = "TerminalFailure",
            message = "Session failed: ${decision.problem.name}",
            cause = decision.cause,
        )
    }

    internal fun offerFailure(problem: ScreenCaptureProblem, cause: Throwable?) =
        offerTerminal(SessionLifecycle.TerminalDecision.Failed(problem, cause))

    private fun offerCurrentProductionFailure(readiness: SessionConfiguration.ProductionReadiness, problem: ScreenCaptureProblem, cause: Throwable?) {
        val actions = synchronized(sessionGate) {
            if (!canStartProductionLocked(readiness)) return@synchronized null
            offerTerminalAndPlanActionsLocked(SessionLifecycle.TerminalDecision.Failed(problem, cause))
        }
        runTerminalActions(actions)
    }

    private fun offerTerminalLocked(decision: SessionLifecycle.TerminalDecision): Boolean {
        val offer = (lifecycle.offerTerminal(decision) as? SessionLifecycle.TerminalOffer.Accepted) ?: return false
        if (offer.closesOrdinaryAdmission) {
            detachStartupDeadlineTaskLocked()
            startupDeadlineHandoffFailure = null
            sink.closeAdmissionLocked()
            if (installedGraph == null) bootstrapOwnership.fenceFirstControlTransfer()
        }
        return true
    }

    private fun offerTerminalAndPlanActionsLocked(decision: SessionLifecycle.TerminalDecision): TerminalActions? {
        check(Thread.holdsLock(sessionGate))
        if (!offerTerminalLocked(decision)) return null
        if (installedGraph == null) return TerminalActions(wake = null, tryPublishBeforeControlTransfer = true)
        controlWorkPending = true
        return TerminalActions(wake = reserveImmediateControlWakeLocked(), tryPublishBeforeControlTransfer = false)
    }

    private fun runTerminalActions(actions: TerminalActions?) {
        if (actions == null) return
        postControlWake(actions.wake)
        if (actions.tryPublishBeforeControlTransfer) tryClaimAndPublishTerminal()
    }

    private fun offerTerminal(decision: SessionLifecycle.TerminalDecision) {
        val actions = synchronized(sessionGate) {
            val offered = offerTerminalAndPlanActionsLocked(decision)
            if (offered != null) return@synchronized offered
            if (decision === SessionLifecycle.TerminalDecision.Requested && installedGraph == null && lifecycle.hasPendingTerminalDecision) {
                TerminalActions(wake = null, tryPublishBeforeControlTransfer = true)
            } else {
                null
            }
        }
        runTerminalActions(actions)
    }

    private companion object {
        private const val STARTUP_WINDOW_NANOS: Long = 10L * NANOS_PER_SECOND
    }
}
