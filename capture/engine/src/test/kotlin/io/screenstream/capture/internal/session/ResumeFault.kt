package io.screenstream.capture.internal.session

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds

/**
 * Throws from the selected StateFlow collector resume dispatch, after the targeted value is visible.
 * Arrange for the collector to be suspended awaiting an update when the targeted value is assigned.
 * An already queued resume can observe later values without another dispatch.
 */
internal suspend fun <T> TestScope.withStateCollectorDispatchFailure(
    state: StateFlow<T>,
    matchesPublication: (T) -> Boolean,
    beforeThrow: () -> Unit = {},
    failure: Exception = IllegalStateException("State collector dispatch failed"),
    test: suspend () -> Unit,
) {
    val fault = ResumeFault(failure, matches = { matchesPublication(state.value) }, beforeThrow = beforeThrow)
    // Undispatched entry parks the collector before the target assignment.
    val collector = backgroundScope.launch(fault.dispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
        state.collect { }
    }
    withResumeCleanup({ fault.cancelAndJoin(collector) }) {
        test()
        fault.checkReached()
    }
}

// Run every cleanup step even after cancellation, keeping the first failure as the test verdict.
internal suspend fun withResumeCleanup(vararg cleanup: suspend () -> Unit, body: suspend () -> Unit) {
    var failure = runCatching { body() }.exceptionOrNull()
    withContext(NonCancellable) {
        for (step in cleanup) {
            val next = runCatching { step() }.exceptionOrNull() ?: continue
            val primary = failure
            if (primary == null) failure = next else if (primary !== next) primary.addSuppressed(next)
        }
    }
    failure?.let { throw it }
}

internal class ResumeFault(
    private val failure: Throwable = IllegalStateException("Shutdown waiter resume failed"),
    private val matches: () -> Boolean = { true },
    private val beforeThrow: () -> Unit = {},
) {
    private var armed = true
    private var retained: Runnable? = null

    @Volatile
    private var reached = false

    fun dispatcher(scheduler: TestCoroutineScheduler): CoroutineDispatcher = object : CoroutineDispatcher() {
        private val fallback = StandardTestDispatcher(scheduler)

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            failIfArmed(context, block)
            fallback.dispatch(context, block)
        }
    }

    fun failIfArmed(context: CoroutineContext, resume: Runnable) {
        synchronized(this) {
            if (!armed || context[Job]?.isCancelled == true || !matches()) return
            armed = false
            retained = resume
        }
        beforeThrow()
        reached = true
        throw failure
    }

    fun checkReached() {
        check(reached) { "The expected resume fault was not injected: $failure" }
    }

    suspend fun cancelAndJoin(job: Job) {
        val resume = synchronized(this) {
            armed = false
            retained.also { retained = null }
        }
        withResumeCleanup(
            // CoroutineDispatcher assumes a rejected block never runs. This unsupported replay is
            // confined to teardown so the cancelled coroutine can finish without a new notification.
            { resume?.run() },
            { withTimeout(1.seconds) { job.join() } },
        ) {
            job.cancel()
        }
    }
}
