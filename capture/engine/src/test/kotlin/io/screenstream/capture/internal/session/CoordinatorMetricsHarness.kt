package io.screenstream.capture.internal.session

import io.screenstream.capture.ScreenCaptureSession
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.internal.capture.SessionCapturePlatform
import io.screenstream.capture.internal.metrics.ControllableMetricsSource
import io.screenstream.capture.internal.runtime.ControlledNonInlineDispatcher
import io.screenstream.capture.internal.runtime.ElapsedRealtimeClock
import io.screenstream.capture.internal.runtime.ManualDelayedEntryScheduler
import io.screenstream.capture.sink.RgbaSession

internal class CoordinatorMetricsHarness(
    source: ControllableMetricsSource,
    platform: SessionCapturePlatform,
    platformSdkInt: Int,
    executionClock: ElapsedRealtimeClock = { 0L },
    afterMetricsSuspensionPrepared: (() -> Unit)? = null,
    sinkSession: RgbaSession? = null,
) : AutoCloseable {
    // A blocked close must leave a worker free for independent Capture and sink progress.
    private val harness = SessionHarness(
        workerThreadCount = 2,
        platform = platform,
        platformSdkInt = platformSdkInt,
        metricsSource = source,
        executionClock = executionClock,
        afterMetricsSuspensionPrepared = afterMetricsSuspensionPrepared,
        sinkSession = sinkSession,
    )
    internal val delayedEntryScheduler: ManualDelayedEntryScheduler get() = harness.delayedEntryScheduler
    internal val session: ScreenCaptureSession get() = harness.session

    internal fun driveUntil(condition: () -> Boolean) = harness.driveImmediateWork(limit = DRIVE_LIMIT, until = condition)

    /** Leave any close or Capture work queued so the test can hold it independently. */
    internal fun processMetricsNotification() {
        check(harness.enterNextWorkerSuccessfully()) { "Metrics callback did not schedule its owner turn" }
        check(harness.enterNextControlTask()) { "Metrics owner did not request its Control turn" }
    }

    internal fun enterNextWorker(): ControlledNonInlineDispatcher.TaskHandle =
        checkNotNull(harness.enterNextWorker()) { "Expected a pending session worker task" }

    internal fun drainAcceptedWork() = harness.driveImmediateWork(limit = DRIVE_LIMIT)

    override fun close() {
        harness.use {
            if (session.state.value !is ScreenCaptureState.Terminal) {
                session.requestStop()
                driveUntil { session.state.value is ScreenCaptureState.Terminal }
            }
            drainAcceptedWork()
        }
    }

    private companion object {
        private const val DRIVE_LIMIT = 64
    }
}
