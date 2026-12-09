package io.screenstream.capture.internal.session

import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureProblem
import kotlinx.coroutines.CompletableDeferred

/**
 * Decides start admission, startup eligibility, pause state, terminal priority and start settlement.
 *
 * Callers serialize access to mutable lifecycle state under the session gate. The first `Active` reservation
 * consumes the startup deadline and enters Running before public assignment. If revalidation of the exact
 * publication token leaves production paused, start can remain pending until a usable Active settlement or
 * terminal claim, with the deadline consumed.
 *
 * A terminal contender closes ordinary admission. Claim fixes the chosen outcome and issues a start
 * settlement only if none has already been issued. Completing the shared start result happens outside
 * the session gate.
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

    internal class HandbackFailure(internal val problem: ScreenCaptureProblem, internal val cause: Throwable?)

    internal sealed interface TerminalDecision {
        data object Requested : TerminalDecision
        data object ProjectionStopped : TerminalDecision
        class Failed(
            internal val problem: ScreenCaptureProblem,
            internal val cause: Throwable?,
            internal val retirementFailure: Throwable? = null,
        ) : TerminalDecision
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
        private val outcome: StartOutcome,
    ) {
        internal fun complete() {
            try {
                completion.complete(outcome)
            } catch (_: Exception) {
            }
        }

        internal companion object {
            internal fun succeeded(completion: CompletableDeferred<StartOutcome>): StartSettlement = StartSettlement(completion, StartOutcome.Succeeded)

            internal fun fromTerminalDecision(completion: CompletableDeferred<StartOutcome>, decision: TerminalDecision): StartSettlement {
                val outcome = when (decision) {
                    TerminalDecision.Requested, TerminalDecision.ProjectionStopped -> StartOutcome.Stopped
                    is TerminalDecision.Failed -> {
                        val failure = ScreenCaptureException.create(decision.problem, decision.cause)
                        decision.retirementFailure?.let { failure.addSuppressed(it) }
                        StartOutcome.Failed(failure)
                    }
                }
                return StartSettlement(completion, outcome)
            }
        }
    }

    private enum class Phase { NotStarted, Starting, Running, Terminal, }

    internal enum class BootstrapAcceptanceResult { Recorded, BothAccepted, Stale, }

    private val startCompletion = CompletableDeferred<StartOutcome>()
    internal val startWaiter: StartWaiter = StartWaiter(startCompletion)

    private var phase = Phase.NotStarted
    private var productionPaused = false
    private var startupDeadline: StartupDeadline? = null
    private var startupDeadlineExpired = false
    private var pendingActivePublicationToken: ActivePublicationToken? = null
    private var startSettlementIssued = false
    private var bootstrapDispatchAccepted = false
    private var firstControlPostAccepted = false

    private var terminalDecision: TerminalDecision? = null

    internal fun acceptStart(preAdmissionSampleNanos: Long, deadlineNanos: Long): StartupDeadline {
        check((phase == Phase.NotStarted) && (terminalDecision == null)) { "ScreenCaptureSession can be started only once" }
        require(preAdmissionSampleNanos >= 0L)
        require(deadlineNanos > preAdmissionSampleNanos)
        return StartupDeadline(preAdmissionSampleNanos, deadlineNanos).also {
            startupDeadline = it
            phase = Phase.Starting
            productionPaused = true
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

    internal val currentStartupDeadline: StartupDeadline?
        get() = startupDeadline?.takeIf(::isStartupDeadlineCurrent)

    internal fun isStartupDeadlineCurrent(expected: StartupDeadline): Boolean =
        (startupDeadline === expected) && (phase == Phase.Starting) && !startupDeadlineExpired && (terminalDecision == null)

    internal fun checkStartupDeadline(expected: StartupDeadline, sampledNanos: Long): StartupCheck {
        if (!isStartupDeadlineCurrent(expected)) return StartupCheck.Stale
        if (sampledNanos < expected.preAdmissionSampleNanos) return StartupCheck.ClockRegressed
        if (sampledNanos < expected.deadlineNanos) return StartupCheck.WithinWindow
        startupDeadlineExpired = true
        return StartupCheck.DeadlineExpired
    }

    internal fun reserveActive(isFirstActive: Boolean, expectedDeadline: StartupDeadline?, sampledNanos: Long?): ActiveReservation {
        if (!canAttemptActivePublication(isFirstActive) || (pendingActivePublicationToken != null)) return ActiveReservation.Stale
        if (isFirstActive) {
            val deadline = expectedDeadline ?: return ActiveReservation.Stale
            val eligibilitySampleNanos = sampledNanos ?: return ActiveReservation.Stale
            when (checkStartupDeadline(deadline, eligibilitySampleNanos)) {
                StartupCheck.ClockRegressed -> return ActiveReservation.ClockRegressed
                StartupCheck.DeadlineExpired -> return ActiveReservation.DeadlineExpired
                StartupCheck.Stale -> return ActiveReservation.Stale
                StartupCheck.WithinWindow -> Unit
            }
            startupDeadline = null
        }
        val startSettlement = if (startSettlementIssued) null else StartSettlement.succeeded(startCompletion)
        return ActiveReservation.Reserved(ActivePublicationToken(isFirstActive, startSettlement)).also {
            pendingActivePublicationToken = it.token
            if (isFirstActive) phase = Phase.Running
        }
    }

    internal fun settleActive(expected: ActivePublicationToken, canResumeProduction: Boolean): StartSettlement? {
        check(pendingActivePublicationToken === expected)
        pendingActivePublicationToken = null
        check(phase == Phase.Running)
        val startSettlement = if (canResumeProduction) expected.startSettlement else null
        if (startSettlement != null) {
            check(!startSettlementIssued)
            startSettlementIssued = true
        }
        productionPaused = !canResumeProduction
        return startSettlement
    }

    internal val isAwaitingFirstActiveReservation: Boolean
        get() = phase == Phase.Starting

    internal fun canAttemptActivePublication(isFirstActive: Boolean): Boolean {
        return !(terminalDecision != null || !productionPaused) && if (isFirstActive) {
            phase == Phase.Starting && bootstrapSubmissionsAccepted
        } else {
            phase == Phase.Running
        }
    }

    internal val canUpdateParameters: Boolean
        get() = (phase == Phase.Running) && (terminalDecision == null)

    internal fun canRunProduction(activeConfirmed: Boolean, revisionCurrent: Boolean): Boolean =
        (terminalDecision == null) && !productionPaused && activeConfirmed && revisionCurrent

    internal fun pauseProduction() {
        productionPaused = true
    }

    internal fun offerTerminal(decision: TerminalDecision): TerminalOffer {
        if (isTerminalClaimed) return TerminalOffer.Rejected
        val closesOrdinaryAdmission = terminalDecision == null
        val accepted = when (terminalDecision) {
            null -> true
            is TerminalDecision.Failed -> decision !is TerminalDecision.Failed
            TerminalDecision.Requested -> decision == TerminalDecision.ProjectionStopped
            TerminalDecision.ProjectionStopped -> false
        }
        if (!accepted) return TerminalOffer.Rejected
        terminalDecision = decision
        productionPaused = true
        return TerminalOffer.Accepted(closesOrdinaryAdmission)
    }

    internal val hasPendingTerminalDecision: Boolean
        get() = (terminalDecision != null) && !isTerminalClaimed

    internal val isOrdinaryAdmissionOpen: Boolean
        get() = terminalDecision == null

    internal fun prepareTerminal(): TerminalPreparation? {
        if (isTerminalClaimed) return null
        val decision = terminalDecision ?: return null
        val startSettlement = if (startSettlementIssued) {
            null
        } else {
            StartSettlement.fromTerminalDecision(startCompletion, decision)
        }
        return TerminalPreparation(decision, startSettlement)
    }

    internal fun isTerminalPreparationCurrent(expected: TerminalPreparation): Boolean =
        !isTerminalClaimed && (terminalDecision === expected.decision) && ((expected.startSettlement != null) == !startSettlementIssued)

    internal fun commitTerminal(expected: TerminalPreparation) {
        if (expected.startSettlement != null) startSettlementIssued = true
        productionPaused = true
        startupDeadline = null
        pendingActivePublicationToken = null
        phase = Phase.Terminal
    }

    internal val isTerminalClaimed: Boolean
        get() = phase == Phase.Terminal

    private fun recordBootstrapAcceptance(fromBootstrapDispatch: Boolean): BootstrapAcceptanceResult {
        if ((phase != Phase.Starting) || (terminalDecision != null)) return BootstrapAcceptanceResult.Stale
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
