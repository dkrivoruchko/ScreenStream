package io.screenstream.capture.internal.session.lifecycle

import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureProblem
import kotlinx.coroutines.CompletableDeferred

/**
 * Exclusive semantic owner of start admission, startup eligibility, pause state, terminal priority, and start
 * settlement for one session.
 *
 * The coordinator serializes access. The first `Active` reservation consumes the startup deadline and enters
 * Running before public assignment. If revalidation of the exact publication token leaves production paused,
 * start can remain pending until a usable Active settlement or terminal claim, with the deadline consumed.
 *
 * A terminal contender closes ordinary admission. Claim fixes the chosen outcome and issues a start
 * settlement only if none has already been issued. Completing the shared start result happens outside
 * the gates.
 */
internal class SessionLifecycle {
    internal sealed interface StartupCheck {
        data object WithinWindow : StartupCheck
        data object Stale : StartupCheck
        data object ClockRegressed : StartupCheck
        data object DeadlineExpired : StartupCheck
    }

    internal sealed interface ActiveReservation {
        class Reserved(internal val token: ActivePublicationToken) : ActiveReservation
        data object Stale : ActiveReservation
        data object ClockRegressed : ActiveReservation
        data object DeadlineExpired : ActiveReservation
    }

    internal sealed interface TerminalOffer {
        class Accepted(internal val closesOrdinaryAdmission: Boolean) : TerminalOffer
        data object Rejected : TerminalOffer
    }

    internal class TerminalPreparation(internal val decision: TerminalDecision, internal val startSettlement: StartSettlement?)

    internal sealed interface TerminalDecision {
        data object Requested : TerminalDecision
        data object ProjectionStopped : TerminalDecision
        class Failed(internal val problem: ScreenCaptureProblem, internal val cause: Throwable?) : TerminalDecision
    }

    /** Exact startup check identity. Both fields use elapsed-realtime nanoseconds. */
    internal class StartupDeadline(internal val preAdmissionSampleNanos: Long, internal val deadlineNanos: Long)

    internal class ActivePublicationToken(
        internal val isFirstActive: Boolean,
        internal val startSettlement: StartSettlement?,
    )

    internal class StartWaiter(private val completion: CompletableDeferred<StartOutcome>) {
        internal suspend fun awaitCompletion(): StartOutcome = completion.await()
    }

    internal sealed interface StartOutcome {
        data object Succeeded : StartOutcome
        data object Stopped : StartOutcome
        class Failed(internal val failure: ScreenCaptureException) : StartOutcome
    }

    internal class StartSettlement private constructor(
        private val completion: CompletableDeferred<StartOutcome>,
        private val outcome: Outcome,
    ) {
        private sealed interface Outcome {
            data object Succeeded : Outcome
            data object Stopped : Outcome
            class Failed(val failure: ScreenCaptureException) : Outcome
        }

        internal fun complete() {
            try {
                when (val selectedOutcome = outcome) {
                    Outcome.Succeeded -> completion.complete(StartOutcome.Succeeded)
                    Outcome.Stopped -> completion.complete(StartOutcome.Stopped)
                    is Outcome.Failed -> completion.complete(StartOutcome.Failed(selectedOutcome.failure))
                }
            } catch (_: Exception) {
            }
        }

        internal companion object {
            internal fun succeeded(completion: CompletableDeferred<StartOutcome>): StartSettlement = StartSettlement(completion, Outcome.Succeeded)

            internal fun fromTerminalDecision(completion: CompletableDeferred<StartOutcome>, decision: TerminalDecision): StartSettlement {
                val outcome = when (decision) {
                    TerminalDecision.Requested, TerminalDecision.ProjectionStopped -> Outcome.Stopped
                    is TerminalDecision.Failed -> Outcome.Failed(ScreenCaptureException.create(decision.problem, decision.cause))
                }
                return StartSettlement(completion, outcome)
            }
        }
    }

    private enum class Phase { NotStarted, Starting, Running, Terminal, }

    private enum class FirstActiveState { AwaitingFirstReservation, StartSuccessPending, StartSuccessIssued, }

    internal enum class BootstrapAcceptanceResult { Recorded, BothAccepted, Stale, }

    private val startCompletion = CompletableDeferred<StartOutcome>()
    internal val startWaiter: StartWaiter = StartWaiter(startCompletion)

