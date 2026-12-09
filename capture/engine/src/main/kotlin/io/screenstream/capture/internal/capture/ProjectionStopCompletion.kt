package io.screenstream.capture.internal.capture

import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureProblem
import kotlinx.coroutines.CompletableDeferred

/**
 * Shares one projection-stop result across the Bootstrap-to-Capture transfer. Normal completion means the local
 * stop call returned. Dispatch rejection or an ordinary stop exception can fail it. The result provides only
 * local stop evidence. Callback unregister and graphics retirement settle separately.
 *
 * An owner that calls stop records the attempt before notifying waiters. Notify outside the owner's gates because
 * waiters can resume inline. The first completion is final even if physical work settles later. Waiter cancellation
 * leaves the shared result intact.
 */
internal class ProjectionStopCompletion {
    private val completion = CompletableDeferred<Unit>()

    internal val isCompleted: Boolean get() = completion.isCompleted

    internal suspend fun await(): Unit = completion.await()

    internal fun complete() {
        completion.complete(Unit)
    }

    internal fun completeExceptionally(failure: Exception) {
        completion.completeExceptionally(ScreenCaptureException.create(ScreenCaptureProblem.InternalFailure, failure))
    }
}
