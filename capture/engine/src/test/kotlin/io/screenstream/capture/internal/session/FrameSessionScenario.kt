package io.screenstream.capture.internal.session

import android.os.Build
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.sink.BorrowResult
import io.screenstream.capture.sink.RgbaLoan
import io.screenstream.capture.sink.RgbaPreparation
import io.screenstream.capture.sink.RgbaSession
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** Starts an 8×6 capture through the registered projection callbacks on the configured Android version. */
internal suspend fun withFrameSession(
    platform: CapturePlatformFixture,
    sink: RgbaSession,
    parameters: ScreenCaptureParameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0)),
    delayedControlOutcome: SessionHarness.DelayedControlOutcome = SessionHarness.DelayedControlOutcome.FailFast,
    startTimeNanos: Long = 0L,
    workerThreadCount: Int = 1,
    exercise: suspend (SessionHarness) -> Unit,
) {
    val harness = SessionHarness(
        platform = platform,
        sinkSession = sink,
        platformSdkInt = Build.VERSION.SDK_INT,
        metrics = CaptureMetrics(8, 6, 320),
        delayedControlOutcome = delayedControlOutcome,
        workerThreadCount = workerThreadCount,
    )
    var observed: ScreenCaptureState.Terminal? = null
    harness.useForShutdownTest {
        // The session is created at time zero. Startup may occur later.
        harness.clock.setDefaultNanos(startTimeNanos)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            coroutineScope {
                val start = async(start = CoroutineStart.UNDISPATCHED) { harness.session.start(parameters) }
                harness.driveUntil(platform::initialVirtualDisplayReturned)
                platform.deliverCapturedContentResize(widthPx = 8, heightPx = 6)
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Active }
                assertEquals(ScreenCaptureStart.Ready, withTimeout(5.seconds) { start.await() })
            }
        } else {
            startReadySession(harness, parameters)
        }
        harness.drainAcceptedWork()
        assertIs<ScreenCaptureState.Active>(harness.session.state.value)
        exercise(harness)
        observed = harness.session.state.value as? ScreenCaptureState.Terminal
    }
    val outcome = harness.session.assertPublishedShutdown()
    if (observed != null) {
        assertEquals(observed, outcome)
    } else {
        assertEquals(ScreenCaptureStopReason.Requested, assertIs<ScreenCaptureState.Stopped>(outcome).reason)
    }
}

/** The test has already triggered shutdown. Never initiate it while checking the outcome. */
internal suspend fun SessionHarness.drainAndAwaitShutdown(): ScreenCaptureState.Terminal {
    drainAcceptedWork()
    return session.assertPublishedShutdown()
}

/** Snapshot on entry to discard, while the sink still has the returned buffer. */
internal fun RgbaLoan.copyDiscardedPixels(): ByteArray {
    val bytes = buffer.duplicate()
    return ByteArray(bytes.remaining()).also { bytes.get(it) }
}

internal class HeldPreparation {
    private var report: (() -> Unit)? = null

    fun hold(preparation: RgbaPreparation, lend: () -> BorrowResult) {
        check(report == null) { "Another preparation is still pending" }
        report = { preparation.ready(lend) }
    }

    fun ready() {
        val complete = checkNotNull(report) { "No preparation is pending" }
        report = null
        complete()
    }

    fun releaseIfHeld() {
        if (report != null) ready()
    }
}
