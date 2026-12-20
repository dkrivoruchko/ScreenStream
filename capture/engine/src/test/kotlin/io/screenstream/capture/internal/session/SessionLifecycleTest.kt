package io.screenstream.capture.internal.session

import io.screenstream.capture.ScreenCaptureProblem
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class SessionLifecycleTest {
    @Test
    fun losingStartCannotReplaceTheAcceptedDeadline() {
        val lifecycle = SessionLifecycle()
        val deadline = lifecycle.acceptStart(preAdmissionSampleNanos = 10L, deadlineNanos = 20L)

        assertFailsWith<IllegalStateException> {
            lifecycle.acceptStart(preAdmissionSampleNanos = 30L, deadlineNanos = 40L)
        }
        assertSame(SessionLifecycle.StartupCheck.DeadlineExpired, lifecycle.checkStartupDeadline(deadline, 20L))
    }

    @Test
    fun updatesAreAcceptedFromFirstActiveReservationUntilATerminalOffer() {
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

    @Test
    fun projectionStopReplacesThePreparedOwnerStopBeforeClaim() = runTest {
        val lifecycle = SessionLifecycle()
        lifecycle.acceptStart(preAdmissionSampleNanos = 10L, deadlineNanos = 20L)
        val initial = SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.InvalidRequest, IllegalStateException("initial failure"))
        assertTrue(assertIs<SessionLifecycle.TerminalOffer.Accepted>(lifecycle.offerTerminal(initial)).closesOrdinaryAdmission)
        val upgrade = lifecycle.offerTerminal(SessionLifecycle.TerminalDecision.Requested)
        assertFalse(assertIs<SessionLifecycle.TerminalOffer.Accepted>(upgrade).closesOrdinaryAdmission)
        val requested = checkNotNull(lifecycle.prepareTerminal())
        assertSame(SessionLifecycle.TerminalDecision.Requested, requested.decision)
        assertSame(SessionLifecycle.TerminalOffer.Rejected, lifecycle.offerTerminal(initial))

        lifecycle.offerTerminal(SessionLifecycle.TerminalDecision.ProjectionStopped)
        assertSame(SessionLifecycle.TerminalOffer.Rejected, lifecycle.offerTerminal(SessionLifecycle.TerminalDecision.Requested))
        assertFalse(lifecycle.isTerminalPreparationCurrent(requested))
        val preparation = checkNotNull(lifecycle.prepareTerminal())
        assertSame(SessionLifecycle.TerminalDecision.ProjectionStopped, preparation.decision)
        lifecycle.commitTerminal(preparation)

        checkNotNull(preparation.startSettlement).complete()
        assertSame(SessionLifecycle.StartOutcome.Stopped, lifecycle.startWaiter.awaitCompletion())
    }

    @Test
    fun firstFailureRetainsItsCauseAndSuppressedRetirementFailure() = runTest {
        val lifecycle = SessionLifecycle()
        lifecycle.acceptStart(preAdmissionSampleNanos = 10L, deadlineNanos = 20L)
        val cause = IllegalStateException("first failure")
        val retirementFailure = IllegalStateException("retirement failure")
        val first = SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.InternalFailure, cause, retirementFailure)
        val later = SessionLifecycle.TerminalDecision.Failed(ScreenCaptureProblem.ResourceExhausted, null)
        lifecycle.offerTerminal(first)
        assertSame(SessionLifecycle.TerminalOffer.Rejected, lifecycle.offerTerminal(later))

        val preparation = checkNotNull(lifecycle.prepareTerminal())
        lifecycle.commitTerminal(preparation)
        assertSame(SessionLifecycle.TerminalOffer.Rejected, lifecycle.offerTerminal(SessionLifecycle.TerminalDecision.ProjectionStopped))
        checkNotNull(preparation.startSettlement).complete()

        val outcome = assertIs<SessionLifecycle.StartOutcome.Failed>(lifecycle.startWaiter.awaitCompletion())
        assertSame(ScreenCaptureProblem.InternalFailure, outcome.failure.problem)
        assertSame(cause, outcome.failure.cause)
        assertEquals(listOf<Throwable>(retirementFailure), outcome.failure.suppressed.toList())
    }

    @Test
    fun firstActiveRequiresBothBootstrapAcceptancesAndTheExactDeadline() {
        for (postFirst in listOf(false, true)) {
            val lifecycle = SessionLifecycle()
            val deadline = lifecycle.acceptStart(10L, 20L)
            if (postFirst) lifecycle.recordFirstControlPostAccepted() else lifecycle.recordBootstrapDispatchAccepted()
            assertSame(SessionLifecycle.ActiveReservation.Stale, lifecycle.reserveActive(true, deadline, 19L))
            if (postFirst) lifecycle.recordBootstrapDispatchAccepted() else lifecycle.recordFirstControlPostAccepted()

            val unrelated = SessionLifecycle.StartupDeadline(10L, 20L)
            assertSame(SessionLifecycle.ActiveReservation.Stale, lifecycle.reserveActive(true, unrelated, 20L))
            assertIs<SessionLifecycle.ActiveReservation.Reserved>(lifecycle.reserveActive(true, deadline, 19L))
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun invalidatedActiveConsumesTheDeadlineAndDefersSuccessUntilUsable() = runTest {
        val lifecycle = SessionLifecycle()
        val deadline = lifecycle.acceptStart(10L, 20L)
        lifecycle.recordFirstControlPostAccepted()
        lifecycle.recordBootstrapDispatchAccepted()
        val start = async(UnconfinedTestDispatcher(testScheduler)) { lifecycle.startWaiter.awaitCompletion() }

        val first = assertIs<SessionLifecycle.ActiveReservation.Reserved>(lifecycle.reserveActive(true, deadline, 19L))
        assertNull(lifecycle.settleActive(first.token, canResumeProduction = false))
        assertSame(SessionLifecycle.StartupCheck.Stale, lifecycle.checkStartupDeadline(deadline, 20L))
        assertFalse(lifecycle.canRunProduction(activeConfirmed = true, revisionCurrent = true))
        assertFalse(start.isCompleted)

        val next = assertIs<SessionLifecycle.ActiveReservation.Reserved>(lifecycle.reserveActive(false, null, null))
        val success = checkNotNull(lifecycle.settleActive(next.token, canResumeProduction = true))
        assertFalse(lifecycle.canRunProduction(activeConfirmed = false, revisionCurrent = true))
        assertFalse(lifecycle.canRunProduction(activeConfirmed = true, revisionCurrent = false))
        assertTrue(lifecycle.canRunProduction(activeConfirmed = true, revisionCurrent = true))

        // Terminal claim can run before the successful assignment notifies its caller.
        lifecycle.offerTerminal(SessionLifecycle.TerminalDecision.Requested)
        val terminal = checkNotNull(lifecycle.prepareTerminal())
        assertNull(terminal.startSettlement)
        lifecycle.commitTerminal(terminal)
        assertFalse(start.isCompleted)
        success.complete()
        assertSame(SessionLifecycle.StartOutcome.Succeeded, start.await())
    }
}
