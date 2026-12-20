package io.screenstream.capture.internal.runtime

/** Retains relative delays and lets a test enter a specific timer independently of the elapsed clock. */
internal class ManualDelayedEntryScheduler(
    initialOutcome: DispatchOutcome = DispatchOutcome.Accept,
    threadName: String = "Capture-Test-Deadline",
    afterOutcomeSelected: ((Runnable) -> Unit)? = null,
) : DelayedEntryScheduler, AutoCloseable {
    internal class TaskHandle(task: Runnable, internal val delayNanos: Long) : ControlledTask(task)

    private val queue = ControlledTaskQueue<TaskHandle>(initialOutcome, threadName, 1, afterOutcomeSelected)

    override fun trySchedule(task: Runnable, delayNanos: Long): Boolean {
        require(delayNanos >= 0L) { "delayNanos must be non-negative" }
        return queue.submit(task) { TaskHandle(task, delayNanos) }
    }

    internal fun enqueue(outcome: DispatchOutcome) = queue.enqueue(outcome)

    internal fun enqueueReject() = enqueue(DispatchOutcome.Reject)

    internal fun enqueueThrow(failure: Exception) = enqueue(DispatchOutcome.Throw(failure))

    internal fun outcomes(): List<DispatchOutcome> = queue.outcomes()

    internal fun scheduledTasks(): List<TaskHandle> = queue.acceptedTasks()

    internal fun enter(handle: TaskHandle): Boolean = queue.enterExact(handle)

    internal fun enterNext(): TaskHandle? = queue.enterNext()

    override fun close() = queue.close()
}
