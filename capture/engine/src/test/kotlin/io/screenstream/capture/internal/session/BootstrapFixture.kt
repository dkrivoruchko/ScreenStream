package io.screenstream.capture.internal.session

import android.os.Build
import android.os.Looper
import io.mockk.verify
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.internal.capture.SessionCapturePlatform
import io.screenstream.capture.internal.session.SessionHarness.BootstrapFault
import io.screenstream.capture.internal.session.SessionHarness.BootstrapMode
import io.screenstream.capture.sink.RecordingRgbaSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

internal class BootstrapFixture<P : SessionCapturePlatform>(val platform: P) {
    val sink = RecordingRgbaSession()

    fun harness(
        workerThreadCount: Int = 1,
        bootstrapFault: BootstrapFault = BootstrapFault.None,
        bootstrapMode: BootstrapMode = BootstrapMode.ImmediateMetrics,
        laneLooperToken: Looper? = null,
        afterWorkerDispatch: (Boolean) -> Unit = {},
    ) = SessionHarness(
        workerThreadCount = workerThreadCount,
        bootstrapFault = bootstrapFault,
        bootstrapMode = bootstrapMode,
        laneLooperToken = laneLooperToken,
        metrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320),
        // The API 33 branch can become ready from metrics alone, without a resize notification.
        platformSdkInt = Build.VERSION_CODES.TIRAMISU,
        platform = platform,
        sinkSession = sink,
        afterWorkerDispatch = afterWorkerDispatch,
    )

    fun assertNoCaptureSetup() {
        platform.verifyNoCaptureOpened()
        assertTrue(sink.preparations.isEmpty())
        assertTrue(sink.borrowed.isEmpty())
        assertTrue(sink.submissions.isEmpty())
    }

    fun assertRetired() {
        assertEquals(1, platform.projectionStopCount())
        assertEquals(1, platform.projectionStopReturnCount())
        assertEquals(1, sink.cutoffRequestCount)
        assertEquals(1, sink.closeRequestCount)
    }
}

internal val bootstrapParameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))

internal fun CoroutineScope.beginBootstrapStart(harness: SessionHarness): Deferred<Result<ScreenCaptureStart>> =
    async(start = CoroutineStart.UNDISPATCHED) {
        runCatching { harness.session.start(bootstrapParameters) }
    }

internal suspend fun assertBootstrapFailed(
    harness: SessionHarness,
    start: Deferred<Result<ScreenCaptureStart>>,
    cause: Throwable? = null,
): ScreenCaptureState.Failed {
    val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
    assertEquals(ScreenCaptureProblem.InternalFailure, failed.problem)
    assertEquals(bootstrapParameters, failed.requestedParameters)
    assertNull(failed.lastOutputInfo)
    val failure = assertIs<ScreenCaptureException>(withTimeout(1.seconds) { start.await() }.exceptionOrNull())
    assertEquals(ScreenCaptureProblem.InternalFailure, failure.problem)
    // Bootstrap creates an exception for a null Looper or a false post. A thrown exception must survive unchanged.
    if (cause == null) assertIs<IllegalStateException>(failure.cause) else assertSame(cause, failure.cause)
    assertEquals(failed, withTimeout(1.seconds) { harness.session.awaitStopped() })
    return failed
}

internal suspend fun assertBootstrapStopped(
    harness: SessionHarness,
    start: Deferred<Result<ScreenCaptureStart>>,
): ScreenCaptureState.Stopped {
    val stopped = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
    assertEquals(ScreenCaptureStopReason.Requested, stopped.reason)
    assertEquals(bootstrapParameters, stopped.requestedParameters)
    assertNull(stopped.lastOutputInfo)
    assertEquals(ScreenCaptureStart.Stopped, withTimeout(1.seconds) { start.await() }.getOrThrow())
    assertEquals(stopped, withTimeout(1.seconds) { harness.session.awaitStopped() })
    return stopped
}

internal fun SessionHarness.verifyLaneQuitRequests(controlCreated: Boolean, captureCreated: Boolean) {
    val control = controlThread()
    val capture = captureThread()
    verify(exactly = if (controlCreated) 1 else 0) { control.quitSafely() }
    verify(exactly = if (captureCreated) 1 else 0) { capture.quitSafely() }
}
