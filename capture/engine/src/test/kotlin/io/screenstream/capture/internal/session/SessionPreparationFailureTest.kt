package io.screenstream.capture.internal.session

import android.os.Build
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.sink.InputFailure
import io.screenstream.capture.sink.RecordingRgbaSession
import io.screenstream.capture.sink.RgbaPreparation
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
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.TIRAMISU])
@LooperMode(LooperMode.Mode.PAUSED)
internal class SessionPreparationFailureTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    private val halfSize = FULL_SIZE_PARAMETERS.copy(outputSize = OutputSize.ScaleFactor(0.5))

    @Test
    fun failureFromDisplacedPreparationIsIgnoredAndCurrentFailureEndsTheRun() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        shutdownHarness(platform, sink = sink).useForShutdownTest { harness ->
            val session = harness.session
            val diagnostic = collectTerminalDiagnostic(session)
            try {
                startReadySession(harness, FULL_SIZE_PARAMETERS)
                val displaced = sink.preparations.single()
                assertTrue(session.tryUpdate(halfSize))
                harness.driveUntil {
                    (session.state.value as? ScreenCaptureState.Active)?.requestedParameters == halfSize
                }
                harness.drainAcceptedWork()
                val active = assertIs<ScreenCaptureState.Active>(session.state.value)
                val current = sink.preparations.last()

                displaced.reportLayoutFailure(InputFailure(ScreenCaptureProblem.InternalFailure))
                harness.drainAcceptedWork()
                assertEquals(active, session.state.value)
                platform.deliverSourceFrame(rgbaSeed = 107)
                harness.driveUntil { sink.submissions.isNotEmpty() }
                val fresh = sink.submissions.single()
                assertSubmittedRgba(fresh, active.outputInfo, seed = 107)

                // Explicit diagnostic causes can be broader than exceptions caught from sink hooks.
                val cause = Throwable("Installed layout exceeded storage capacity")
                current.reportLayoutFailure(InputFailure(ScreenCaptureProblem.ResourceExhausted, cause))
                harness.driveUntil { session.state.value is ScreenCaptureState.Failed }
                assertCaptureFailure(session, ScreenCaptureProblem.ResourceExhausted, halfSize, active.outputInfo)
                assertSame(cause, withTimeout(1.seconds) { diagnostic.await() }.cause)
                harness.drainAcceptedWork()
                session.assertPublishedShutdown()
            } finally {
                diagnostic.cancel()
            }
        }
    }

    @Test
    fun rejectedReplacementPreparationFailsCaptureWithoutSubmittingThePendingFrame() = runTest {
        val platform = CapturePlatformFixture()
        var replacement: RgbaPreparation? = null
        val sink = RecordingRgbaSession(prepareInput = { input, lend ->
            if (input.layout.widthPx == 4 && input.layout.heightPx == 3) {
                replacement = input
            } else {
                input.ready(lend)
            }
        })
        shutdownHarness(platform, sink = sink).useForShutdownTest { harness ->
            val session = harness.session
            startReadySession(harness, FULL_SIZE_PARAMETERS)
            val active = assertIs<ScreenCaptureState.Active>(session.state.value)
            val cause = IllegalStateException("Replacement sink input exceeds capacity")
            val diagnostic = collectTerminalDiagnostic(session)
            try {
                try {
                    assertTrue(session.tryUpdate(halfSize))
                    harness.drainAcceptedWork()
                    assertNotNull(replacement)
                    assertIs<ScreenCaptureState.Reconfiguring>(session.state.value)

                    // Drain the frame wake so rejection alone must wake Control.
                    platform.deliverSourceFrame(rgbaSeed = 109)
                    harness.drainAcceptedWork()
                    assertIs<ScreenCaptureState.Reconfiguring>(session.state.value)
                    assertEquals(0, sink.borrowAttempts)
                } finally {
                    replacement?.reject(InputFailure(ScreenCaptureProblem.ResourceExhausted, cause))
                }
                harness.drainAcceptedWork()

                assertCaptureFailure(session, ScreenCaptureProblem.ResourceExhausted, halfSize, active.outputInfo)
                assertSame(cause, withTimeout(1.seconds) { diagnostic.await() }.cause)
                assertTrue(sink.borrowed.isEmpty())
                assertTrue(sink.submissions.isEmpty())
                assertEquals(1, sink.closeRequestCount)
                session.assertPublishedShutdown()
            } finally {
                diagnostic.cancel()
            }
        }
    }
}
