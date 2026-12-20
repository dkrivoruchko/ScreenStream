package io.screenstream.capture.internal.session

import android.media.projection.MediaProjection
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import io.screenstream.capture.ScreenCaptureShutdownException
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.sink.RecordingRgbaSession
import io.screenstream.capture.sink.RgbaSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.Continuation
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

/** These paths terminate or throw before bootstrap constructs Android handlers. */
internal class SessionInlineShutdownTest {
    @Test
    fun rejectedBootstrapRetirementStillRequestsSinkCloseWhenWaiterDispatchThrows() = runTest(timeout = 20.seconds) {
        val retirementRejected = CountDownLatch(1)
        val releaseRejection = CountDownLatch(1)
        val fault = ResumeFault()
        val projection = mockk<MediaProjection>(relaxed = true)
        val sink = mockk<RgbaSession>(relaxed = true)
        SessionHarness(
            projection = projection,
            sinkSession = sink,
            afterWorkerDispatch = { accepted ->
                if (!accepted) {
                    retirementRejected.countDown()
                    check(releaseRejection.await(5L, TimeUnit.SECONDS)) { "Retirement rejection was not released" }
                }
            },
        ).useForShutdownTest { harness ->
            val session = harness.session
            harness.workerDispatcher.enqueueReject()
            var waiter: Job? = null
            val stopRequest = async(Dispatchers.Default) { session.requestStop() }
            withResumeCleanup(
                { releaseRejection.countDown() },
                // Finish the cross-thread dispatch before releasing its rejected resume.
                { withContext(Dispatchers.Default) { withTimeout(5.seconds) { stopRequest.join() } } },
                { waiter?.let { fault.cancelAndJoin(it) } },
            ) {
                check(retirementRejected.await(5L, TimeUnit.SECONDS)) { "Bootstrap retirement did not reach the held rejection" }
                val stopped = assertIs<ScreenCaptureState.Stopped>(session.state.value)
                assertEquals(ScreenCaptureStopReason.Requested, stopped.reason)
                // State and startup settlement are complete, so this undispatched waiter parks on projection stop.
                waiter = backgroundScope.launch(fault.dispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
                    try {
                        session.awaitStopped()
                    } catch (_: ScreenCaptureShutdownException) {
                        // The healthy waiter below verifies the shared failure.
                    }
                }
                releaseRejection.countDown()
                stopRequest.await()
                fault.checkReached()
                harness.drainWorkerTasks()

                val first = session.assertShutdownFailure(stopped)
                session.assertShutdownFailure(stopped, previous = first)
                assertEquals(stopped, session.state.value)
                verify(exactly = 0) { projection.stop() }
                verifyOrder {
                    sink.requestCutoff()
                    sink.requestClose()
                }
                verify(exactly = 1) {
                    sink.requestCutoff()
                    sink.requestClose()
                }
            }
        }
    }

    @Test
    fun inlineTerminalStateFaultFailsSharedShutdownAndRetiresIdleOwners() = runTest {
        for (waitBeforeRequest in listOf(false, true)) {
            val projection = mockk<MediaProjection>(relaxed = true)
            val sink = RecordingRgbaSession()
            SessionHarness(
                projection = projection,
                sinkSession = sink,
            ).useForShutdownTest { harness ->
                val session = harness.session
                val fault = IllegalStateException("Terminal assignment dispatch failed")
                withStateCollectorDispatchFailure(
                    session.state,
                    matchesPublication = { it is ScreenCaptureState.Stopped },
                    failure = fault,
                ) {
                    val earlyWaiter = if (waitBeforeRequest) {
                        async(start = CoroutineStart.UNDISPATCHED) { runCatching { session.awaitStopped() } }
                    } else null
                    session.requestStop()
                    val stopped = assertIs<ScreenCaptureState.Stopped>(session.state.value)
                    assertEquals(ScreenCaptureStopReason.Requested, stopped.reason)
                    val first = earlyWaiter?.let {
                        assertIs<ScreenCaptureShutdownException>(withTimeout(1.seconds) { it.await() }.exceptionOrNull())
                    }
                    val failure = session.assertShutdownFailure(stopped, fault, first)
                    verify(exactly = 0) { projection.stop() }
                    harness.drainWorkerTasks()
                    verify(exactly = 1) { projection.stop() }
                    assertEquals(1, sink.closeRequestCount)
                    session.assertShutdownFailure(stopped, fault, failure)
                }
            }
        }
    }

