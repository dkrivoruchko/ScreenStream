package io.screenstream.capture.internal.runtime

/**
 * Submits tasks to a non-inline execution mechanism.
 *
 * Implementations must not wait for the task, must invoke each task at most once, and must never invoke it
 * reentrantly on the calling thread. An accepted task may enter on another thread before [tryDispatch] returns.
 * A `true` return establishes acceptance, and a `false` return rules out entry. A thrown exception establishes
 * neither; a guarded task such as a [SerialTaskSlot] attempt prevents its own body entry after that outcome.
 * Observe entry or task completion at its owning boundary.
 */
internal fun interface NonInlineDispatcher {
    fun tryDispatch(task: Runnable): Boolean
}

/**
 * Schedules tasks for non-inline entry after a relative monotonic delay in nanoseconds.
 *
 * A `true` return establishes placement. An accepted task may remain unentered or make no progress.
 * A `false` return rules out entry. If [trySchedule] throws, placement and entry are uncertain.
 * Check the actual deadline separately when the task enters.
 */
internal fun interface DelayedEntryScheduler {
    fun trySchedule(task: Runnable, delayNanos: Long): Boolean
}
