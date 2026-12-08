package io.screenstream.capture.jpeg.internal

import io.screenstream.capture.jpeg.internal.encoding.NonInlineDispatcher
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/** Shared workers for codec tasks, consumer delivery, and stats publication. */
internal object JpegWorkers : Executor, NonInlineDispatcher {
    private val pool = Executors.newCachedThreadPool { task ->
        Thread(task, "ScreenCaptureJpeg-Worker").apply { isDaemon = true }
    }

    override fun execute(task: Runnable) = pool.execute(task)

    override fun tryDispatch(task: Runnable): Boolean = try {
        execute(task)
        true
    } catch (_: RejectedExecutionException) {
        false
    }
}
