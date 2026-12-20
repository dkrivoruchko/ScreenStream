package io.screenstream.capture.internal.metrics

import io.screenstream.capture.internal.runtime.ControlledNonInlineDispatcher
import java.lang.management.ManagementFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal const val METRICS_TIMEOUT_SECONDS = 5L

internal fun joinBounded(thread: Thread) {
    thread.join(TimeUnit.SECONDS.toMillis(METRICS_TIMEOUT_SECONDS))
    assertFalse(thread.isAlive, "Thread ${thread.name} did not finish")
}

internal fun ControlledNonInlineDispatcher.runNextMetricsTask() {
    val task = enterNext() ?: error("Expected an accepted metrics task")
    task.awaitSuccessfulCompletion()
}

internal fun ControlledNonInlineDispatcher.drainMetricsTasks() {
    repeat(16) {
        val task = enterNext() ?: return
        task.awaitSuccessfulCompletion()
    }
    check(pendingCount() == 0) { "Metrics work did not drain" }
}

/** Keeps the worker inside one platform operation and joins it even if the competing action fails. */
internal class HeldMetricsOperation(private val description: String) {
    private val entered = CountDownLatch(1)
    private val released = CountDownLatch(1)

    fun hold() {
        entered.countDown()
        assertTrue(released.await(METRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS), "$description was not released")
    }

    fun <T> whileHeld(dispatcher: ControlledNonInlineDispatcher, action: () -> T): T {
        val task = checkNotNull(dispatcher.enterNext()) { "No metrics task for $description" }
        try {
            assertTrue(entered.await(METRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS), "$description did not start")
            return action()
        } finally {
            released.countDown()
            task.awaitSuccessfulCompletion()
        }
    }
}

internal fun startMetricsClose(
    name: String,
    handle: AutoCloseable,
    failure: AtomicReference<Throwable?>,
    completed: CountDownLatch? = null,
): Thread = Thread(
    {
        try {
            handle.close()
        } catch (cause: Throwable) {
            failure.set(cause)
        } finally {
            completed?.countDown()
        }
    },
    name,
).apply {
    isDaemon = true
    start()
}

internal fun awaitCloseContention(waiter: Thread, owner: Thread) {
    val threads = ManagementFactory.getThreadMXBean()
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(METRICS_TIMEOUT_SECONDS)
    while (true) {
        val info = threads.getThreadInfo(waiter.threadId(), 0)
        if (info?.threadState == Thread.State.BLOCKED && info.lockOwnerId == owner.threadId()) return
        check(waiter.isAlive && (System.nanoTime() - deadline < 0L)) {
            "Contender did not block on the held cleanup lock"
        }
        Thread.yield()
    }
}
