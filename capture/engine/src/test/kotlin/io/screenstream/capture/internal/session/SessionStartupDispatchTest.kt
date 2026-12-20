package io.screenstream.capture.internal.session

import io.mockk.Called
import io.mockk.verify
import io.screenstream.capture.Rotation
import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStats
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

internal class SessionStartupDispatchTest {
    private val request = ScreenCaptureParameters(rotation = Rotation.Degrees90)

    @Test
    fun bootstrapDispatchRejectionFailsTheAcceptedRequestWithoutOpeningCapture() = runTest {
        withSessionBeforeBootstrap { harness ->
            harness.workerDispatcher.enqueueReject()
            val failure = assertFailsWith<ScreenCaptureException> { harness.session.start(request) }
            assertInternalFailure(harness, failure)
        }
    }

    @Test
    fun startingNotificationFailureFailsStartupButAllowsShutdown() = runTest {
        withSessionBeforeBootstrap { harness ->
            val fault = IllegalStateException("Starting dispatch fault")
            withStateCollectorDispatchFailure(harness.session.state, { it == ScreenCaptureState.Starting }, failure = fault) {
                val failure = assertFailsWith<ScreenCaptureException> { harness.session.start(request) }
                assertTrue(generateSequence(failure.cause, Throwable::cause).any { it === fault })
                assertInternalFailure(harness, failure)
                val waiter = async(start = CoroutineStart.UNDISPATCHED) { harness.session.awaitStopped() }
                assertFalse(waiter.isCompleted)
                harness.drainWorkerTasks()
                assertEquals(harness.session.state.value, waiter.await())
            }
        }
    }

    @Test
    fun initialDeadlineSchedulingExceptionFailsStartWithItsCause() = runTest {
        val failure = IllegalStateException("Initial deadline scheduling failed")
        assertArmingFailure(failure) { delayedEntryScheduler.enqueueThrow(failure) }
    }

    @Test
    fun regressedClockWhileArmingTheDeadlineFailsStart() = runTest {
        assertArmingFailure {
            clock.enqueueValue(2.seconds.inWholeNanoseconds)
            clock.enqueueValue(1.seconds.inWholeNanoseconds)
        }
    }

    @Test
    fun rejectedInitialDeadlineFailsStart() = runTest {
        assertArmingFailure { delayedEntryScheduler.enqueueReject() }
    }

    @Test
    fun clockFailureWhileArmingTheDeadlineRetainsItsCause() = runTest {
        val failure = IllegalStateException("Clock unavailable during arming")
        assertArmingFailure(failure) {
            clock.enqueueValue(10L)
            clock.enqueueFailure(failure)
        }
    }

    @Test
    fun bootstrapDispatchThrowAfterPlacementLeavesTheLateWorkerInert() = runTest {
        val dispatchFailure = IllegalStateException("Bootstrap dispatch threw after placement")
        val firstDispatch = AtomicBoolean(true)
        withSessionBeforeBootstrap(afterWorkerDispatch = { accepted ->
            if (firstDispatch.getAndSet(false)) {
                check(accepted)
                throw dispatchFailure
            }
        }) { harness ->
            val failure = assertFailsWith<ScreenCaptureException> { harness.session.start(request) }
            assertSame(dispatchFailure, failure.cause)
            assertInternalFailure(harness, failure)
            val terminal = harness.session.state.value
            // Enter the placed bootstrap worker after its dispatch failure has won.
            check(harness.enterNextWorkerSuccessfully())
            harness.drainWorkerTasks()
            assertEquals(terminal, harness.session.assertPublishedShutdown())
            assertEquals(ScreenCaptureStats.EMPTY, harness.session.stats.value)
        }
    }

    private suspend fun assertArmingFailure(cause: Exception? = null, arrange: SessionHarness.() -> Unit) {
        withSessionBeforeBootstrap { harness ->
            harness.arrange()
            val failure = assertFailsWith<ScreenCaptureException> {
                withTimeout(1.seconds) { harness.session.start(request) }
            }
            assertInternalFailure(harness, failure)
            if (cause != null) assertSame(cause, failure.cause)
        }
    }

    private fun assertInternalFailure(harness: SessionHarness, failure: ScreenCaptureException) {
        assertEquals(ScreenCaptureProblem.InternalFailure, failure.problem)
        val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
        assertEquals(failure.problem, failed.problem)
        assertEquals(request, failed.requestedParameters)
        assertNull(failed.lastOutputInfo)
        verify { harness.projection() wasNot Called }
    }
}
