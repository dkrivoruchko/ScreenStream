package io.screenstream.capture.internal.runtime

/**
 * Outer Runnable of one dispatch attempt. It runs `enter` only on acceptance, and an entry on another thread before
 * [resolve] waits for the outcome. Same-thread entry before the outcome is a contract violation: it never runs
 * `enter`, and [resolve] then returns `false`.
 */
@Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
internal class DispatchAttempt(private val enter: (DispatchAttempt) -> Unit) : Runnable {
    private enum class Outcome { Pending, Accepted, Rejected, ContractViolation, }

    private val dispatchingThread = Thread.currentThread()
    private var outcome = Outcome.Pending

    fun resolve(accepted: Boolean): Boolean = synchronized(this) {
        if (outcome === Outcome.ContractViolation) return@synchronized false
        check(outcome === Outcome.Pending)
        outcome = if (accepted) Outcome.Accepted else Outcome.Rejected
        (this as Object).notifyAll()
        true
    }

    override fun run() {
        var interrupted = false
        val accepted = synchronized(this) {
            if ((outcome === Outcome.Pending) && (Thread.currentThread() === dispatchingThread)) {
                outcome = Outcome.ContractViolation
                (this as Object).notifyAll()
                return@synchronized false
            }
            while (outcome === Outcome.Pending) {
                try {
                    (this as Object).wait()
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            outcome === Outcome.Accepted
        }
        if (interrupted) Thread.currentThread().interrupt()
        if (accepted) enter(this)
    }
}
