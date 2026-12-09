package io.screenstream.capture

import android.os.Build
import io.screenstream.capture.testutil.ControllableMetricsSource
import io.screenstream.capture.testutil.ControlledNonInlineDispatcher
import io.screenstream.capture.testutil.CoordinatorMetricsHarness
import io.screenstream.capture.testutil.DeliveredFrame
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.CapturePlatformFixture
import io.screenstream.capture.testutil.SessionHarness
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.N])
@LooperMode(LooperMode.Mode.PAUSED)
internal class ScreenCaptureSessionMetricsIntegrationTest {
    // Verification: MET-03
    // Verification: SES-02
    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun sourceFailureDuringOpenAdmissionFailsStartWithInternalFailure() = runTest {
        val source = ControllableMetricsSource()
        val platform = CapturePlatformFixture()
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))

        CoordinatorMetricsHarness(source, platform, Build.VERSION_CODES.N).use { harness ->
            val start = async(UnconfinedTestDispatcher(testScheduler)) {
                try {
                    harness.session.start(parameters)
                    null
                } catch (failure: ScreenCaptureException) {
                    failure
                }
            }
            harness.driveUntil(source::isSubscribed)

            val cause = AssertionError("Metrics source reported a failure value")
            source.fail(cause)
            harness.driveUntil { harness.session.state.value is ScreenCaptureState.Failed }
            harness.driveUntil { source.handleCloseCount() == 1 }

            val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
            val startFailure = assertNotNull(start.await(), "Expected startup to return a failure")
            assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
            assertEquals(parameters, failed.requestedParameters)
            assertNull(failed.lastOutputInfo)
            assertSame(ScreenCaptureProblem.InternalFailure, startFailure.problem)
            assertSame(cause, startFailure.cause)
            assertEquals(1, source.handleCloseCount())
        }
    }

    // Verification: MET-03
    // Verification: SES-02
    // Verification: SES-03
    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun completionWithUnavailableMetricsFailsStartBeforeHandleCloseReturns() = runTest {
        val closeEntered = CountDownLatch(1)
        val allowCloseReturn = CountDownLatch(1)
        val source = ControllableMetricsSource {
            closeEntered.countDown()
            check(allowCloseReturn.await(5L, TimeUnit.SECONDS)) { "Metrics close was not released" }
        }
        val platform = CapturePlatformFixture()
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        var closeTask: ControlledNonInlineDispatcher.TaskHandle? = null

        CoordinatorMetricsHarness(source, platform, Build.VERSION_CODES.N).use { harness ->
            try {
                val start = async(UnconfinedTestDispatcher(testScheduler)) {
                    try {
                        harness.session.start(parameters)
                        null
                    } catch (failure: ScreenCaptureException) {
                        failure
                    }
                }
                harness.driveUntil(source::isSubscribed)

                source.complete()
                harness.processMetricsNotification()
                closeTask = harness.enterNextWorker()
                assertTrue(closeEntered.await(5L, TimeUnit.SECONDS))
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Failed }

                val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
                assertTrue(start.isCompleted)
                val startFailure = assertNotNull(start.await(), "Expected startup to return a failure")
                assertSame(ScreenCaptureProblem.CaptureUnavailable, failed.problem)
                assertEquals(parameters, failed.requestedParameters)
                assertNull(failed.lastOutputInfo)
                assertSame(ScreenCaptureProblem.CaptureUnavailable, startFailure.problem)
                assertEquals(1, source.handleCloseCount())
                assertFalse(closeTask.completed)
            } finally {
                allowCloseReturn.countDown()
                closeTask?.awaitSuccessfulCompletion()
            }
        }
        assertEquals(1, source.handleCloseCount())
    }

    // Verification: MET-03
    // Verification: SES-02
    // Verification: SES-03
    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun completionWithFrozenPositiveMetricsSettlesStartBeforeHandleCloseReturns() = runTest {
        val closeEntered = CountDownLatch(1)
        val allowCloseReturn = CountDownLatch(1)
        val source = ControllableMetricsSource {
            closeEntered.countDown()
            check(allowCloseReturn.await(5L, TimeUnit.SECONDS)) { "Metrics close was not released" }
        }
        val platform = CapturePlatformFixture()
        val metrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320)
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        var closeTask: ControlledNonInlineDispatcher.TaskHandle? = null

        CoordinatorMetricsHarness(source, platform, Build.VERSION_CODES.N).use { harness ->
            try {
                val startReturned = AtomicBoolean()
                val start = async(UnconfinedTestDispatcher(testScheduler)) {
                    harness.session.start(parameters)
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
                assertSame(active, harness.session.state.value)
                assertEquals(parameters, active.requestedParameters)
                assertEquals(metrics.widthPx, active.outputInfo.captureGeometry.widthPx)
                assertEquals(metrics.heightPx, active.outputInfo.captureGeometry.heightPx)
                assertEquals(metrics.densityDpi, active.outputInfo.captureGeometry.densityDpi)
                assertEquals(1, source.handleCloseCount())
                assertFalse(closeTask.completed)
            } finally {
                allowCloseReturn.countDown()
                closeTask?.awaitSuccessfulCompletion()
            }
        }
        assertEquals(1, source.handleCloseCount())
    }

    // Verification: MET-03
    // Verification: SES-03
    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun successfulCompletionCloseDuringFirstActivePublicationSettlesStartOnSameTurn() = runTest {
        val closeEntered = CountDownLatch(1)
        val allowCloseReturn = CountDownLatch(1)
        val source = ControllableMetricsSource {
            closeEntered.countDown()
            check(allowCloseReturn.await(5L, TimeUnit.SECONDS)) { "Metrics close was not released" }
        }
        val platform = CapturePlatformFixture()
        val metrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320)
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))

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

                val observedActive = AtomicBoolean()
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    harness.session.state.collect { state ->
                        if (state is ScreenCaptureState.Active && !observedActive.get()) {
                            allowCloseReturn.countDown()
                            enteredClose.awaitSuccessfulCompletion()
                            observedActive.set(true)
                        }
                    }
                }

                harness.driveUntil(observedActive::get)
                testScheduler.runCurrent()
                assertTrue(start.isCompleted)
                start.await()
                assertEquals(1, source.handleCloseCount())
            } finally {
                allowCloseReturn.countDown()
                closeTask?.awaitSuccessfulCompletion()
            }
        }
    }

    // Verification: MET-03
    // Verification: SES-03
    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun postActiveCompletionRetainsFrozenGeometryForNewOutput() = runTest {
        val source = ControllableMetricsSource()
        val platform = CapturePlatformFixture()
        val metrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320)
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))

        CoordinatorMetricsHarness(source, platform, Build.VERSION_CODES.N).use { harness ->
            val start = async(UnconfinedTestDispatcher(testScheduler)) {
                harness.session.start(parameters)
                harness.session.state.value
            }
            harness.driveUntil(source::isSubscribed)
            source.emit(metrics)
            harness.driveUntil { harness.session.state.value is ScreenCaptureState.Active }
            val active = assertIs<ScreenCaptureState.Active>(start.await())

            source.complete()
            harness.driveUntil { source.handleCloseCount() == 1 }
            harness.drainAcceptedWork()

            source.emit(CaptureMetrics(20, 10, 160))
            val changed = parameters.copy(outputSize = OutputSize.ScaleFactor(0.5))
            harness.session.updateParameters(changed)
            harness.driveUntil {
                (harness.session.state.value as? ScreenCaptureState.Active)?.requestedParameters == changed
            }

            val reconfigured = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            assertEquals(active.outputInfo.captureGeometry, reconfigured.outputInfo.captureGeometry)
            assertEquals(4, reconfigured.outputInfo.finalImageSize.widthPx)
            assertEquals(3, reconfigured.outputInfo.finalImageSize.heightPx)
            assertEquals(1, source.handleCloseCount())
        }
    }

    // Verification: MET-03
    // Verification: SES-03
    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun postActiveCompletionWithUnavailableMetricsKeepsSuspension() = runTest {
        val source = ControllableMetricsSource()
        val platform = CapturePlatformFixture()
        val metrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320)
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))

        CoordinatorMetricsHarness(source, platform, Build.VERSION_CODES.N).use { harness ->
            val start = async(UnconfinedTestDispatcher(testScheduler)) {
                harness.session.start(parameters)
                harness.session.state.value
            }
            harness.driveUntil(source::isSubscribed)
            source.emit(metrics)
            harness.driveUntil { harness.session.state.value is ScreenCaptureState.Active }
            assertIs<ScreenCaptureState.Active>(start.await())

            source.emit(null)
            harness.driveUntil { harness.session.state.value is ScreenCaptureState.Suspended }
            val suspended = assertIs<ScreenCaptureState.Suspended>(harness.session.state.value)
            assertSame(ScreenCaptureProblem.CaptureUnavailable, suspended.problem)

            source.complete()
            harness.driveUntil { source.handleCloseCount() == 1 }
            harness.drainAcceptedWork()

            source.emit(metrics)
            harness.drainAcceptedWork()
            assertEquals(suspended, harness.session.state.value)
            assertEquals(1, source.handleCloseCount())
        }
    }

    // Verification: SES-03
    // Verification: UPD-01
    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun parameterIngressBetweenMetricsPausePrepareAndCommitStillPublishesSuspended() = runTest {
        val source = ControllableMetricsSource()
        val platform = CapturePlatformFixture()
        val metrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320)
        val initial = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        val requested = initial.copy(outputSize = OutputSize.ScaleFactor(0.5))
        val observedStates = mutableListOf<ScreenCaptureState>()
        var publicationsAtIngress: Int? = null
        lateinit var session: ScreenCaptureSession

        CoordinatorMetricsHarness(
            source,
            platform,
            Build.VERSION_CODES.N,
            afterMetricsSuspensionPrepared = {
                publicationsAtIngress = observedStates.size
                session.updateParameters(requested)
            },
        ).use { harness ->
            session = harness.session
            val start = async(UnconfinedTestDispatcher(testScheduler)) { session.start(initial) }
            harness.driveUntil(source::isSubscribed)
            source.emit(metrics)
            harness.driveUntil { session.state.value is ScreenCaptureState.Active }
            start.await()
            harness.drainAcceptedWork()
            val lastApplied = assertIs<ScreenCaptureState.Active>(session.state.value).outputInfo

            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                session.state.collect { observedStates.add(it) }
            }

            source.emit(null)
            // Drive Control from the test body and let the request settle before sending any further Metrics.
            harness.drainAcceptedWork()
            // Metrics loss may already have published Reconfiguring for the old request before the hook.
            val statesAfterIngress = observedStates.drop(checkNotNull(publicationsAtIngress))
            val suspended = assertIs<ScreenCaptureState.Suspended>(statesAfterIngress.firstOrNull())
            assertSame(ScreenCaptureProblem.CaptureUnavailable, suspended.problem)
            assertSame(requested, suspended.requestedParameters)
            assertEquals(lastApplied, suspended.lastOutputInfo)
            assertEquals(suspended, session.state.value)
            assertFalse(
                statesAfterIngress.any { it is ScreenCaptureState.Reconfiguring && it.requestedParameters == requested },
            )

            source.emit(metrics)
            harness.driveUntil { session.state.value is ScreenCaptureState.Active }
            val recovered = assertIs<ScreenCaptureState.Active>(session.state.value)
            assertSame(requested, recovered.requestedParameters)
            assertEquals(ImageSize.create(4, 3), recovered.outputInfo.finalImageSize)
        }
    }

    // Verification: MET-03
    // Verification: SES-02
    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun ordinaryCompletionCloseFailureAfterActiveFailsTheStillOpenSession() = runTest {
        val closeFailure = IllegalStateException("expected Metrics close failure")
        val source = ControllableMetricsSource { throw closeFailure }
        val platform = CapturePlatformFixture()
        val metrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320)
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))

        CoordinatorMetricsHarness(source, platform, Build.VERSION_CODES.N).use { harness ->
            val start = async(UnconfinedTestDispatcher(testScheduler)) {
                harness.session.start(parameters)
                harness.session.state.value
            }
            harness.driveUntil(source::isSubscribed)
            source.emit(metrics)
            harness.driveUntil { harness.session.state.value is ScreenCaptureState.Active }
            val active = assertIs<ScreenCaptureState.Active>(start.await())

            source.complete()
            harness.driveUntil { harness.session.state.value is ScreenCaptureState.Failed }

            val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
            assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
            assertEquals(active.outputInfo, failed.lastOutputInfo)
            assertEquals(1, source.handleCloseCount())
        }
    }

    // Verification: API-03
    // Verification: SES-03
    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun reentrantActiveInvalidationCannotSettleStaleStartAndCurrentRecoverySucceeds() = runTest {
        val source = ControllableMetricsSource()
        val platform = CapturePlatformFixture()
        val initialMetrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320)
        val recoveredMetrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320)
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        val clock = SessionHarness.ScriptedClock()

        CoordinatorMetricsHarness(source, platform, Build.VERSION_CODES.N, executionClock = clock).use { harness ->
            val invalidated = AtomicBoolean()
            val startReturned = AtomicBoolean()
            val deliveredFrames = CopyOnWriteArrayList<DeliveredFrame>()
            val observation = harness.observeDeliveredFrame { frame -> deliveredFrames += frame }
            try {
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
                    harness.session.start(parameters)
                    startReturned.set(true)
                    harness.session.state.value
                }
                harness.driveUntil(source::isSubscribed)
                val startupDeadlineTask = checkNotNull(harness.delayedEntryScheduler.scheduledTasks().firstOrNull()) {
                    "Startup deadline was not accepted"
                }

                source.emit(initialMetrics)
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
                assertEquals(0, harness.inputAcquisitionCount())
                assertEquals(0, platform.sourceUpdateCount())
                assertTrue(deliveredFrames.isEmpty())

                // Advance the elapsed clock and enter the original startup deadline task. First-Active reservation
                // already consumed the deadline. Start is still pending after invalidation, and the obsolete task
                // must return without sampling the clock.
                clock.setDefaultNanos(11.seconds.inWholeNanoseconds)
                val clockReads = clock.readCount()
                check(harness.delayedEntryScheduler.enter(startupDeadlineTask)) { "Startup deadline did not enter" }
                startupDeadlineTask.awaitSuccessfulCompletion()
                assertEquals(clockReads, clock.readCount())

                harness.drainAcceptedWork()
                assertEquals(suspended, harness.session.state.value)
                assertFalse(start.isCompleted)

                source.emit(recoveredMetrics)
                harness.driveUntil { startReturned.get() }

                val active = assertIs<ScreenCaptureState.Active>(start.await())
                assertSame(active, harness.session.state.value)
                assertEquals(recoveredMetrics.widthPx, active.outputInfo.captureGeometry.widthPx)
                assertEquals(recoveredMetrics.heightPx, active.outputInfo.captureGeometry.heightPx)
                assertEquals(recoveredMetrics.densityDpi, active.outputInfo.captureGeometry.densityDpi)

                harness.drainAcceptedWork()
                val framesAfterRecovery = deliveredFrames.size
                val readsAfterRecovery = platform.sourceUpdateCount()
                val borrowsAfterRecovery = harness.inputAcquisitionCount()
                val currentSeed = 83
                platform.deliverSourceFrame(rgbaSeed = currentSeed)
                harness.driveUntil { deliveredFrames.size > framesAfterRecovery }

                val frame = deliveredFrames.drop(framesAfterRecovery).single()
                assertEquals(active.outputInfo, frame.outputInfo)
                assertEquals(ImageSize.create(recoveredMetrics.widthPx, recoveredMetrics.heightPx), frame.outputInfo.finalImageSize)
                assertEquals(currentSeed.toByte(), frame.firstRgbaByte)
                assertEquals(borrowsAfterRecovery + 1, harness.inputAcquisitionCount())
                assertEquals(readsAfterRecovery + 1, platform.sourceUpdateCount())
            } finally {
                observation.unregister()
            }
        }
    }
}