    @Test
    fun inlineTerminalStateFaultDoesNotMaskCancelledFreshStart() = runTest {
        val projection = mockk<MediaProjection>(relaxed = true)
        SessionHarness(projection = projection).useForShutdownTest { harness ->
            val session = harness.session
            withStateCollectorDispatchFailure(session.state, matchesPublication = { it is ScreenCaptureState.Stopped }) {
                var observed: Throwable? = null
                launch(start = CoroutineStart.UNDISPATCHED) {
                    currentCoroutineContext().cancel()
                    observed = runCatching { session.start() }.exceptionOrNull()
                }.join()
                assertIs<CancellationException>(observed)
                val terminal = assertIs<ScreenCaptureState.Stopped>(session.state.value)
                assertEquals(ScreenCaptureStopReason.Requested, terminal.reason)
                session.assertShutdownFailure(terminal)

                harness.drainWorkerTasks()
                verify(exactly = 1) { projection.stop() }
            }
        }
    }

    @Test
    fun rawStartingResumeErrorLeavesReentrantStopPendingUntilExplicitRequest() = runTest {
        val projection = mockk<MediaProjection>(relaxed = true)
        val sink = RecordingRgbaSession()
        SessionHarness(projection = projection, sinkSession = sink).useForShutdownTest { harness ->
            val session = harness.session
            val fatal = AssertionError("Raw Starting collector resume failed")
            val fault = ResumeFault(
                failure = fatal,
                matches = { session.state.value == ScreenCaptureState.Starting },
                beforeThrow = session::requestStop,
            )
            val interceptor = object : AbstractCoroutineContextElement(ContinuationInterceptor), ContinuationInterceptor {
                override fun <T> interceptContinuation(continuation: Continuation<T>): Continuation<T> =
                    object : Continuation<T> {
                        override val context: CoroutineContext = continuation.context

                        override fun resumeWith(result: Result<T>) {
                            fault.failIfArmed(context) { continuation.resumeWith(result) }
                            continuation.resumeWith(result)
                        }
                    }
            }
            // A non-dispatcher interceptor exercises a raw resume failure, without dispatcher exception wrapping.
            val collector = backgroundScope.launch(interceptor, start = CoroutineStart.UNDISPATCHED) {
                session.state.collect {}
            }
            withResumeCleanup(
                { fault.cancelAndJoin(collector) },
            ) {
                assertSame(fatal, assertFailsWith<AssertionError> { session.start(FULL_SIZE_PARAMETERS) })
                assertEquals(ScreenCaptureState.Starting, session.state.value)
                fault.checkReached()
                verify(exactly = 0) { projection.stop() }

                val stop = async(start = CoroutineStart.UNDISPATCHED) { session.awaitStopped() }
                assertFalse(stop.isCompleted)
                session.requestStop()
                harness.drainAcceptedWork()
                val terminal = assertIs<ScreenCaptureState.Stopped>(session.state.value)
                assertEquals(terminal, withTimeout(1.seconds) { stop.await() })
                assertEquals(ScreenCaptureStopReason.Requested, terminal.reason)
                assertEquals(FULL_SIZE_PARAMETERS, terminal.requestedParameters)
                verify(exactly = 1) { projection.stop() }
                assertEquals(1, sink.cutoffRequestCount)
                assertEquals(1, sink.closeRequestCount)
            }
        }
    }
}
