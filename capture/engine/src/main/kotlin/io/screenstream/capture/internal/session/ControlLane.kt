package io.screenstream.capture.internal.session

import android.os.Handler
import android.os.HandlerThread
import io.screenstream.capture.internal.runtime.HandlerTaskPoster

/**
 * A successful post confirms placement. Only runnable entry can start a Control turn.
 * A successful [requestQuit] confirms the quit request. The thread can exit later.
 */
internal class ControlLane(
    private val controlThread: HandlerThread,
    private val controlHandler: Handler,
    private val handlerTaskPoster: HandlerTaskPoster,
) {
    internal fun post(task: Runnable): Boolean = handlerTaskPoster.post(controlHandler, task)

    internal fun postDelayed(task: Runnable, delayMillis: Long): Boolean =
        handlerTaskPoster.postDelayed(controlHandler, task, delayMillis)

    internal fun removeCallbacks(task: Runnable) {
        handlerTaskPoster.removeCallbacks(controlHandler, task)
    }

    internal fun requestQuit(): Boolean = controlThread.quitSafely()
}