    private var phase = Phase.NotStarted
    private var productionPaused = false
    private var firstActiveState = FirstActiveState.AwaitingFirstReservation
    private var startupDeadline: StartupDeadline? = null
    private var startupDeadlineExpired = false
    private var pendingActivePublicationToken: ActivePublicationToken? = null
    private var startSettlementIssued = false
    private var bootstrapDispatchAccepted = false
    private var firstControlPostAccepted = false

    private var terminalDecision: TerminalDecision? = null
    private var terminalClaimed = false

    internal fun acceptStart(preAdmissionSampleNanos: Long, deadlineNanos: Long): StartupDeadline {
        check((phase == Phase.NotStarted) && (terminalDecision == null)) { "ScreenCaptureSession can be started only once" }
        require(preAdmissionSampleNanos >= 0L)
        require(deadlineNanos > preAdmissionSampleNanos)
        return StartupDeadline(preAdmissionSampleNanos, deadlineNanos).also {
            startupDeadline = it
            phase = Phase.Starting
            productionPaused = true
            bootstrapDispatchAccepted = false
            firstControlPostAccepted = false
        }
    }

    internal val isFreshStartEligible: Boolean
        get() = (phase == Phase.NotStarted) && (terminalDecision == null)

    internal fun recordBootstrapDispatchAccepted(): BootstrapAcceptanceResult = recordBootstrapAcceptance(fromBootstrapDispatch = true)

    internal fun recordFirstControlPostAccepted(): BootstrapAcceptanceResult = recordBootstrapAcceptance(fromBootstrapDispatch = false)

    /**
     * True once the Bootstrap dispatch and first Control post have both returned acceptance.
     * Entry is tracked separately.
     */
    internal val bootstrapSubmissionsAccepted: Boolean
        get() = bootstrapDispatchAccepted && firstControlPostAccepted

    internal val startupDeadlineCandidate: StartupDeadline?
        get() = startupDeadline?.takeIf {
            (firstActiveState == FirstActiveState.AwaitingFirstReservation) && !startupDeadlineExpired
        }

    internal fun isStartupDeadlineCurrent(expected: StartupDeadline): Boolean =
        (startupDeadline === expected) && (phase == Phase.Starting) &&
                (firstActiveState == FirstActiveState.AwaitingFirstReservation) && !startupDeadlineExpired && (terminalDecision == null)

    internal fun checkStartupDeadline(expected: StartupDeadline, sampledNanos: Long): StartupCheck {
        if (!isStartupDeadlineCurrent(expected)) return StartupCheck.Stale
        if (sampledNanos < expected.preAdmissionSampleNanos) return StartupCheck.ClockRegressed
        if (sampledNanos < expected.deadlineNanos) return StartupCheck.WithinWindow
        startupDeadlineExpired = true
        return StartupCheck.DeadlineExpired
    }

    internal fun reserveActive(isFirstActive: Boolean, expectedDeadline: StartupDeadline?, sampledNanos: Long?): ActiveReservation {
        if (!activePublicationMayProceed(isFirstActive) || (pendingActivePublicationToken != null)) return ActiveReservation.Stale
        if (isFirstActive) {
            val deadline = expectedDeadline ?: return ActiveReservation.Stale
            val sampled = sampledNanos ?: return ActiveReservation.Stale
            when (checkStartupDeadline(deadline, sampled)) {
                StartupCheck.ClockRegressed -> return ActiveReservation.ClockRegressed
                StartupCheck.DeadlineExpired -> return ActiveReservation.DeadlineExpired
                StartupCheck.Stale -> return ActiveReservation.Stale
                StartupCheck.WithinWindow -> Unit
            }
            startupDeadline = null
        } else if ((phase != Phase.Running) || (firstActiveState == FirstActiveState.AwaitingFirstReservation)) {
            return ActiveReservation.Stale
        }
        val startSettlement = if (!startSettlementIssued && (isFirstActive || (firstActiveState == FirstActiveState.StartSuccessPending))) {
            StartSettlement.succeeded(startCompletion)
        } else {
            null
        }
        return ActiveReservation.Reserved(ActivePublicationToken(isFirstActive, startSettlement)).also {
            pendingActivePublicationToken = it.token
            if (isFirstActive) {
                phase = Phase.Running
                firstActiveState = FirstActiveState.StartSuccessPending
            }
        }
    }

