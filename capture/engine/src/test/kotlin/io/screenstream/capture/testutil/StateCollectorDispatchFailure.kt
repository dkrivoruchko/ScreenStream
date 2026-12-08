package io.screenstream.capture.testutil

import io.screenstream.capture.ScreenCaptureState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlin.coroutines.CoroutineContext

/** Throws from the selected StateFlow collector resume dispatch, after the targeted value is visible. */
internal suspend fun TestScope.withStateCollectorDispatchFailure(
    state: StateFlow<ScreenCaptureState>,
    matchesPublication: (ScreenCaptureState) -> Boolean,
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
        collector.join()
    }
}
