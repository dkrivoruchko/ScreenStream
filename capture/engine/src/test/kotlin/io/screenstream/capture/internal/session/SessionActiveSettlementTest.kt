package io.screenstream.capture.internal.session

import android.os.Build
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.ImageSize
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.internal.capture.assertSyntheticRgba
import io.screenstream.capture.internal.metrics.ControllableMetricsSource
import io.screenstream.capture.internal.runtime.ControlledNonInlineDispatcher
import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.sink.RecordingRgbaSession
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.N])
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal class SessionActiveSettlementTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    private val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
    private val metrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320)

    @Test
    fun frozenMetricsAllowStartupWhileCloseIsBlockedAndFramesAfterClose() = runTest {
        val closeEntered = CountDownLatch(1)
        val allowCloseReturn = CountDownLatch(1)
        val source = ControllableMetricsSource {
            closeEntered.countDown()
            assertTrue(allowCloseReturn.await(5L, TimeUnit.SECONDS), "Metrics close was not released")
        }
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        var closeTask: ControlledNonInlineDispatcher.TaskHandle? = null

        CoordinatorMetricsHarness(source, platform, Build.VERSION_CODES.N, sinkSession = sink).use { harness ->
            try {
                val startReturned = AtomicBoolean()
                val start = async(UnconfinedTestDispatcher(testScheduler)) {
                    assertEquals(ScreenCaptureStart.Ready, harness.session.start(parameters))
                    startReturned.set(true)
                    harness.session.state.value
                }
                harness.driveUntil(source::isSubscribed)

                source.emit(metrics)
                source.complete()
                harness.processMetricsNotification()
                closeTask = harness.enterNextWorker()
                assertTrue(closeEntered.await(5L, TimeUnit.SECONDS))
                harness.driveUntil { startReturned.get() }

                assertTrue(start.isCompleted)
                val active = assertIs<ScreenCaptureState.Active>(start.await())
                assertEquals(active, harness.session.state.value)
                assertSame(parameters, active.requestedParameters)
                assertEquals(metrics.widthPx, active.outputInfo.captureGeometry.widthPx)
                assertEquals(metrics.heightPx, active.outputInfo.captureGeometry.heightPx)
                assertEquals(metrics.densityDpi, active.outputInfo.captureGeometry.densityDpi)
                assertEquals(1, source.handleCloseCount())
                assertEquals(0, source.handleCloseReturnCount())

                allowCloseReturn.countDown()
                closeTask.awaitSuccessfulCompletion()
                harness.drainAcceptedWork()
                platform.deliverSourceFrame(rgbaSeed = 37)
                harness.drainAcceptedWork()
                val frame = sink.submissions.single()
                assertEquals(active.outputInfo, frame.revision.outputInfo)
                assertSame(sink.borrowed.single(), frame.loan)
                assertEquals(CaptureRevision.Status.Active, frame.statusAtSubmit)
                assertSyntheticRgba(frame.copyPixels(), 8, 6, 37)
            } finally {
                allowCloseReturn.countDown()
                closeTask?.awaitSuccessfulCompletion()
            }
        }
        assertEquals(1, source.handleCloseCount())
        assertEquals(1, source.handleCloseReturnCount())
    }

    @Test
    fun closeReturningDuringFirstActivePublicationKeepsStartEligible() = runTest {
        val closeEntered = CountDownLatch(1)
        val allowCloseReturn = CountDownLatch(1)
        val source = ControllableMetricsSource {
            closeEntered.countDown()
            assertTrue(allowCloseReturn.await(5L, TimeUnit.SECONDS), "Metrics close was not released")
        }
        val platform = CapturePlatformFixture()

        CoordinatorMetricsHarness(source, platform, Build.VERSION_CODES.N).use { harness ->
            var closeTask: ControlledNonInlineDispatcher.TaskHandle? = null
            try {
                val start = async(UnconfinedTestDispatcher(testScheduler)) { harness.session.start(parameters) }
                harness.driveUntil(source::isSubscribed)

                source.emit(metrics)
                source.complete()
                harness.processMetricsNotification()
                val enteredClose = harness.enterNextWorker()
                closeTask = enteredClose
                assertTrue(closeEntered.await(5L, TimeUnit.SECONDS))
                assertFalse(harness.session.state.value is ScreenCaptureState.Active)

                val closeReturnedDuringPublication = AtomicBoolean()
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    harness.session.state.collect { state ->
                        if (state is ScreenCaptureState.Active && !closeReturnedDuringPublication.get()) {
                            allowCloseReturn.countDown()
                            enteredClose.awaitSuccessfulCompletion()
                            closeReturnedDuringPublication.set(true)
                        }
                    }
                }

                harness.driveUntil(closeReturnedDuringPublication::get)
                testScheduler.runCurrent()
                assertTrue(start.isCompleted)
                assertEquals(ScreenCaptureStart.Ready, start.await())
                assertEquals(1, source.handleCloseReturnCount())
                assertEquals(1, source.handleCloseCount())
            } finally {
                allowCloseReturn.countDown()
                closeTask?.awaitSuccessfulCompletion()
            }
        }
    }

    @Test
    fun metricsLossDuringFirstActiveDefersStartAndFramesUntilRecovery() = runTest {
        val source = ControllableMetricsSource()
        val platform = CapturePlatformFixture()
        val recoveredMetrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320)
        val clock = SessionHarness.ScriptedClock()
        val sink = RecordingRgbaSession()

        CoordinatorMetricsHarness(source, platform, Build.VERSION_CODES.N, executionClock = clock, sinkSession = sink).use { harness ->
            val invalidated = AtomicBoolean()
            val startReturned = AtomicBoolean()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                harness.session.state.collect { state ->
                    if ((state is ScreenCaptureState.Active) && invalidated.compareAndSet(false, true)) {
                        // Change only the snapshot in this collector. A frame callback would independently request
                        // Control work and could veto startup even without a fresh Metrics check.
                        source.emit(null)
                    }
                }
            }
            val start = async(UnconfinedTestDispatcher(testScheduler)) {
                assertEquals(ScreenCaptureStart.Ready, harness.session.start(parameters))
                startReturned.set(true)
                harness.session.state.value
            }
            harness.driveUntil(source::isSubscribed)
            val startupDeadlineTask = checkNotNull(harness.delayedEntryScheduler.scheduledTasks().firstOrNull()) {
                "Startup deadline was not accepted"
            }

            source.emit(metrics)
            harness.driveUntil { invalidated.get() }
            // The Control turn that assigned Active has returned, but the queued Metrics notification has not entered.
            assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            testScheduler.runCurrent()
            assertFalse(start.isCompleted)

            platform.deliverSourceFrame(rgbaSeed = 41)
            harness.driveUntil { harness.session.state.value is ScreenCaptureState.Suspended }
            harness.drainAcceptedWork()

            val suspended = assertIs<ScreenCaptureState.Suspended>(harness.session.state.value)
            assertTrue(invalidated.get())
            assertFalse(startReturned.get())
            assertSame(ScreenCaptureProblem.CaptureUnavailable, suspended.problem)
            assertTrue(sink.borrowed.isEmpty())
            assertTrue(sink.submissions.isEmpty())

            // Advance the elapsed clock and enter the original startup deadline task. First-Active reservation
            // already consumed the deadline. Start is still pending after invalidation, and the obsolete task
            // must return without sampling the clock.
            val overdueSample = 11.seconds.inWholeNanoseconds
            clock.setDefaultNanos(overdueSample)
            val watchDeadlineClock = AtomicBoolean(true)
            val deadlineReadClock = AtomicBoolean()
            clock.enqueueValue(overdueSample) {
                if (watchDeadlineClock.get()) deadlineReadClock.set(true)
            }
            check(harness.delayedEntryScheduler.enter(startupDeadlineTask)) { "Startup deadline did not enter" }
            startupDeadlineTask.awaitSuccessfulCompletion()

            harness.drainAcceptedWork()
            assertFalse(deadlineReadClock.get(), "Obsolete deadline work read the clock")
            watchDeadlineClock.set(false)
            assertEquals(suspended, harness.session.state.value)
            assertFalse(start.isCompleted)
            assertTrue(sink.borrowed.isEmpty())
            assertTrue(sink.submissions.isEmpty())

            source.emit(recoveredMetrics)
            harness.driveUntil { startReturned.get() }

            val active = assertIs<ScreenCaptureState.Active>(start.await())
            assertEquals(active, harness.session.state.value)
            assertEquals(recoveredMetrics.widthPx, active.outputInfo.captureGeometry.widthPx)
            assertEquals(recoveredMetrics.heightPx, active.outputInfo.captureGeometry.heightPx)
            assertEquals(recoveredMetrics.densityDpi, active.outputInfo.captureGeometry.densityDpi)

            harness.drainAcceptedWork()
            // The earlier source image can become eligible again after recovery.
            val previousFrameCount = sink.submissions.size
            val previousLoanCount = sink.borrowed.size
            platform.deliverSourceFrame(rgbaSeed = 83)
            harness.drainAcceptedWork()

            val frame = sink.submissions.drop(previousFrameCount).single()
            assertSame(sink.borrowed.drop(previousLoanCount).single(), frame.loan)
            assertEquals(CaptureRevision.Status.Active, frame.statusAtSubmit)
            assertEquals(active.outputInfo, frame.revision.outputInfo)
            assertEquals(ImageSize.create(recoveredMetrics.widthPx, recoveredMetrics.heightPx), frame.revision.outputInfo.finalImageSize)
            assertSyntheticRgba(frame.copyPixels(), 8, 6, 83)
        }
    }

    @Test
    fun frameDuringFirstActiveSettlesStartWithoutDuplicatePublication() = runTest {
        val source = ControllableMetricsSource()
        val platform = CapturePlatformFixture()
        val clock = SessionHarness.ScriptedClock()
        val sink = RecordingRgbaSession()

        CoordinatorMetricsHarness(source, platform, Build.VERSION_CODES.N, clock, sinkSession = sink).use { harness ->
            val activeStates = mutableListOf<ScreenCaptureState.Active>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                harness.session.state.collect { state ->
                    if (state is ScreenCaptureState.Active) {
                        activeStates += state
                        if (activeStates.size == 1) platform.deliverSourceFrame(rgbaSeed = 67)
                    }
                }
            }
            val start = async(UnconfinedTestDispatcher(testScheduler)) {
                assertEquals(ScreenCaptureStart.Ready, harness.session.start(parameters))
                harness.session.state.value
            }
            harness.driveUntil(source::isSubscribed)
            source.emit(metrics)
            harness.driveUntil { activeStates.isNotEmpty() }
            assertFalse(start.isCompleted)
            assertTrue(sink.borrowed.isEmpty())

            clock.setDefaultNanos(11.seconds.inWholeNanoseconds)
            harness.drainAcceptedWork()
            val active = assertIs<ScreenCaptureState.Active>(start.await())
            assertEquals(active, harness.session.state.value)
            assertEquals(listOf(active), activeStates)
            val frame = sink.submissions.single()
            assertEquals(active.outputInfo, frame.revision.outputInfo)
            assertSame(sink.borrowed.single(), frame.loan)
            assertEquals(CaptureRevision.Status.Active, frame.statusAtSubmit)
            assertSyntheticRgba(frame.copyPixels(), 8, 6, 67)
        }
    }

    @Test
    fun unavailableCompletionAfterFirstActiveReservationLeavesStartPending() = runTest {
        val source = ControllableMetricsSource()
        val platform = CapturePlatformFixture()

        CoordinatorMetricsHarness(source, platform, Build.VERSION_CODES.N).use { harness ->
            var firstActive: ScreenCaptureState.Active? = null
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                harness.session.state.collect { state ->
                    if (state is ScreenCaptureState.Active && firstActive == null) {
                        firstActive = state
                        source.emit(null)
                        source.complete()
                    }
                }
            }
            val start = async(UnconfinedTestDispatcher(testScheduler)) { harness.session.start(parameters) }
            harness.driveUntil(source::isSubscribed)
            source.emit(metrics)
            harness.drainAcceptedWork()

            val suspended = assertIs<ScreenCaptureState.Suspended>(harness.session.state.value)
            assertEquals(ScreenCaptureProblem.CaptureUnavailable, suspended.problem)
            assertSame(parameters, suspended.requestedParameters)
            assertEquals(checkNotNull(firstActive).outputInfo, suspended.lastOutputInfo)
            assertFalse(start.isCompleted)
            assertEquals(1, source.handleCloseCount())
            assertEquals(1, source.handleCloseReturnCount())
            harness.session.requestStop()
            harness.drainAcceptedWork()
            assertEquals(ScreenCaptureStart.Stopped, start.await())
            val stopped = assertIs<ScreenCaptureState.Stopped>(harness.session.awaitStopped())
            assertEquals(ScreenCaptureStopReason.Requested, stopped.reason)
            assertSame(parameters, stopped.requestedParameters)
            assertEquals(suspended.lastOutputInfo, stopped.lastOutputInfo)
            assertEquals(stopped, harness.session.state.value)
        }
    }
}
