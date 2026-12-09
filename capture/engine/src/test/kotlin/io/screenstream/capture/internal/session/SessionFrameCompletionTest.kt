package io.screenstream.capture.internal.session

import android.os.Build
import io.screenstream.capture.FrameRate
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureDiagnosticEvent
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureSession
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.internal.capture.assertSyntheticRgba
import io.screenstream.capture.sink.CaptureInputChange
import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.sink.Handback
import io.screenstream.capture.sink.InputFailure
import io.screenstream.capture.sink.RecordingRgbaSession
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.TIRAMISU])
@LooperMode(LooperMode.Mode.PAUSED)
internal class SessionFrameCompletionTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    private val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
    private val updated = parameters.copy(frameRate = FrameRate.MaxFps(15))

    @Test
    fun earlyCompletionWithAnImmediateReturnFailsEvenAfterAnUpdate() = runTest {
        checkCompletionWithoutDeferral(throwAfterReport = false)
    }

    @Test
    fun throwAfterDuplicateEarlyCompletionsPreventsCloseEvenAfterAnUpdate() = runTest {
        checkCompletionWithoutDeferral(throwAfterReport = true)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun TestScope.checkCompletionWithoutDeferral(throwAfterReport: Boolean) {
        val platform = CapturePlatformFixture()
        val submitFailure = IllegalStateException("Submit threw after reporting completion")
        var statusAfterUpdate: CaptureRevision.Status? = null
        lateinit var session: ScreenCaptureSession
        val sink = RecordingRgbaSession(submitInput = { submitted ->
            submitted.frame.completeAndInvalidateReadiness()
            assertTrue(session.tryUpdate(updated))
            statusAfterUpdate = submitted.revision.status
            if (throwAfterReport) {
                submitted.frame.complete()
                throw submitFailure
            }
            Handback.Done
        })
        withFrameSession(platform, sink, parameters) { harness ->
            session = harness.session
            val diagnostics = CopyOnWriteArrayList<ScreenCaptureDiagnosticEvent>()
            val observer = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                session.diagnosticEvents.collect { diagnostics += it }
            }
            try {
                platform.deliverSourceFrame(29)
                val failed = assertIs<ScreenCaptureState.Failed>(harness.drainAndAwaitShutdown())
                assertEquals(ScreenCaptureProblem.InternalFailure, failed.problem)
                assertEquals(updated, failed.requestedParameters)
                if (throwAfterReport) assertTrue(diagnostics.any { it.cause === submitFailure })
                assertEquals(ScreenCaptureStats.create(1L, Duration.ZERO, 0L, 1L), session.stats.value)
                val submitted = sink.submissions.single()
                assertSame(sink.borrowed.single(), submitted.loan)
                assertSyntheticRgba(submitted.copyPixels(), 8, 6, 29)
                assertTrue(sink.discarded.isEmpty())
                assertTrue(sink.inputChanges.none { it is CaptureInputChange.Paused })
                assertEquals(1, sink.preparedLayouts.size)
                assertEquals(CaptureRevision.Status.Obsolete, statusAfterUpdate)
                assertEquals(if (throwAfterReport) 0 else 1, sink.closeRequestCount)
            } finally {
                observer.cancel()
            }
        }
    }

    @Test
    fun stopDuringSubmitCountsPrematureCompletionAndIgnoresLateFailure() = runTest {
        val platform = CapturePlatformFixture()
        lateinit var session: ScreenCaptureSession
        val sink = RecordingRgbaSession(submitInput = { submitted ->
            session.requestStop()
            submitted.frame.completeAndInvalidateReadiness()
            Handback.Done
        })
        withFrameSession(platform, sink, parameters) { harness ->
            session = harness.session
            platform.deliverSourceFrame(31)
            val terminal = assertIs<ScreenCaptureState.Stopped>(harness.drainAndAwaitShutdown())
            assertEquals(ScreenCaptureStopReason.Requested, terminal.reason)
            val stats = session.stats.value
            assertEquals(ScreenCaptureStats.create(1L, Duration.ZERO, 0L, 1L), stats)

            val submitted = sink.submissions.single()
            submitted.frame.complete(InputFailure(ScreenCaptureProblem.ResourceExhausted))
            harness.drainAcceptedWork()
            assertEquals(terminal, session.state.value)
            assertEquals(stats, session.stats.value)
            assertSame(sink.borrowed.single(), submitted.loan)
            assertTrue(sink.discarded.isEmpty())
            assertTrue(sink.inputChanges.none { it is CaptureInputChange.Paused })
        }
    }

    @Test
    fun duplicateCompletionBeforeDeferredReturnFailsWithoutAddingADrop() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession(submitInput = { submitted ->
            submitted.frame.complete()
            submitted.frame.complete()
            Handback.Deferred
        })
        withFrameSession(platform, sink, parameters) { harness ->
            platform.deliverSourceFrame(89)
            val failed = assertIs<ScreenCaptureState.Failed>(harness.drainAndAwaitShutdown())
            assertEquals(ScreenCaptureProblem.InternalFailure, failed.problem)
            assertEquals(ScreenCaptureStats.create(1L, Duration.ZERO, 0L, 0L), harness.session.stats.value)
            assertSame(sink.borrowed.single(), sink.submissions.single().loan)
            assertTrue(sink.discarded.isEmpty())
        }
    }
}
