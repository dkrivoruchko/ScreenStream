package io.screenstream.capture.sink

import android.os.Build
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.internal.session.FULL_SIZE_PARAMETERS
import io.screenstream.capture.internal.session.assertPublishedShutdown
import io.screenstream.capture.internal.session.requestStopAndDrainSession
import io.screenstream.capture.internal.session.shutdownHarness
import io.screenstream.capture.internal.session.startReadySession
import io.screenstream.capture.internal.session.useForShutdownTest
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.TIRAMISU])
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalCoroutinesApi::class)
internal class CaptureRevisionDiagnosticsTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    fun closedRevisionCanReportADiagnosticWithoutChangingTerminalValues() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        shutdownHarness(platform, sink = sink).useForShutdownTest { harness ->
            val session = harness.session
            startReadySession(harness, FULL_SIZE_PARAMETERS)
            harness.drainAcceptedWork()
            val revision = sink.inputChanges.filterIsInstance<CaptureInputChange.Active>().single().revision
            requestStopAndDrainSession(harness)
            session.assertPublishedShutdown()
            val terminal = assertIs<ScreenCaptureState.Stopped>(session.state.value)
            assertSame(CaptureRevision.Status.Closed, revision.status)
            val finalStats = session.stats.value
            val report = async(start = CoroutineStart.UNDISPATCHED) {
                session.diagnosticEvents.first { it.source == "TestSink" && it.eventName == "LateReport" }
            }

            val cause = IllegalStateException("Late sink failure")
            revision.reportDiagnostic("TestSink", "LateReport", "Reported after shutdown", cause)

            val event = withTimeout(1.seconds) { report.await() }
            assertSame(cause, event.cause)
            assertEquals("Reported after shutdown", event.message)
            harness.drainAcceptedWork()
            assertEquals(terminal, session.state.value)
            assertEquals(finalStats, session.stats.value)
        }
    }

    @Test
    fun activeRevisionDropsEmptyFieldsAndMessagesOverTheUtf16Limit() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        shutdownHarness(platform, sink = sink).useForShutdownTest { harness ->
            val session = harness.session
            startReadySession(harness, FULL_SIZE_PARAMETERS)
            harness.drainAcceptedWork()
            val revision = sink.inputChanges.filterIsInstance<CaptureInputChange.Active>().single().revision
            val active = assertIs<ScreenCaptureState.Active>(session.state.value)
            assertSame(CaptureRevision.Status.Active, revision.status)
            val stats = session.stats.value

            val maxLengthMessage = "\uD83D\uDE00".repeat(112)
            val atLimit = Triple("TestSink", "AtLimit", maxLengthMessage)
            val trailing = Triple("TestSink", "Trailing", "Last valid report")
            val received = mutableListOf<Triple<String, String, String>>()
            val collector = async(UnconfinedTestDispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
                session.diagnosticEvents.first { event ->
                    val report = Triple(event.source, event.eventName, event.message)
                    received += report
                    report == trailing
                }
            }
            try {
                val reports = listOf(
                    atLimit,
                    Triple("", "EmptySource", "Report with an empty source"),
                    Triple("TestSink", "", "Report with an empty event name"),
                    Triple("TestSink", "EmptyMessage", ""),
                    Triple("TestSink", "OverLimit", maxLengthMessage + "x"),
                    trailing,
                )
                for ((source, eventName, message) in reports) {
                    revision.reportDiagnostic(source, eventName, message, cause = null)
                    harness.drainAcceptedWork()
                    runCurrent()
                }
                withTimeout(1.seconds) { collector.await() }
                harness.drainAcceptedWork()
                assertEquals(listOf(atLimit, trailing), received)
                assertEquals(active, session.state.value)
                assertEquals(stats, session.stats.value)
            } finally {
                collector.cancelAndJoin()
            }
        }
    }
}
