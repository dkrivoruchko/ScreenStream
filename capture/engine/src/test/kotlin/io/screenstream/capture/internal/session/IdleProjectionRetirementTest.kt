package io.screenstream.capture.internal.session

import io.mockk.every
import io.mockk.verify
import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureShutdownException
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.sink.RecordingRgbaSession
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame

internal class IdleProjectionRetirementTest {
    @Test
    fun rejectedRetirementFailsShutdownWithoutStoppingTheProjection() = runTest {
        assertRetirementFailure(stopFailure = null)
    }

    @Test
    fun throwingProjectionStopSharesTheCauseAcrossShutdownWaiters() = runTest {
        assertRetirementFailure(IllegalStateException("Bootstrap projection stop failed"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun TestScope.assertRetirementFailure(stopFailure: Exception?) {
        val sink = RecordingRgbaSession()
        SessionHarness(sinkSession = sink).useForShutdownTest { harness ->
            if (stopFailure == null) {
                harness.workerDispatcher.enqueueReject()
            } else {
                every { harness.projection().stop() } throws stopFailure
            }
            val session = harness.session
            val waiter = async(UnconfinedTestDispatcher(testScheduler)) {
                assertFailsWith<ScreenCaptureShutdownException> { session.awaitStopped() }
            }
            session.requestStop()
            if (stopFailure != null) assertFalse(waiter.isCompleted)
            harness.drainWorkerTasks()
            val first = waiter.await()
            val stopped = assertIs<ScreenCaptureState.Stopped>(session.state.value)
            assertEquals(ScreenCaptureStopReason.Requested, stopped.reason)
            assertEquals(stopped, first.outcome)
            val detail = assertIs<ScreenCaptureException>(first.cause)
            assertEquals(ScreenCaptureProblem.InternalFailure, detail.problem)
            if (stopFailure != null) assertSame(stopFailure, detail.cause)
            session.requestStop()
            harness.drainWorkerTasks()
            session.assertShutdownFailure(stopped, previous = first)
            verify(exactly = if (stopFailure == null) 0 else 1) { harness.projection().stop() }
            assertEquals(1, sink.closeRequestCount)
        }
    }
}
