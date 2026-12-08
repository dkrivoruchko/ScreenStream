package io.screenstream.capture.testutil

import io.screenstream.capture.internal.runtime.NonInlineDispatcher
import java.util.ArrayDeque

/**
 * Holds accepted test tasks until [runNext] or [drain] explicitly runs them on the invoking thread
 * outside the queue lock. Acceptance itself only enqueues.
 */
internal class QueuedNonInlineDispatcher : NonInlineDispatcher {
    private val gate: Any = Any()
    private val tasks: ArrayDeque<Runnable> = ArrayDeque()

    override fun tryDispatch(task: Runnable): Boolean {
        synchronized(gate) {
            tasks.addLast(task)
        }
        return true
    }

    internal fun runNext() {
        val task = synchronized(gate) {
            check(tasks.isNotEmpty()) { "No accepted task is pending" }
            tasks.removeFirst()
        }
        task.run()
    }

    internal fun drain() {
        repeat(MAX_DRAIN_ENTRIES) {
            val task = synchronized(gate) {
                if (tasks.isEmpty()) null else tasks.removeFirst()
            } ?: return
            task.run()
        }
        check(!hasPendingWork()) { "Metrics tasks did not drain within $MAX_DRAIN_ENTRIES entries" }
    }

    internal fun hasPendingWork(): Boolean = synchronized(gate) { tasks.isNotEmpty() }

    private companion object {
        const val MAX_DRAIN_ENTRIES = 16
    }
}
