package io.screenstream.capture

import io.mockk.Called
import io.mockk.verify
import io.screenstream.capture.internal.runtime.ControlledNonInlineDispatcher
import io.screenstream.capture.internal.session.HeldCall
import io.screenstream.capture.internal.session.SessionHarness
import io.screenstream.capture.internal.session.withSessionBeforeBootstrap
import io.screenstream.capture.sink.RecordingRgbaSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class ScreenCaptureSessionAdmissionTest {
    private val request = ScreenCaptureParameters(rotation = Rotation.Degrees90)

    @Test
    fun idleUpdatesAndRetriesLeaveDefaultsIntact() = runTest {
        withSessionBeforeBootstrap { harness ->
            val update = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(0.75))
            val retry = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
            assertFalse(harness.session.tryUpdate(update))
            assertFalse(harness.session.tryRetrySuspended(retry))
            assertFalse(harness.session.tryRetrySuspended(ScreenCaptureParameters()))
            harness.session.requestStop()
            assertRequested(harness, ScreenCaptureParameters())
        }
    }

    @Test
    fun cancelledFreshCallerStopsBeforeReadingTheClock() = runTest {
        assertFreshCancellation { harness, cancel ->
            harness.clock.enqueueValue(0L) { throw AssertionError("Cancelled caller sampled the startup clock") }
            cancel()
        }
    }

    @Test
    fun cancellationDuringSamplingStopsWithoutAcceptingTheRequest() = runTest {
        assertFreshCancellation { harness, cancel -> harness.clock.enqueueValue(0L, cancel) }
    }

    private suspend fun TestScope.assertFreshCancellation(arrange: (SessionHarness, () -> Unit) -> Unit) {
        withSessionBeforeBootstrap { harness ->
            val cancellation = CancellationException("Fresh caller cancelled")
            val observed = CompletableDeferred<Result<ScreenCaptureStart>>()
            val caller = launch(start = CoroutineStart.UNDISPATCHED) {
                val context = currentCoroutineContext()
                arrange(harness) { context.cancel(cancellation) }
                observed.complete(runCatching { harness.session.start(request) })
            }
            caller.join()
            assertSame(cancellation, observed.await().exceptionOrNull())
            assertTrue(caller.isCancelled)
            assertRequested(harness, ScreenCaptureParameters())
        }
    }

    @Test
    fun stopDuringSamplingRejectsStartAndPreservesDefaults() = runTest {
        withSessionBeforeBootstrap { harness ->
            harness.clock.enqueueValue(0L) { harness.session.requestStop() }
            val rejected = assertFailsWith<IllegalStateException> { harness.session.start(request) }
            assertFalse(rejected is CancellationException)
            assertRequested(harness, ScreenCaptureParameters())
        }
    }

    @Test
    fun stopClosesAdmissionEvenWhileCutoffDelaysTerminalPublication() = runTest {
        val cutoff = HeldCall("Sink cutoff")
        val sink = RecordingRgbaSession(onCutoff = cutoff::hold)
        withSessionBeforeBootstrap(sink) { harness ->
            ControlledNonInlineDispatcher().use { owner ->
                check(owner.tryDispatch { harness.session.requestStop() })
                val stop = checkNotNull(owner.enterNext())
                try {
                    cutoff.awaitEntered()
                    val sinkLock = Any()
                    assertFalse(synchronized(sinkLock) { harness.isAdmissionOpen() })
                    assertEquals(ScreenCaptureState.NotStarted, harness.session.state.value)
                    val rejected = assertFailsWith<IllegalStateException> { harness.session.start(request) }
                    assertFalse(rejected is CancellationException)
                    assertFalse(harness.session.tryUpdate(request))
                    assertFalse(harness.session.tryRetrySuspended(request))
                    assertEquals(ScreenCaptureState.NotStarted, harness.session.state.value)
                } finally {
                    cutoff.release()
                    stop.awaitSuccessfulCompletion()
                    cutoff.checkReleaseObserved()
                }
                assertRequested(harness, ScreenCaptureParameters())
            }
        }
    }

    @Test
    fun throwingAdmissionClockLeavesTheSessionIdle() = runTest {
        val fault = IllegalStateException("Admission clock failed")
        assertSame(fault, admissionFailure { enqueueFailure(fault) }.cause)
    }

    @Test
    fun negativeAdmissionSampleLeavesTheSessionIdle() = runTest {
        assertIs<IllegalStateException>(admissionFailure { enqueueValue(-1L) }.cause)
    }

    @Test
    fun deadlineOverflowLeavesTheSessionIdle() = runTest {
        assertIs<ArithmeticException>(admissionFailure { enqueueValue(Long.MAX_VALUE) }.cause)
    }

    private suspend fun admissionFailure(arrange: SessionHarness.ScriptedClock.() -> Unit): ScreenCaptureException {
        return withSessionBeforeBootstrap { harness ->
            harness.clock.arrange()
            val failure = assertFailsWith<ScreenCaptureException> { harness.session.start(request) }
            assertEquals(ScreenCaptureProblem.InternalFailure, failure.problem)
            assertEquals(ScreenCaptureState.NotStarted, harness.session.state.value)
            assertTrue(harness.isAdmissionOpen())
            harness.session.requestStop()
            assertRequested(harness, ScreenCaptureParameters())
            failure
        }
    }

    @Test
    fun rejectedSecondStartLeavesTheFirstRequestIntactWhenItsCallerCancels() = runTest {
        withSessionBeforeBootstrap { harness ->
            val outcome = CompletableDeferred<Result<ScreenCaptureStart>>()
            val winner = launch(start = CoroutineStart.UNDISPATCHED) {
                outcome.complete(runCatching { harness.session.start(request) })
            }
            assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
            assertFalse(outcome.isCompleted)
            val loser = assertFailsWith<IllegalStateException> {
                harness.session.start(ScreenCaptureParameters(rotation = Rotation.Degrees180))
            }
            assertFalse(loser is CancellationException)
            assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
            assertFalse(outcome.isCompleted)
            winner.cancelAndJoin()
            assertIs<CancellationException>(outcome.await().exceptionOrNull())
            assertRequested(harness, request)
        }
    }

    private fun assertRequested(harness: SessionHarness, expected: ScreenCaptureParameters) {
        val stopped = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
        assertEquals(ScreenCaptureStopReason.Requested, stopped.reason)
        assertEquals(expected, stopped.requestedParameters)
        assertNull(stopped.lastOutputInfo)
        verify { harness.projection() wasNot Called }
    }
}
