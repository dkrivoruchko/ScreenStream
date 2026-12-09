package io.screenstream.capture.internal.runtime

import java.util.concurrent.atomic.AtomicReference

/**
 * A queue-less single-occupancy submission slot over a [NonInlineDispatcher].
 *
 * The exact attempt is installed before dispatch can expose it. The outer Runnable may enter on another
 * thread while dispatch is still returning. It waits for the dispatch outcome and runs the task body only on
 * acceptance. Reentrant entry on the dispatching thread violates the dispatcher contract.
 *
 * A normal task-body return clears the slot before invoking `afterSlotReleased`. A throwing or nonreturning
 * body retains the slot. Once acceptance is published, entry and release may occur before [trySubmit] returns.
 * Unless reentrant entry already violated the dispatcher contract, a `false` return or a thrown [Exception] from
 * dispatch is rejection: it clears only the exact unaccepted attempt, and the body never enters even if the
 * dispatcher later runs the outer Runnable. Any other throwable from dispatch also clears that attempt without
 * body entry and escapes unchanged, even after reentrant entry.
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

    private val currentAttempt = AtomicReference<DispatchAttempt?>(null)

    internal fun trySubmit(task: () -> Unit, afterSlotReleased: () -> Unit = {}): Submission {
        val attempt = DispatchAttempt { enteredAttempt ->
            task()
            if (currentAttempt.compareAndSet(enteredAttempt, null)) afterSlotReleased()
        }
        if (!currentAttempt.compareAndSet(null, attempt)) return Submission.Occupied

        val accepted = try {
            dispatcher.tryDispatch(attempt)
        } catch (failure: Throwable) {
            val published = attempt.resolve(accepted = false)
            currentAttempt.compareAndSet(attempt, null)
            if (failure !is Exception) throw failure
            if (!published) throw ContractViolation()
            return Submission.Rejected(failure)
        }
        if (!attempt.resolve(accepted)) {
            currentAttempt.compareAndSet(attempt, null)
            throw ContractViolation()
        }
        if (accepted) return Submission.Accepted
        currentAttempt.compareAndSet(attempt, null)
        return Submission.Rejected(cause = null)
    }
}
