package io.screenstream.capture.internal.runtime

import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal sealed interface DispatchOutcome {
    data object Accept : DispatchOutcome
    data object Reject : DispatchOutcome
    class Throw(val failure: Throwable) : DispatchOutcome
}

internal enum class TaskState { Accepted, Queued, Entered, Completed, Failed }

/** Entry and completion describe only the outer runnable. Nested engine work has its own settlement. */
internal open class ControlledTask(private val task: Runnable) {
    private val entry = CountDownLatch(1)
    private val completion = CountDownLatch(1)

    @Volatile
    internal var enteredThread: Thread? = null
        private set

    @Volatile
    private var failure: Throwable? = null

    @Volatile
    internal var state = TaskState.Accepted

    internal val completed: Boolean get() = completion.count == 0L

    internal fun execute() {
        enteredThread = Thread.currentThread()
        state = TaskState.Entered
        entry.countDown()
        try {
            task.run()
        } catch (thrown: Throwable) {
            failure = thrown
        } finally {
            state = if (failure == null) TaskState.Completed else TaskState.Failed
            completion.countDown()
        }
    }

    internal fun awaitEntered(timeoutNanos: Long = DEFAULT_TIMEOUT_NANOS): Boolean = entry.awaitBounded(timeoutNanos)

    internal fun awaitCompletion(timeoutNanos: Long = DEFAULT_TIMEOUT_NANOS): Throwable? {
        check(completion.awaitBounded(timeoutNanos)) { "Worker task did not complete before the bounded wait expired" }
        return failure
    }

    internal fun awaitSuccessfulCompletion(timeoutNanos: Long = DEFAULT_TIMEOUT_NANOS) {
        awaitCompletion(timeoutNanos)?.let { throw it }
    }

    private fun CountDownLatch.awaitBounded(timeoutNanos: Long): Boolean {
        require(timeoutNanos > 0L) { "timeoutNanos must be positive" }
        return try {
            await(timeoutNanos, TimeUnit.NANOSECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private companion object {
        private const val DEFAULT_TIMEOUT_NANOS: Long = 5_000_000_000L
    }
}

/** Selection and recording are atomic. A task is only handed to the executor on explicit entry. */
internal class ControlledTaskQueue<T : ControlledTask>(
    private val initialOutcome: DispatchOutcome,
    threadName: String,
    workerThreadCount: Int,
    private val afterOutcomeSelected: ((Runnable) -> Unit)?,
) : AutoCloseable {
    private val gate = Any()
    private val script = ArrayDeque<DispatchOutcome>()
    private val attempts = mutableListOf<DispatchOutcome>()
    private val accepted = mutableListOf<T>()
    private val worker = Executors.newFixedThreadPool(workerThreadCount) { task ->
        Thread(task, threadName).apply { isDaemon = true }
    }
    private var closed = false

    fun enqueue(outcome: DispatchOutcome) = synchronized(gate) { script.addLast(outcome) }

    fun submit(task: Runnable, newHandle: () -> T): Boolean = synchronized(gate) {
        val outcome = if (closed) DispatchOutcome.Reject else script.removeFirstOrNull() ?: initialOutcome
        // Tests can stage competing submissions or a contract-violating entry before this attempt commits.
        afterOutcomeSelected?.invoke(task)
        attempts += outcome
        when (outcome) {
            DispatchOutcome.Accept -> {
                accepted += newHandle()
                true
            }

            DispatchOutcome.Reject -> false
            is DispatchOutcome.Throw -> throw outcome.failure
        }
    }

    fun outcomes(): List<DispatchOutcome> = synchronized(gate) { attempts.toList() }

    fun acceptedTasks(): List<T> = synchronized(gate) { accepted.toList() }

    fun pendingCount(): Int = synchronized(gate) { accepted.count { it.state == TaskState.Accepted } }

    fun enterNext(): T? = enter { accepted.firstOrNull { it.state == TaskState.Accepted } }

    fun enterExact(handle: T): Boolean = enter { handle.takeIf { it in accepted } } != null

    private fun enter(select: () -> T?): T? {
        val handle = synchronized(gate) {
            val selected = select() ?: return null
            if (selected.state != TaskState.Accepted) return null
            selected.state = TaskState.Queued
            selected
        }
        try {
            worker.execute(handle::execute)
        } catch (failure: RuntimeException) {
            synchronized(gate) {
                if (handle.state == TaskState.Queued) handle.state = TaskState.Accepted
            }
            throw failure
        }
        return handle
    }

    override fun close() {
        synchronized(gate) {
            if (closed) return
            closed = true
        }
        worker.shutdownAndAwaitTermination()
    }
}

internal fun ExecutorService.shutdownAndAwaitTermination() {
    shutdownNow()
    try {
        check(awaitTermination(5L, TimeUnit.SECONDS)) { "Controlled worker did not terminate" }
    } catch (failure: InterruptedException) {
        Thread.currentThread().interrupt()
        throw failure
    }
}
