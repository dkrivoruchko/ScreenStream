package io.screenstream.capture.internal.session

import io.mockk.confirmVerified
import io.mockk.verify
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.sink.RecordingRgbaSession
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Verify the selected outcome and retirement before fallback cleanup can request a stop. */
internal suspend fun <T> withSessionBeforeBootstrap(
    sink: RecordingRgbaSession = RecordingRgbaSession(),
    afterWorkerDispatch: (Boolean) -> Unit = {},
    scenario: suspend (SessionHarness) -> T,
): T {
    return SessionHarness(sinkSession = sink, afterWorkerDispatch = afterWorkerDispatch).use { harness ->
        // Close in reverse order so a failed stop still drains workers and preserves the scenario failure.
        AutoCloseable { harness.drainWorkerTasks() }.use {
            AutoCloseable { harness.session.requestStop() }.use {
                val initialStats = harness.session.stats.value
                val result = scenario(harness)
                val outcome = assertIs<ScreenCaptureState.Terminal>(harness.session.state.value)
                harness.drainWorkerTasks()
                assertEquals(outcome, harness.session.assertPublishedShutdown())
                assertEquals(initialStats, harness.session.stats.value)
                assertEquals(0, harness.metricsSubscriptionCount())
                assertTrue(sink.preparations.isEmpty())
                assertEquals(0, sink.borrowAttempts)
                assertTrue(sink.submissions.isEmpty())
                assertEquals(1, sink.cutoffRequestCount)
                assertEquals(1, sink.closeRequestCount)
                verify(exactly = 1) { harness.projection().stop() }
                confirmVerified(harness.projection())
                result
            }
        }
    }
}
