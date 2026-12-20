package io.screenstream.capture

import io.screenstream.capture.internal.session.withSessionBeforeBootstrap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

internal class ScreenCaptureSessionIdleStopTest {
    @Test
    fun cancelledOwnerCanRequestStopAndAnotherCallerCanAwaitIt() = runTest {
        withSessionBeforeBootstrap { harness ->
            val session = harness.session
            val owner = launch(start = CoroutineStart.UNDISPATCHED) {
                currentCoroutineContext().cancel()
                session.requestStop()
                assertFailsWith<CancellationException> { session.awaitStopped() }
            }
            owner.join()
            assertTrue(owner.isCancelled)
            val terminal = assertIs<ScreenCaptureState.Stopped>(session.state.value)
            assertEquals(ScreenCaptureStopReason.Requested, terminal.reason)
            val waiter = async(start = CoroutineStart.UNDISPATCHED) { session.awaitStopped() }
            assertFalse(waiter.isCompleted)
            harness.drainWorkerTasks()
            assertEquals(terminal, waiter.await())
            val rejection = assertFailsWith<IllegalStateException> { session.start() }
            assertFalse(rejection is CancellationException)
        }
    }
}
