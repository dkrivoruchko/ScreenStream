package io.screenstream.capture.internal.session.lifecycle

import io.screenstream.capture.ScreenCaptureProblem
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class SessionLifecycleStateMachineTest {
    // Verification: API-03
    @Test
    fun losingStartCannotReplaceTheAcceptedDeadline() {
        val lifecycle = SessionLifecycle()
        val deadline = lifecycle.acceptStart(preAdmissionSampleNanos = 10L, deadlineNanos = 20L)

        assertFailsWith<IllegalStateException> {
            lifecycle.acceptStart(preAdmissionSampleNanos = 30L, deadlineNanos = 40L)
        }
        assertSame(SessionLifecycle.StartupCheck.DeadlineExpired, lifecycle.checkStartupDeadline(deadline, 20L))
    }

    // Verification: API-04
    @Test
    fun parameterAdmissionOpensAtFirstActiveReservationAndClosesAtTheFirstTerminalOffer() {
        val lifecycle = SessionLifecycle()
        assertFalse(lifecycle.canUpdateParameters)

        val deadline = lifecycle.acceptStart(preAdmissionSampleNanos = 10L, deadlineNanos = 20L)
        assertFalse(lifecycle.canUpdateParameters)

        lifecycle.recordBootstrapDispatchAccepted()
        lifecycle.recordFirstControlPostAccepted()
        assertFalse(lifecycle.canUpdateParameters)
        assertIs<SessionLifecycle.ActiveReservation.Reserved>(
            lifecycle.reserveActive(isFirstActive = true, expectedDeadline = deadline, sampledNanos = 19L),
        )
        assertTrue(lifecycle.canUpdateParameters)

        lifecycle.offerTerminal(SessionLifecycle.TerminalDecision.Requested)
        assertFalse(lifecycle.canUpdateParameters)
    }

    // Verification: API-03
    // Verification: SES-02
    @Test
    fun higherPriorityContendersSelectProjectionStopAndCancelPendingStartup() = runTest {
        val lifecycle = SessionLifecycle()
        lifecycle.acceptStart(preAdmissionSampleNanos = 10L, deadlineNanos = 20L)
        val initial = SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.InvalidRequest, IllegalStateException("initial failure"))
        lifecycle.offerTerminal(initial)

        lifecycle.offerTerminal(SessionLifecycle.TerminalDecision.Requested)
        assertSame(SessionLifecycle.TerminalDecision.Requested, checkNotNull(lifecycle.prepareTerminal()).decision)
        assertSame(SessionLifecycle.TerminalOffer.Rejected, lifecycle.offerTerminal(initial))

        lifecycle.offerTerminal(SessionLifecycle.TerminalDecision.ProjectionStopped)
        assertSame(SessionLifecycle.TerminalOffer.Rejected, lifecycle.offerTerminal(SessionLifecycle.TerminalDecision.Requested))
        val preparation = checkNotNull(lifecycle.prepareTerminal())
        assertSame(SessionLifecycle.TerminalDecision.ProjectionStopped, preparation.decision)
        lifecycle.commitTerminal(preparation)

        checkNotNull(preparation.startSettlement).complete()
        assertSame(SessionLifecycle.StartOutcome.Stopped, lifecycle.startWaiter.awaitCompletion())
    }

    // Verification: API-03
    // Verification: SES-02
    @Test
    fun equalPriorityFailureKeepsTheFirstExactFailedStartOutcome() = runTest {
        val lifecycle = SessionLifecycle()
        lifecycle.acceptStart(preAdmissionSampleNanos = 10L, deadlineNanos = 20L)
        val cause = IllegalStateException("first failure")
        val first = SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.InternalFailure, cause)
        val later = SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.ResourceExhausted, null)
        lifecycle.offerTerminal(first)
        assertSame(SessionLifecycle.TerminalOffer.Rejected, lifecycle.offerTerminal(later))

        val preparation = checkNotNull(lifecycle.prepareTerminal())
        lifecycle.commitTerminal(preparation)
        assertSame(SessionLifecycle.TerminalOffer.Rejected, lifecycle.offerTerminal(SessionLifecycle.TerminalDecision.ProjectionStopped))
        checkNotNull(preparation.startSettlement).complete()

        val outcome = lifecycle.startWaiter.awaitCompletion() as SessionLifecycle.StartOutcome.Failed
        assertSame(ScreenCaptureProblem.InternalFailure, outcome.failure.problem)
        assertSame(cause, outcome.failure.cause)
    }
}
