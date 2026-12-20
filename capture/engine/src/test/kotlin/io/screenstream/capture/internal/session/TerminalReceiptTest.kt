package io.screenstream.capture.internal.session

import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureShutdownException
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.internal.capture.ProjectionStopCompletion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

/** Hold startup notification and projection stop independently of the published outcome. */
internal class TerminalReceiptTest {
    private val stopped = ScreenCaptureState.Stopped.create(ScreenCaptureStopReason.Requested, ScreenCaptureParameters(), null)
    private val failed = ScreenCaptureState.Failed.create(ScreenCaptureProblem.CaptureUnavailable, ScreenCaptureParameters(), null)

    @Test
    fun projectionResultCannotBypassAnOutstandingStartupNotification() = runTest {
        for (stopFailure in listOf(null, IllegalArgumentException("stop failed"))) {
            val start = CompletableDeferred<SessionLifecycle.StartOutcome>()
            val waiter = SessionLifecycle.StartWaiter(start)
            val projection = ProjectionStopCompletion()
            if (stopFailure == null) projection.complete() else projection.completeExceptionally(stopFailure)
            val receipt = TerminalReceipt.Published(stopped)
            val cancelledWaiter = async(start = CoroutineStart.UNDISPATCHED) { receipt.awaitStopped(waiter, projection) }
            val remainingWaiter = async(start = CoroutineStart.UNDISPATCHED) { runCatching { receipt.awaitStopped(waiter, projection) } }
            try {
                assertFalse(cancelledWaiter.isCompleted)
                cancelledWaiter.cancel()
                assertFailsWith<CancellationException> { cancelledWaiter.await() }
                testScheduler.runCurrent()
                assertFalse(remainingWaiter.isCompleted)
                SessionLifecycle.StartSettlement.succeeded(start).complete()
                val result = withTimeout(1.seconds) { remainingWaiter.await() }
                if (stopFailure == null) {
                    assertEquals(stopped, result.getOrThrow())
                } else {
                    val failure = assertIs<ScreenCaptureShutdownException>(result.exceptionOrNull())
                    assertEquals(stopped, failure.outcome)
                    val cause = assertIs<ScreenCaptureException>(failure.cause)
                    assertEquals(ScreenCaptureProblem.InternalFailure, cause.problem)
                    assertSame(stopFailure, cause.cause)
                }
            } finally {
                start.cancel()
                cancelledWaiter.cancel()
                remainingWaiter.cancel()
            }
        }
    }

    @Test
    fun failedStartupAllowsSuccessfulShutdownAfterLocalStopReturns() = runTest {
        val startupError = ScreenCaptureException.create(failed.problem)
        val start = CompletableDeferred<SessionLifecycle.StartOutcome>(SessionLifecycle.StartOutcome.Failed(startupError))
        val waiter = SessionLifecycle.StartWaiter(start)
        val projection = ProjectionStopCompletion()
        val receipt = TerminalReceipt.Published(failed)
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { receipt.awaitStopped(waiter, projection) }
        try {
            assertFalse(waiting.isCompleted)
            projection.complete()
            assertEquals(failed, withTimeout(1.seconds) { waiting.await() })
        } finally {
            waiting.cancel()
        }
    }

    @Test
    fun failedReceiptSkipsStartupAndProjectionWaitsAndKeepsItsOriginalOutcome() = runTest {
        for (outcome in listOf(null, stopped, failed)) {
            val start = CompletableDeferred<SessionLifecycle.StartOutcome>()
            val waiter = SessionLifecycle.StartWaiter(start)
            val projection = ProjectionStopCompletion()
            val cause = ScreenCaptureException.create(ScreenCaptureProblem.InternalFailure)
            val receipt = TerminalReceipt.Failed(outcome, cause)
            suspend fun awaitFailure(): ScreenCaptureShutdownException {
                val error = assertFailsWith<ScreenCaptureShutdownException> {
                    withTimeout(1.seconds) { receipt.awaitStopped(waiter, projection) }
                }
                assertEquals(outcome, error.outcome)
                assertSame(cause, error.cause)
                return error
            }

            val first = awaitFailure()
            assertFalse(start.isCompleted)
            assertFalse(projection.isCompleted)
            start.complete(SessionLifecycle.StartOutcome.Stopped)
            projection.completeExceptionally(IllegalStateException("late projection failure"))
            assertNotSame(first, awaitFailure())
        }
    }
}
