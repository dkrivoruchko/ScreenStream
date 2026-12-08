package io.screenstream.capture.testutil

import io.screenstream.capture.jpeg.internal.encoding.NonInlineDispatcher
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal sealed class DispatchOutcome {
    internal object Accept : DispatchOutcome()

    internal object Reject : DispatchOutcome()

    internal class Throw(internal val failure: Exception) : DispatchOutcome()
}

internal enum class DispatchAttemptKind {
    Accepted,
    Rejected,
    Thrown,
}

/** Keeps accepted work queued until the test explicitly schedules it on the worker. */
internal class ControlledNonInlineDispatcher : NonInlineDispatcher, AutoCloseable {
    /**
     * Completion covers the outer Runnable supplied by the component under test.
     * [awaitCompletion] returns any escaping failure and [awaitSuccessfulCompletion] rethrows it.
     */
    internal class TaskHandle internal constructor(internal val task: Runnable) {
        private val entry = CountDownLatch(1)
        private val completion = CountDownLatch(1)
        private var failure: Throwable? = null

        @Volatile
        internal var enteredThread: Thread? = null
            private set

        internal val completed: Boolean get() = completion.count == 0L

        internal fun awaitEntered(timeoutNanos: Long = DEFAULT_TIMEOUT_NANOS): Boolean = entry.awaitBounded(timeoutNanos)

        internal fun awaitCompleted(timeoutNanos: Long = DEFAULT_TIMEOUT_NANOS): Boolean = completion.awaitBounded(timeoutNanos)

        internal fun awaitCompletion(timeoutNanos: Long = DEFAULT_TIMEOUT_NANOS): Throwable? {
            check(awaitCompleted(timeoutNanos)) { "Worker task did not complete before the bounded wait expired" }
            return failure
        }

        internal fun awaitSuccessfulCompletion(timeoutNanos: Long = DEFAULT_TIMEOUT_NANOS) {
            awaitCompletion(timeoutNanos)?.let { throw it }
        }

        internal fun runOnWorker() {
            enteredThread = Thread.currentThread()
            entry.countDown()
            try {
                task.run()
            } catch (thrown: Throwable) {
                failure = thrown
            } finally {
                completion.countDown()
            }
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
            const val DEFAULT_TIMEOUT_NANOS = 5_000_000_000L
        }
    }

    internal class DispatchAttempt internal constructor(internal val kind: DispatchAttemptKind)

    private val monitor = Any()
    private val outcomes = ArrayDeque<DispatchOutcome>()
    private val attempts = ArrayList<DispatchAttempt>()
    private val acceptedTasks = ArrayDeque<TaskHandle>()
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ScreenCaptureEngine-Test-Worker").apply { isDaemon = true }
    }
    private var closed = false

    override fun tryDispatch(task: Runnable): Boolean = synchronized(monitor) {
        val outcome = if (closed) DispatchOutcome.Reject else outcomes.removeFirstOrNull() ?: DispatchOutcome.Accept
        val kind = when (outcome) {
            DispatchOutcome.Accept -> {
                acceptedTasks.addLast(TaskHandle(task))
                DispatchAttemptKind.Accepted
            }

            DispatchOutcome.Reject -> DispatchAttemptKind.Rejected
            is DispatchOutcome.Throw -> DispatchAttemptKind.Thrown
        }
        attempts += DispatchAttempt(kind)
        (outcome as? DispatchOutcome.Throw)?.let { throw it.failure }
        outcome === DispatchOutcome.Accept
    }

    internal fun enqueue(outcome: DispatchOutcome) = synchronized(monitor) {
        outcomes.addLast(outcome)
    }

    internal fun enqueueReject() = enqueue(DispatchOutcome.Reject)

    internal fun enqueueThrow(failure: Exception) = enqueue(DispatchOutcome.Throw(failure))

    internal fun dispatchAttempts(): List<DispatchAttempt> = synchronized(monitor) { attempts.toList() }

    internal fun unscheduledAcceptedTaskCount(): Int = synchronized(monitor) { acceptedTasks.size }

    internal fun scheduleNextAcceptedTask(): TaskHandle? = synchronized(monitor) {
        val next = acceptedTasks.firstOrNull() ?: return@synchronized null
        worker.execute(next::runOnWorker)
        acceptedTasks.removeFirst()
    }

    override fun close() {
        synchronized(monitor) {
            if (closed) return
            closed = true
            worker.shutdownNow()
        }
        try {
            check(worker.awaitTermination(5L, TimeUnit.SECONDS)) { "Worker did not terminate after shutdown" }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
