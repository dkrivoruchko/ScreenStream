package io.screenstream.capture.testutil

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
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
    val fallbackDispatcher = StandardTestDispatcher(testScheduler)
    var rejectedResume: Runnable? = null
    var faultReached = false
    val dispatcher = object : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if ((rejectedResume == null) && matchesPublication(state.value)) {
                rejectedResume = block
                beforeThrow()
                faultReached = true
                throw failure
            }
            fallbackDispatcher.dispatch(context, block)
        }
    }
    // Undispatched entry parks the collector before the target assignment.
    val collector = backgroundScope.launch(dispatcher, start = CoroutineStart.UNDISPATCHED) {
        state.collect { }
    }
    try {
        test()
        check(faultReached) { "The targeted state publication did not reach the dispatcher fault" }
    } finally {
        collector.cancel()
        // Release the rejected resume without relying on another Flow notification.
        rejectedResume?.run()
        withContext(NonCancellable) {
            withTimeout(1.seconds) { collector.join() }
        }
    }
}