    internal fun settleActive(expected: ActivePublicationToken, canResumeProduction: Boolean): StartSettlement? {
        check(pendingActivePublicationToken === expected)
        pendingActivePublicationToken = null
        check((phase == Phase.Running) && (firstActiveState != FirstActiveState.AwaitingFirstReservation))
        if (canResumeProduction && (firstActiveState == FirstActiveState.StartSuccessPending)) {
            firstActiveState = FirstActiveState.StartSuccessIssued
        }
        val startSettlement = if (canResumeProduction) expected.startSettlement else null
        if (startSettlement != null) {
            check(!startSettlementIssued)
            startSettlementIssued = true
        }
        productionPaused = !canResumeProduction
        return startSettlement
    }

    internal val awaitingFirstActiveReservation: Boolean
        get() = firstActiveState == FirstActiveState.AwaitingFirstReservation

    internal fun activePublicationMayProceed(isFirstActive: Boolean): Boolean {
        return !((terminalDecision != null) || terminalClaimed || !productionPaused) && if (isFirstActive) {
            (phase == Phase.Starting) && (firstActiveState == FirstActiveState.AwaitingFirstReservation) && bootstrapSubmissionsAccepted
        } else {
            (phase == Phase.Running) && (firstActiveState != FirstActiveState.AwaitingFirstReservation)
        }
    }

    internal val canUpdateParameters: Boolean
        get() = (phase == Phase.Running) && (terminalDecision == null)

    internal fun canRunProduction(sessionReady: Boolean, revisionCurrent: Boolean): Boolean =
        (phase != Phase.Terminal) && (terminalDecision == null) && !productionPaused && sessionReady && revisionCurrent

    internal fun pauseProduction() {
        productionPaused = true
    }

    internal fun offerTerminal(decision: TerminalDecision): TerminalOffer {
        if (terminalClaimed) return TerminalOffer.Rejected
        val closesOrdinaryAdmission = terminalDecision == null
        val accepted = when (terminalDecision) {
            null -> true
            is TerminalDecision.Failed -> when (decision) {
                is TerminalDecision.Failed -> false
                TerminalDecision.Requested,
                TerminalDecision.ProjectionStopped,
                    -> true
            }

            TerminalDecision.Requested -> when (decision) {
                TerminalDecision.ProjectionStopped -> true
                TerminalDecision.Requested,
                is TerminalDecision.Failed -> false
            }

            TerminalDecision.ProjectionStopped -> false
        }
        if (!accepted) return TerminalOffer.Rejected
        terminalDecision = decision
        productionPaused = true
        return TerminalOffer.Accepted(closesOrdinaryAdmission)
    }

    internal val isTerminalPending: Boolean
        get() = (terminalDecision != null) && !terminalClaimed

    internal val isOrdinaryAdmissionOpen: Boolean
        get() = terminalDecision == null

    internal fun prepareTerminal(): TerminalPreparation? {
        if (terminalClaimed) return null
        val decision = terminalDecision ?: return null
        val startSettlement = if (startSettlementIssued) {
            null
        } else {
            StartSettlement.fromTerminalDecision(startCompletion, decision)
        }
        return TerminalPreparation(decision, startSettlement)
    }

    internal fun isTerminalPreparationCurrent(expected: TerminalPreparation): Boolean =
        !terminalClaimed && (terminalDecision === expected.decision) && ((expected.startSettlement != null) == !startSettlementIssued)

    internal fun commitTerminal(expected: TerminalPreparation) {
        check(isTerminalPreparationCurrent(expected))
        if (expected.startSettlement != null) startSettlementIssued = true
        terminalClaimed = true
        phase = Phase.Terminal
        productionPaused = true
        startupDeadline = null
        pendingActivePublicationToken = null
    }

    internal val isTerminal: Boolean
        get() = phase == Phase.Terminal

    private fun recordBootstrapAcceptance(fromBootstrapDispatch: Boolean): BootstrapAcceptanceResult {
        if ((phase != Phase.Starting) || terminalClaimed || (terminalDecision != null)) return BootstrapAcceptanceResult.Stale
        if (fromBootstrapDispatch) {
            if (bootstrapDispatchAccepted) return BootstrapAcceptanceResult.Stale
            bootstrapDispatchAccepted = true
        } else {
            if (firstControlPostAccepted) return BootstrapAcceptanceResult.Stale
            firstControlPostAccepted = true
        }
        return if (bootstrapSubmissionsAccepted) BootstrapAcceptanceResult.BothAccepted else BootstrapAcceptanceResult.Recorded
    }
}
