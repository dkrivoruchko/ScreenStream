package io.screenstream.capture.internal.session

import android.os.Build
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.internal.capture.SessionCapturePlatform
import io.screenstream.capture.internal.capture.UnopenedCapturePlatform
import io.screenstream.capture.sink.RecordingRgbaSession
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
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
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
internal class SessionStartupFailureTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun cropRemovingAllPixelsFailsStartupBeforeCaptureOpens() = runTest {
        assertStartupFailure(
            ScreenCaptureProblem.InvalidRequest,
            ScreenCaptureParameters(crop = CropInsetsPx(left = 8, top = 0, right = 0, bottom = 0)),
        )
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun unaddressableRgbaRowFailsStartupBeforeCaptureOpens() = runTest {
        assertStartupFailure(
            ScreenCaptureProblem.ResourceExhausted,
            ScreenCaptureParameters(outputSize = OutputSize.TargetSize(Int.MAX_VALUE, 1, OutputSize.ContentMode.Stretch)),
            metrics = CaptureMetrics(widthPx = 1, heightPx = 1, densityDpi = 320),
        )
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun unavailableMetricsAtCompletionFailStartupBeforeCaptureOpens() = runTest {
        assertStartupFailure(
            ScreenCaptureProblem.CaptureUnavailable,
            ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0)),
            metrics = null,
        ) { harness ->
            harness.driveUntil { harness.metricsSubscriptionCount() == 1 }
            harness.completeMetrics()
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun glCapacityDenialAfterAuthoritativeResizeFailsStartupWithoutSuspension() = runTest {
        val platform = CapturePlatformFixture()
        assertStartupFailure(
            ScreenCaptureProblem.ResourceExhausted,
            ScreenCaptureParameters(outputSize = OutputSize.TargetSize(4_097, 1, OutputSize.ContentMode.Stretch)),
            platform = platform,
        ) { harness ->
            harness.driveUntil(platform::initialVirtualDisplayReturned)
            platform.deliverCapturedContentResize(8, 6)
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun TestScope.assertStartupFailure(
        problem: ScreenCaptureProblem,
        parameters: ScreenCaptureParameters,
        metrics: CaptureMetrics? = CaptureMetrics(8, 6, 320),
        platform: SessionCapturePlatform = UnopenedCapturePlatform(),
        beforeFailure: (SessionHarness) -> Unit = {},
    ) {
        val sink = RecordingRgbaSession()
        val harness = SessionHarness(platform = platform, metrics = metrics, platformSdkInt = Build.VERSION.SDK_INT, sinkSession = sink)
        harness.useForShutdownTest {
            // The eager collector observes intermediate values in this serialized schedule only.
            val states = CopyOnWriteArrayList<ScreenCaptureState>()
            val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                harness.session.state.collect(states::add)
            }
            val start = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { harness.session.start(parameters) }.exceptionOrNull()
            }
            try {
                beforeFailure(harness)
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Failed }
                assertSame(problem, assertIs<ScreenCaptureException>(start.await()).problem)
                val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
                assertSame(problem, failed.problem)
                assertEquals(parameters, failed.requestedParameters)
                assertNull(failed.lastOutputInfo)
                assertEquals(failed, states.last())
                assertTrue(states.none { it is ScreenCaptureState.Running }, states.toString())
                assertEquals(ScreenCaptureStats.EMPTY, harness.session.stats.value)
                assertTrue(sink.preparations.isEmpty())
                assertEquals(failed, harness.drainAndAwaitShutdown())
            } finally {
                collector.cancelAndJoin()
            }
        }
        if (platform is UnopenedCapturePlatform) platform.verifyNoCaptureOpened()
        assertEquals(1, platform.projectionStopReturnCount())
    }
}
