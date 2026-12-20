package io.screenstream.capture.internal.session

import android.os.Build
import io.mockk.every
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureSession
import io.screenstream.capture.ScreenCaptureShutdownException
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.internal.capture.SessionCapturePlatform
import io.screenstream.capture.internal.capture.assertSyntheticRgba
import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.sink.RecordingRgbaSession
import io.screenstream.capture.sink.RgbaSession
import io.screenstream.capture.sink.RgbaSubmission
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Cleanup is deliberately separate from every assertion about passive shutdown. */
internal inline fun SessionHarness.useForShutdownTest(test: (SessionHarness) -> Unit) {
    use { harness ->
        AutoCloseable { requestStopAndDrainSession(harness) }.use { test(harness) }
    }
}

internal suspend fun ScreenCaptureSession.assertPublishedShutdown(): ScreenCaptureState.Terminal {
    val outcome = withTimeout(1.seconds) { awaitStopped() }
    assertEquals(state.value, outcome)
    return outcome
}

internal suspend fun ScreenCaptureSession.assertShutdownFailure(
    expected: ScreenCaptureState.Terminal?,
    injected: Throwable? = null,
    previous: ScreenCaptureShutdownException? = null,
): ScreenCaptureShutdownException {
    val failure = assertFailsWith<ScreenCaptureShutdownException> { withTimeout(1.seconds) { awaitStopped() } }
    assertEquals(expected, failure.outcome)
    val cause = assertIs<ScreenCaptureException>(failure.cause)
    assertEquals(ScreenCaptureProblem.InternalFailure, cause.problem)
    if (injected != null) {
        assertTrue(generateSequence<Throwable>(cause) { it.cause }.any { it === injected }, "Missing shutdown cause: $injected")
    }
    if (previous != null) {
        assertNotSame(previous, failure)
        assertSame(previous.cause, cause)
        assertEquals(previous.outcome, failure.outcome)
    }
    return failure
}

internal fun observeControlQuit(harness: SessionHarness): Deferred<Unit> {
    val quit = CompletableDeferred<Unit>()
    every { harness.controlThread().quitSafely() } answers {
        quit.complete(Unit)
        true
    }
    return quit
}

/** The simulated SDK determines projection, target replacement and color checks. */
internal fun shutdownHarness(
    platform: SessionCapturePlatform,
    delayedControlOutcome: SessionHarness.DelayedControlOutcome = SessionHarness.DelayedControlOutcome.FailFast,
    sink: RgbaSession = RecordingRgbaSession(),
    metrics: CaptureMetrics = CaptureMetrics(8, 6, 320),
): SessionHarness = SessionHarness(
    platform = platform,
    delayedControlOutcome = delayedControlOutcome,
    metrics = metrics,
    platformSdkInt = Build.VERSION.SDK_INT,
    sinkSession = sink,
)

/** Leave Capture and worker retirement pending while Control publishes the terminal state. */
internal fun driveControlOnlyUntilTerminal(harness: SessionHarness, limit: Int = 32) {
    repeat(limit) {
        if (harness.session.state.value is ScreenCaptureState.Terminal) return
        check(harness.enterNextControlTask()) { "Control became idle before terminal publication" }
    }
    check(harness.session.state.value is ScreenCaptureState.Terminal) {
        "Control did not publish a terminal state within $limit turns"
    }
}

internal fun assertSubmittedRgba(submission: RgbaSubmission, expectedOutput: CaptureOutputInfo, seed: Int) {
    assertEquals(expectedOutput, submission.revision.outputInfo)
    assertSame(CaptureRevision.Status.Active, submission.statusAtSubmit)
    val size = expectedOutput.finalImageSize
    assertSyntheticRgba(submission.copyPixels(), size.widthPx, size.heightPx, seed)
}

internal fun assertFailedShutdownResult(
    result: Result<ScreenCaptureState.Terminal>,
    outcome: ScreenCaptureState.Terminal?,
): ScreenCaptureShutdownException {
    val failure = assertIs<ScreenCaptureShutdownException>(result.exceptionOrNull())
    assertEquals(outcome, failure.outcome)
    assertEquals(ScreenCaptureProblem.InternalFailure, assertIs<ScreenCaptureException>(failure.cause).problem)
    return failure
}

internal val FULL_SIZE_PARAMETERS = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
