package io.screenstream.capture.internal.session.lifecycle

import io.screenstream.capture.ScreenCaptureProblem
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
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
        assertSame(deadline, lifecycle.startupDeadlineCandidate)
    }

    // Verification: API-03
    @Test
    fun firstActiveRequiresBothNormallyReturnedAcceptancesInEitherOrder() = runTest {
        for (workerFirst in listOf(true, false)) {
            val lifecycle = SessionLifecycle()
            val deadline = lifecycle.acceptStart(preAdmissionSampleNanos = 10L, deadlineNanos = 20L)
            val first = if (workerFirst) lifecycle.recordBootstrapDispatchAccepted() else lifecycle.recordFirstControlPostAccepted()
            assertSame(SessionLifecycle.BootstrapAcceptanceResult.Recorded, first)
            assertFalse(lifecycle.activePublicationMayProceed(isFirstActive = true))
            assertSame(
                SessionLifecycle.ActiveReservation.Stale,
                lifecycle.reserveActive(isFirstActive = true, expectedDeadline = deadline, sampledNanos = 19L),
            )

            val second = if (workerFirst) lifecycle.recordFirstControlPostAccepted() else lifecycle.recordBootstrapDispatchAccepted()
            assertSame(SessionLifecycle.BootstrapAcceptanceResult.BothAccepted, second)
            val active = lifecycle.reserveActive(isFirstActive = true, expectedDeadline = deadline, sampledNanos = 19L)
                    as SessionLifecycle.ActiveReservation.Reserved
            checkNotNull(lifecycle.settleActive(active.token, canResumeProduction = true)).complete()
            assertSame(SessionLifecycle.StartOutcome.Succeeded, lifecycle.startWaiter.awaitCompletion())
        }
    }

    // Verification: API-03
    @Test
    fun startupDeadlineExpiresAtBoundaryAndRejectsClockRegression() {
        val lifecycle = SessionLifecycle()
        val deadline = lifecycle.acceptStart(preAdmissionSampleNanos = 10L, deadlineNanos = 20L)

        assertSame(SessionLifecycle.StartupCheck.ClockRegressed, lifecycle.checkStartupDeadline(deadline, 9L))
        assertSame(SessionLifecycle.StartupCheck.WithinWindow, lifecycle.checkStartupDeadline(deadline, 19L))
        assertSame(SessionLifecycle.StartupCheck.DeadlineExpired, lifecycle.checkStartupDeadline(deadline, 20L))
        assertSame(SessionLifecycle.StartupCheck.Stale, lifecycle.checkStartupDeadline(deadline, 19L))
    }

    // Verification: API-03
    // Verification: SES-02
    @Test
    fun higherPriorityContendersInvalidatePreparedOutcomesUntilProjectionStopClaimsStartup() = runTest {
        val lifecycle = SessionLifecycle()
        val deadline = lifecycle.acceptStart(preAdmissionSampleNanos = 10L, deadlineNanos = 20L)
        lifecycle.recordBootstrapDispatchAccepted()
        val initial = SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.InvalidRequest, IllegalStateException("initial failure"))
        val failure = lifecycle.offerTerminal(initial) as SessionLifecycle.TerminalOffer.Accepted
        assertTrue(failure.closesOrdinaryAdmission)
        val failedPreparation = checkNotNull(lifecycle.prepareTerminal())
        assertSame(initial, failedPreparation.decision)
        assertSame(SessionLifecycle.BootstrapAcceptanceResult.Stale, lifecycle.recordFirstControlPostAccepted())
        assertSame(
            SessionLifecycle.ActiveReservation.Stale,
            lifecycle.reserveActive(isFirstActive = true, expectedDeadline = deadline, sampledNanos = 19L),
        )
        assertSame(SessionLifecycle.StartupCheck.Stale, lifecycle.checkStartupDeadline(deadline, sampledNanos = 19L))

        val requested = lifecycle.offerTerminal(SessionLifecycle.TerminalDecision.Requested) as SessionLifecycle.TerminalOffer.Accepted
        assertFalse(requested.closesOrdinaryAdmission)
        assertFalse(lifecycle.isTerminalPreparationCurrent(failedPreparation))
        assertFailsWith<IllegalStateException> { lifecycle.commitTerminal(failedPreparation) }
        val requestedPreparation = checkNotNull(lifecycle.prepareTerminal())
        assertSame(SessionLifecycle.TerminalDecision.Requested, requestedPreparation.decision)
        assertSame(SessionLifecycle.TerminalOffer.Rejected, lifecycle.offerTerminal(initial))

        val projection = lifecycle.offerTerminal(SessionLifecycle.TerminalDecision.ProjectionStopped) as SessionLifecycle.TerminalOffer.Accepted
        assertFalse(projection.closesOrdinaryAdmission)
        assertFalse(lifecycle.isTerminalPreparationCurrent(requestedPreparation))
        assertFailsWith<IllegalStateException> { lifecycle.commitTerminal(requestedPreparation) }
        val projectionPreparation = checkNotNull(lifecycle.prepareTerminal())
        assertSame(SessionLifecycle.TerminalDecision.ProjectionStopped, projectionPreparation.decision)
        assertSame(SessionLifecycle.TerminalOffer.Rejected, lifecycle.offerTerminal(SessionLifecycle.TerminalDecision.Requested))

        lifecycle.commitTerminal(projectionPreparation)
        checkNotNull(projectionPreparation.startSettlement).complete()
        assertSame(SessionLifecycle.StartOutcome.Stopped, lifecycle.startWaiter.awaitCompletion())
        assertTrue(lifecycle.isTerminal)
        assertFalse(lifecycle.isOrdinaryAdmissionOpen)
        assertNull(lifecycle.prepareTerminal())
        assertSame(SessionLifecycle.TerminalOffer.Rejected, lifecycle.offerTerminal(SessionLifecycle.TerminalDecision.ProjectionStopped))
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
        val preparation = checkNotNull(lifecycle.prepareTerminal())

        assertSame(SessionLifecycle.TerminalOffer.Rejected, lifecycle.offerTerminal(later))
        assertTrue(lifecycle.isTerminalPreparationCurrent(preparation))
        assertSame(first, preparation.decision)
        lifecycle.commitTerminal(preparation)
        assertSame(SessionLifecycle.TerminalOffer.Rejected, lifecycle.offerTerminal(SessionLifecycle.TerminalDecision.ProjectionStopped))
        checkNotNull(preparation.startSettlement).complete()

        val outcome = lifecycle.startWaiter.awaitCompletion() as SessionLifecycle.StartOutcome.Failed
        assertSame(ScreenCaptureProblem.InternalFailure, outcome.failure.problem)
        assertSame(cause, outcome.failure.cause)
    }
}
