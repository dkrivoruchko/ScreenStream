package io.screenstream.capture.internal.runtime

import java.util.concurrent.atomic.AtomicReference

/**
 * A queue-less single-occupancy submission slot over a [NonInlineDispatcher].
 *
 * The exact attempt is installed before dispatch can expose it. The outer Runnable may enter on another
 * thread while dispatch is still returning. It waits for acceptance before running the task body. Reentrant
 * entry on the dispatching thread violates the dispatcher contract.
 *
 * A normal task-body return clears the slot before invoking `afterSlotReleased`. A throwing or nonreturning
 * body retains the slot. Once acceptance is published, entry and release may occur before [trySubmit] returns.
 * Rejection clears only the exact unaccepted attempt.
 */
internal class SerialTaskSlot(
    private val dispatcher: NonInlineDispatcher,
) {
    /** Immediate submission outcome for the execution slot. */
    internal sealed interface Submission {
        /** Dispatch was accepted. Task entry and return require separate evidence. */
        data object Accepted : Submission

        /** The exact slot is already reserved. */
        data object Occupied : Submission

        /** The dispatcher rejected the task. [cause] may contain its failure. */
        class Rejected(internal val cause: Exception?) : Submission
    }

    private class ContractViolation : IllegalStateException("NonInlineDispatcher invoked a task reentrantly on the calling thread")

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private class DispatchAttempt(
        private val task: () -> Unit,
        private val afterSlotReleased: () -> Unit,
        private val currentAttempt: AtomicReference<DispatchAttempt?>,
    ) : Runnable {
        private enum class Outcome { Pending, Accepted, Rejected, ContractViolation, }

        private val dispatchingThread: Thread = Thread.currentThread()
        private var outcome: Outcome = Outcome.Pending

        fun publishDispatchResult(accepted: Boolean): Boolean = publish(if (accepted) Outcome.Accepted else Outcome.Rejected)

        fun publishRejected(): Boolean = publish(Outcome.Rejected)

        private fun publish(resolved: Outcome): Boolean = synchronized(this) {
            check((resolved != Outcome.Pending) && (resolved != Outcome.ContractViolation))
            if (outcome == Outcome.ContractViolation) return@synchronized false
            check(outcome == Outcome.Pending)
            outcome = resolved
            (this as Object).notifyAll()
            true
        }

        override fun run() {
            var interrupted = false
            val resolved = synchronized(this) {
                if ((outcome == Outcome.Pending) && (Thread.currentThread() === dispatchingThread)) {
                    outcome = Outcome.ContractViolation
                    (this as Object).notifyAll()
                    return@synchronized outcome
                }
                while (outcome == Outcome.Pending) {
                    try {
                        (this as Object).wait()
                    } catch (_: InterruptedException) {
                        interrupted = true
                    }
                }
                outcome
            }
            if (interrupted) Thread.currentThread().interrupt()
            when (resolved) {
                Outcome.Accepted -> enterAndRelease()
                Outcome.Rejected, Outcome.ContractViolation -> return
                Outcome.Pending -> error("Dispatch outcome remained pending after wait")
            }
        }

        private fun enterAndRelease() {
            task()
            if (currentAttempt.compareAndSet(this, null)) afterSlotReleased()
        }
    }

    private val currentAttempt = AtomicReference<DispatchAttempt?>(null)

    internal fun trySubmit(task: () -> Unit, afterSlotReleased: () -> Unit = {}): Submission {
        val attempt = DispatchAttempt(task = task, afterSlotReleased = afterSlotReleased, currentAttempt = currentAttempt)
        if (!currentAttempt.compareAndSet(null, attempt)) return Submission.Occupied

        val accepted = try {
            dispatcher.tryDispatch(attempt)
        } catch (failure: Exception) {
            val published = attempt.publishRejected()
            currentAttempt.compareAndSet(attempt, null)
            if (!published) throw ContractViolation()
            return Submission.Rejected(failure)
        }
        if (!attempt.publishDispatchResult(accepted)) {
            currentAttempt.compareAndSet(attempt, null)
            throw ContractViolation()
        }
        if (accepted) return Submission.Accepted
        currentAttempt.compareAndSet(attempt, null)
        return Submission.Rejected(cause = null)
    }
}
