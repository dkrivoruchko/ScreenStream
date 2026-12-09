package io.screenstream.capture.internal.session

import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.sink.CaptureInputChange
import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.sink.RecordingRgbaSession
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.yield
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Drives startup to its Ready result. The current state can already have changed when the caller resumes. */
internal suspend fun startReadySession(
    harness: SessionHarness,
    parameters: ScreenCaptureParameters,
): ScreenCaptureStart = coroutineScope {
    val start = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
        harness.session.start(parameters)
    }
    repeat(32) {
        if (start.isCompleted) return@coroutineScope start.await()
        val progressed = harness.enterImmediateRound { start.isCompleted }
        // An active Unconfined event loop can queue the caller's resume.
        yield()
        check(progressed || start.isCompleted) { "Session became idle before start returned" }
    }
    check(start.isCompleted) { "Start did not return within the bounded session drive" }
    start.await()
}.also { assertEquals(ScreenCaptureStart.Ready, it) }

/** Drives terminal publication before draining immediate work. A shutdown receipt requires awaitStopped. */
internal fun requestStopAndDrainSession(harness: SessionHarness) {
    harness.session.requestStop()
    driveControlAndCaptureUntil(harness) { harness.session.state.value is ScreenCaptureState.Terminal }
    harness.drainAcceptedWork()
}

/** Worker and delayed-task entry remain under the test's control. */
internal fun driveControlAndCaptureUntil(harness: SessionHarness, condition: () -> Boolean) =
    harness.driveImmediateWork(includeWorker = false, until = condition)

internal fun RecordingRgbaSession.announcedRevision(): CaptureRevision =
    assertIs<CaptureInputChange.Active>(inputChanges.last()).revision
