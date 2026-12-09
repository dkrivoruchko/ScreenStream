package io.screenstream.capture.internal.session

import android.os.Handler
import android.os.HandlerThread
import io.screenstream.capture.internal.runtime.HandlerTaskPoster

/**
 * Posts work to the Control thread and hands entered turns to the coordinator. Post acceptance establishes
 * placement. The runnable must enter to run a turn. A successful [requestQuit] confirms the quit request.
 * The thread can exit later.
 */
internal class SessionControlExecutor(
    private val coordinator: SessionCoordinator,
    private val controlThread: HandlerThread,
    private val controlHandler: Handler,
    private val handlerTaskPoster: HandlerTaskPoster,
) {
    /**
     * Releases entered-turn bookkeeping on exit. Normal return or a contained [Exception] allows the
     * coordinator to reserve a successor wake if work remains pending. An [Exception] the coordinator does not
     * accept as a run failure, which happens after terminal claim or when a terminal claim attempt throws, and any
     * non-`Exception` throwable escape to the Control thread's uncaught-exception handler after the bookkeeping is
     * released.
     */
    internal fun enterTurn() {
        var allowSuccessorWake = false
        try {
            coordinator.enterControlTurn(this)
            allowSuccessorWake = true
        } catch (failure: Exception) {
            allowSuccessorWake = coordinator.onControlTurnFailure(this, failure)
            if (!allowSuccessorWake) throw failure
        } finally {
            coordinator.finishControlTurn(this, allowSuccessorWake)
        }
    }

    internal fun post(task: Runnable): Boolean = handlerTaskPoster.post(controlHandler, task)

    internal fun postDelayed(task: Runnable, delayMillis: Long): Boolean =
        handlerTaskPoster.postDelayed(controlHandler, task, delayMillis)

    internal fun removeCallbacks(task: Runnable) {
        handlerTaskPoster.removeCallbacks(controlHandler, task)
    }

    internal fun requestQuit(): Boolean = controlThread.quitSafely()
}
