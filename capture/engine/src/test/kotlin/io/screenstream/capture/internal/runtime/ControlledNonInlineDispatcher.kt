package io.screenstream.capture.internal.runtime

/** Retains accepted tasks in dispatch order until the test hands them to a worker. */
internal class ControlledNonInlineDispatcher(
    initialOutcome: DispatchOutcome = DispatchOutcome.Accept,
    threadName: String = "Capture-Test-Worker",
    workerThreadCount: Int = 1,
    afterOutcomeSelected: ((Runnable) -> Unit)? = null,
) : NonInlineDispatcher, AutoCloseable {
    internal class TaskHandle(task: Runnable) : ControlledTask(task)

    private val queue = ControlledTaskQueue<TaskHandle>(initialOutcome, threadName, workerThreadCount, afterOutcomeSelected)

    override fun tryDispatch(task: Runnable): Boolean = queue.submit(task) { TaskHandle(task) }

    internal fun enqueue(outcome: DispatchOutcome) = queue.enqueue(outcome)

    internal fun enqueueReject() = enqueue(DispatchOutcome.Reject)

    internal fun enqueueThrow(failure: Throwable) = enqueue(DispatchOutcome.Throw(failure))

    internal fun outcomes(): List<DispatchOutcome> = queue.outcomes()

    internal fun pendingCount(): Int = queue.pendingCount()

    /** Queues one accepted task. [TaskHandle.awaitEntered] observes actual worker entry. */
    internal fun enterNext(): TaskHandle? = queue.enterNext()

    override fun close() = queue.close()
}
