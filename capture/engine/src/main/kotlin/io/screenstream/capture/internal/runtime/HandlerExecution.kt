package io.screenstream.capture.internal.runtime

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper

/**
 * Posts to an existing [Handler] owned by the caller. A successful post reports placement. The caller
 * correlates entry and interprets failures for its own boundary.
 *
 * Delayed posts use relative milliseconds. Removal matches the exact queued Runnable. A Runnable that
 * already entered may still be running.
 */
internal interface HandlerTaskPoster {
    fun post(handler: Handler, task: Runnable): Boolean

    fun postDelayed(handler: Handler, task: Runnable, delayMillis: Long): Boolean

    fun removeCallbacks(handler: Handler, task: Runnable)
}

/**
 * Construction and startup seam for session-owned lanes. [newThread] returns an unstarted thread.
 * [looper] may wait after [start], so Bootstrap performs acquisition off the caller thread.
 * A [handler] targets the supplied Looper. The lane owner manages thread retirement.
 */
internal interface HandlerThreadPlatform {
    fun newThread(name: String): HandlerThread

    fun start(thread: HandlerThread)

    fun looper(thread: HandlerThread): Looper?

    fun handler(looper: Looper): Handler
}
