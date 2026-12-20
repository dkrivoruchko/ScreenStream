package io.screenstream.capture.internal.runtime

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper

/**
 * Posts to an existing [Handler] owned by the caller. Each post invokes its task at most once, never
 * reentrantly, and never waits for it. A successful post reports placement, and `false` rules out entry.
 * A thrown exception establishes neither. The caller correlates entry and interprets failures for its own boundary.
 *
 * Delayed posts use relative milliseconds on the uptime clock, which excludes deep sleep; callers recheck
 * elapsed realtime when handling the wake. Removal matches queued posts of the exact Runnable. A Runnable already
 * dequeued can still start or finish after removal.
 */
internal interface HandlerTaskPoster {
    fun post(handler: Handler, task: Runnable): Boolean

    fun postDelayed(handler: Handler, task: Runnable, delayMillis: Long): Boolean

    fun removeCallbacks(handler: Handler, task: Runnable)
}

/**
 * Construction and startup seam for session-owned lanes. [newThread] returns an unstarted thread.
 * [awaitLooper] may wait after [start], so Bootstrap performs acquisition off the caller thread.
 * The Handler returned by [newHandler] targets the supplied Looper. The lane owner manages thread retirement.
 */
internal interface HandlerThreadPlatform {
    fun newThread(name: String): HandlerThread

    fun start(thread: HandlerThread)

    fun awaitLooper(thread: HandlerThread): Looper?

    fun newHandler(looper: Looper): Handler
}
