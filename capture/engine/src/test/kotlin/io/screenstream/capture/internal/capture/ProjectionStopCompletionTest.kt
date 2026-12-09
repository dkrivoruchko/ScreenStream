package io.screenstream.capture.internal.capture

import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureProblem
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class ProjectionStopCompletionTest {
    @Test
    fun cancelledWaiterDoesNotPreventOtherWaitersFromObservingSuccess() = checkWaiters(failure = null)

    @Test
    fun cancelledWaiterDoesNotPreventOtherWaitersFromObservingTheOriginalFailure() =
        checkWaiters(IllegalStateException("Local stop failed"))

    private fun checkWaiters(failure: Exception?) = runTest {
        val completion = ProjectionStopCompletion()
        val abandoned = async(start = CoroutineStart.UNDISPATCHED) { completion.await() }
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { runCatching { completion.await() } }
        abandoned.cancelAndJoin()
        assertTrue(abandoned.isCancelled)
        assertFalse(completion.isCompleted)
        assertFalse(waiting.isCompleted)

        if (failure == null) completion.complete() else completion.completeExceptionally(failure)
        completion.completeExceptionally(IllegalArgumentException("late Retire rejection"))
        completion.complete()

        for (outcome in listOf(waiting.await(), runCatching { completion.await() })) {
            if (failure == null) {
                outcome.getOrThrow()
            } else {
                val stopped = assertFailsWith<ScreenCaptureException> { outcome.getOrThrow() }
                assertSame(ScreenCaptureProblem.InternalFailure, stopped.problem)
                assertSame(failure, stopped.cause)
            }
        }
    }
}
