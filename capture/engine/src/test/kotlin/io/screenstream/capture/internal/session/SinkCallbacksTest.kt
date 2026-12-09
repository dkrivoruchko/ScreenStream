package io.screenstream.capture.internal.session

import io.screenstream.capture.ScreenCaptureDiagnosticEvent
import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.sink.testOutput
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

internal class SinkCallbacksTest {
    @Test
    fun obsoleteRevisionAfterFreezeDropsMalformedDiagnosticsAndAccepts224Utf16Units() = runTest {
        val fixture = SinkBindingFixture(LayoutTrackingSession())
        val revision = fixture.binding.newRevision(1L, testOutput())
        fixture.retire(settledRevision = 2L)
        fixture.drainClose()
        assertSame(CaptureRevision.Status.Obsolete, revision.status)
        val events = mutableListOf<ScreenCaptureDiagnosticEvent>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            fixture.observations.diagnosticEvents.collect(events::add)
        }

        val boundary = "a".repeat(222) + "\uD83D\uDFE2"
        revision.reportDiagnostic("", "test", "empty source", null)
        revision.reportDiagnostic("sink", "", "empty name", null)
        revision.reportDiagnostic("sink", "test", "", null)
        revision.reportDiagnostic("sink", "test", boundary + "x", null)
        revision.reportDiagnostic("sink", "test", boundary, null)
        testScheduler.runCurrent()

        val accepted = events.single()
        assertEquals("sink", accepted.source)
        assertEquals("test", accepted.eventName)
        assertEquals(boundary, accepted.message)
    }
}
