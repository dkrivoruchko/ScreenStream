package io.screenstream.capture.internal.session

import android.media.projection.MediaProjection
import android.os.Build
import io.mockk.Called
import io.mockk.every
import io.mockk.slot
import io.mockk.verify
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.testutil.ControlledNonInlineDispatcher
import io.screenstream.capture.testutil.RecordingRgbaEncoderSession
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.CapturePlatformFixture
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.assertFixtureRgba
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.drainAcceptedSessionWork
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.requestStopAndDrainSession
import io.screenstream.capture.testutil.SessionHarness
import io.screenstream.capture.testutil.SessionHarness.BootstrapFault
import io.screenstream.capture.testutil.SessionHarness.BootstrapPlatformCall
import io.screenstream.capture.testutil.SessionHarness.HeldFirstControlPost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
@LooperMode(LooperMode.Mode.PAUSED)
internal class SessionBootstrapHistoryTest {
    // Verification: API-03
    @Test
    fun firstActiveWaitsForBothNormalSubmissionReturns() = runTest(timeout = 10.seconds) {
        for (holdWorkerReturn in listOf(true, false)) {
            val fixture = BootstrapFixture()
            val workerReturn = HeldCall()
            val firstWorkerDispatch = AtomicBoolean(true)
            fixture.harness(workerThreadCount = 2, afterWorkerDispatch = { accepted ->
                if (holdWorkerReturn && firstWorkerDispatch.getAndSet(false)) {
                    check(accepted)
                    workerReturn.hold()
                }
            }).use { harness ->
                val firstPost = HeldFirstControlPost()
                if (!holdWorkerReturn) harness.scriptFirstControlPost(firstPost::post)
                val start = if (holdWorkerReturn) {
                    async(Dispatchers.Default) { runCatching { harness.session.start(PARAMETERS) }.exceptionOrNull() }
                } else {
                    beginStart(harness)
                }
                val acceptanceWake = CountDownLatch(1)
                try {
                    if (holdWorkerReturn) workerReturn.awaitEntered()
                    val bootstrap = checkNotNull(harness.enterNextWorker())
                    try {
                        if (holdWorkerReturn) {
                            bootstrap.awaitSuccessfulCompletion()
                            check(harness.enterNextControlTask())
                        } else {
                            firstPost.awaitSubmittedTask().run()
                        }
                        drainAcceptedSessionWork(harness)

                        // Capture can Open and prepare the input while either acknowledgement is outstanding.
                        check(fixture.platform.initialVirtualDisplayReturned())
                        assertTrue(fixture.encoder.preparations.isNotEmpty())
                        fixture.platform.deliverSourceFrame(rgbaSeed = 17)
                        drainAcceptedSessionWork(harness)
                        testScheduler.runCurrent()
                        assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
                        if (!holdWorkerReturn) assertFalse(start.isCompleted)
                        assertTrue(fixture.encoder.submissions.isEmpty())
                        if (holdWorkerReturn) harness.runBeforeNextControlPost { acceptanceWake.countDown() }
                    } finally {
                        workerReturn.release()
                        firstPost.release()
                        bootstrap.awaitSuccessfulCompletion()
                    }
                    if (holdWorkerReturn) {
                        check(acceptanceWake.await(5L, TimeUnit.SECONDS)) { "Final acceptance did not post a Control wake" }
                    }
                    harness.driveUntil { harness.session.state.value is ScreenCaptureState.Active }
                    assertNull(start.await())

                    // Advance the fixture clock so an earlier source opportunity cannot pace this frame out.
                    harness.clock.setDefaultNanos(1_000_000_000L)
                    fixture.platform.deliverSourceFrame(rgbaSeed = 53)
                    drainAcceptedSessionWork(harness)
                    val submission = fixture.encoder.submissions.last()
                    val output = assertIs<ScreenCaptureState.Active>(harness.session.state.value).outputInfo
                    assertEquals(output, submission.revision.outputInfo)
                    assertFixtureRgba(submission.copyPixels(), output.finalImageSize.widthPx, output.finalImageSize.heightPx, 53)
                } finally {
                    workerReturn.release()
                    firstPost.release()
                    requestStopAndDrainSession(harness)
                }
            }
        }
    }

    // Verification: BSP-01
    // Verification: BSP-02
    // Verification: BSP-03
    // Verification: SES-01
    @Test
    fun laneStartupFaultFailsStartAndStopsProjection() = runTest {
        for (fault in listOf(
            BootstrapFault.CaptureThreadStartThrows,
            BootstrapFault.CaptureLooperReturnsNull,
            BootstrapFault.CaptureHandlerConstructionThrows,
            BootstrapFault.ProjectionCallbackHandlerConstructionThrows,
        )) {
            val fixture = BootstrapFixture()
            fixture.harness(bootstrapFault = fault).use { harness ->
                val start = beginStart(harness)
                drainAcceptedSessionWork(harness)
                assertFailedStart(harness, start)
                fixture.assertNoCaptureSetup()
                assertEquals(1, fixture.projectionStops.get(), fault.name)
            }
        }
    }

    // Verification: BSP-04
    // Verification: SES-01
    @Test
    fun rejectedFirstPostFailsWithoutOpeningCapture() = runTest {
        val fixture = BootstrapFixture()
        fixture.harness(bootstrapFault = BootstrapFault.FirstControlPostReturnsFalse).use { harness ->
            val start = beginStart(harness)
            drainAcceptedSessionWork(harness)

            assertFailedStart(harness, start)
            fixture.assertNoCaptureSetup()
            assertEquals(1, fixture.projectionStops.get())
        }
    }

    // Verification: BSP-05
    // Verification: SES-01
    @Test
    fun firstPostExceptionRevokesLateEntry() = runTest {
        val fixture = BootstrapFixture()
        fixture.harness().use { harness ->
            lateinit var retainedTask: Runnable
            val failure = IllegalStateException("First Control post failed before entry")
            harness.scriptFirstControlPost { task ->
                retainedTask = task
                throw failure
            }
            val start = beginStart(harness)
            drainAcceptedSessionWork(harness)
            val failed = assertFailedStart(harness, start, failure)
            val finalStats = harness.session.stats.value
            assertEquals(1, fixture.projectionStops.get())

            harness.clock.enqueueValue(0L) { throw AssertionError("Revoked Control entry read the clock") }
            retainedTask.run()
            drainAcceptedSessionWork(harness)

            assertEquals(failed, harness.session.state.value)
            assertEquals(finalStats, harness.session.stats.value)
            fixture.assertNoCaptureSetup()
            assertEquals(1, fixture.projectionStops.get())
        }
    }

    // Verification: BSP-05
    // Verification: API-03
    // Verification: SES-01
    @Test
    fun firstPostExceptionRetiresThroughTheOwnerInEffect() = runTest {
        val beforeTransfer = BootstrapFixture()
        beforeTransfer.harness().use { harness ->
            val sawActive = observeActive(harness)
            val firstPost = HeldFirstControlPost()
            harness.scriptFirstControlPost(firstPost::post)
            val start = beginStart(harness)
            val bootstrap = checkNotNull(harness.enterNextWorker())
            val clockRead = HeldCall()
            ControlledNonInlineDispatcher(threadName = "First-Control-Driver").use { controlDriver ->
                try {
                    harness.clock.enqueueValue(0L, afterRead = clockRead::hold)
                    check(controlDriver.tryDispatch(firstPost.awaitSubmittedTask()))
                    val control = checkNotNull(controlDriver.enterNext())
                    clockRead.awaitEntered()
                    val failure = IllegalStateException("First Control post failed before transfer")
                    firstPost.release(failure)
                    bootstrap.awaitSuccessfulCompletion()
                    drainAcceptedSessionWork(harness)

                    // Retirement must finish while the already-entered Control task is still in its clock read.
                    val failed = assertFailedStart(harness, start, failure)
                    assertEquals(1, beforeTransfer.projectionStops.get())
                    clockRead.release()
                    control.awaitSuccessfulCompletion()
                    drainAcceptedSessionWork(harness)

                    beforeTransfer.assertNoCaptureSetup()
                    assertEquals(failed, harness.session.state.value)
                    assertFalse(sawActive.get())
                    assertEquals(1, beforeTransfer.projectionStops.get())
                } finally {
                    firstPost.release()
                    clockRead.release()
                }
            }
        }

        val afterTransfer = BootstrapFixture()
        afterTransfer.harness(workerThreadCount = 2).use { harness ->
            val sawActive = observeActive(harness)
            val firstPost = HeldFirstControlPost()
            harness.scriptFirstControlPost(firstPost::post)
            val start = beginStart(harness)
            val bootstrap = checkNotNull(harness.enterNextWorker())
            val failure = IllegalStateException("First Control post failed after Capture Open")
            try {
                firstPost.awaitSubmittedTask().run()
                drainAcceptedSessionWork(harness)
                check(afterTransfer.platform.initialVirtualDisplayReturned())
                assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
                firstPost.release(failure)
                bootstrap.awaitSuccessfulCompletion()
                drainAcceptedSessionWork(harness)

                assertFailedStart(harness, start, failure)
                assertFalse(sawActive.get())
                afterTransfer.assertCallbackAndDisplayRetired()
                assertEquals(1, afterTransfer.projectionStops.get())
            } finally {
                firstPost.release()
            }
        }
    }

    // Verification: BSP-05
    // Verification: SES-01
    @Test
    fun interruptedFirstPostEscapesAndExplicitStopCanRetire() = runTest {
        for (enterBeforeThrow in listOf(false, true)) {
            val fixture = BootstrapFixture()
            fixture.harness(workerThreadCount = 2).use { harness ->
                val firstPost = HeldFirstControlPost()
                harness.scriptFirstControlPost(firstPost::post)
                val start = beginStart(harness)
                val bootstrap = checkNotNull(harness.enterNextWorker())
                val fatal = AssertionError("Fatal first Control post failure")
                try {
                    val retainedTask = firstPost.awaitSubmittedTask()
                    if (enterBeforeThrow) {
                        retainedTask.run()
                        drainAcceptedSessionWork(harness)
                        check(fixture.platform.initialVirtualDisplayReturned())
                    }
                    firstPost.release(fatal)
                    assertSame(fatal, bootstrap.awaitCompletion())
                    if (!enterBeforeThrow) {
                        retainedTask.run()
                        drainAcceptedSessionWork(harness)
                        fixture.assertNoCaptureSetup()
                    }
                    testScheduler.runCurrent()
                    assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
                    assertFalse(start.isCompleted)
                    assertEquals(0, fixture.projectionStops.get())

                    requestStopAndDrainSession(harness)
                    assertRequestedStop(harness, start)
                    if (enterBeforeThrow) fixture.assertCallbackAndDisplayRetired()
                    assertEquals(1, fixture.projectionStops.get())
                } finally {
                    firstPost.release()
                }
            }
        }
    }

    // Verification: BSP-06
    // Verification: SES-01
    @Test
    fun cutoffBeforeLaneStartPreventsStart() = runTest {
        val fixture = BootstrapFixture()
        fixture.harness(workerThreadCount = 2).use { harness ->
            val construction = HeldCall()
            harness.onBootstrapPlatformCall { call ->
                when (call) {
                    BootstrapPlatformCall.ConstructCaptureThread -> construction.hold()
                    BootstrapPlatformCall.StartCaptureThread -> throw AssertionError("Capture started after cutoff")
                    else -> Unit
                }
            }
            val start = beginStart(harness)
            val bootstrap = checkNotNull(harness.enterNextWorker())
            val (stopped, finalStats) = try {
                construction.awaitEntered()
                requestStopAndDrainSession(harness)
                assertRequestedStop(harness, start) to harness.session.stats.value
            } finally {
                construction.release()
                bootstrap.awaitSuccessfulCompletion()
            }
            drainAcceptedSessionWork(harness)
            assertEquals(stopped, harness.session.state.value)
            assertEquals(finalStats, harness.session.stats.value)
            fixture.assertNoCaptureSetup()
            assertEquals(1, fixture.projectionStops.get())
        }
    }

    // Verification: BSP-06
    // Verification: SES-01
    @Test
    fun cutoffBeforeBootstrapWorkerEntryPreventsLaneConstruction() = runTest {
        val fixture = BootstrapFixture()
        fixture.harness().use { harness ->
            val start = beginStart(harness)
            harness.session.requestStop()
            harness.onBootstrapPlatformCall { call ->
                if (call == BootstrapPlatformCall.ConstructControlThread) {
                    throw AssertionError("Bootstrap constructed its first lane after cutoff")
                }
            }
            drainAcceptedSessionWork(harness)

            assertRequestedStop(harness, start)
            fixture.assertNoCaptureSetup()
            assertEquals(1, fixture.projectionStops.get())
        }
    }

    // Verification: BSP-06
    // Verification: SES-01
    @Test
    fun lateLaneStartOrHandlerReturnCannotResumeCapture() = runTest {
        for (heldCall in listOf(
            BootstrapPlatformCall.StartControlThread,
            BootstrapPlatformCall.StartCaptureThread,
            BootstrapPlatformCall.ConstructControlHandler,
            BootstrapPlatformCall.ConstructCaptureHandler,
        )) {
            val fixture = BootstrapFixture()
            fixture.harness(workerThreadCount = 2).use { harness ->
                val platformCall = HeldCall()
                harness.onBootstrapPlatformCall { call ->
                    if (call == heldCall) platformCall.hold()
                }
                val start = beginStart(harness)
                val bootstrap = checkNotNull(harness.enterNextWorker())
                val (stopped, finalStats) = try {
                    platformCall.awaitEntered()
                    // A second worker can finish Bootstrap retirement while the platform call is still entered.
                    requestStopAndDrainSession(harness)
                    assertRequestedStop(harness, start) to harness.session.stats.value
                } finally {
                    platformCall.release()
                    bootstrap.awaitSuccessfulCompletion()
                }
                drainAcceptedSessionWork(harness)

                val startFailure = assertFailsWith<IllegalStateException> {
                    withTimeout(1.seconds) { harness.session.start(PARAMETERS) }
                }
                assertFalse(startFailure is CancellationException, heldCall.name)
                assertFailsWith<IllegalStateException> {
                    harness.session.updateParameters(PARAMETERS.copy(outputSize = OutputSize.ScaleFactor(0.5)))
                }
                assertEquals(stopped, harness.session.state.value, heldCall.name)
                assertEquals(finalStats, harness.session.stats.value, heldCall.name)
                fixture.assertNoCaptureSetup()
                assertEquals(1, fixture.projectionStops.get(), heldCall.name)
            }
        }
    }

    private fun CoroutineScope.beginStart(harness: SessionHarness): Deferred<Throwable?> =
        async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { harness.session.start(PARAMETERS) }.exceptionOrNull()
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun TestScope.observeActive(harness: SessionHarness): AtomicBoolean {
        val sawActive = AtomicBoolean(false)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            harness.session.state.collect { if (it is ScreenCaptureState.Active) sawActive.set(true) }
        }
        return sawActive
    }

    private suspend fun assertFailedStart(
        harness: SessionHarness,
        start: Deferred<Throwable?>,
        cause: Throwable? = null,
    ): ScreenCaptureState.Failed {
        val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
        assertEquals(ScreenCaptureProblem.InternalFailure, failed.problem)
        assertEquals(PARAMETERS, failed.requestedParameters)
        assertNull(failed.lastOutputInfo)
        val failure = assertIs<ScreenCaptureException>(withTimeout(1.seconds) { start.await() })
        assertEquals(ScreenCaptureProblem.InternalFailure, failure.problem)
        if (cause != null) assertSame(cause, failure.cause)
        withTimeout(1.seconds) { harness.session.stop() }
        return failed
    }

    private suspend fun assertRequestedStop(
        harness: SessionHarness,
        start: Deferred<Throwable?>,
    ): ScreenCaptureState.Stopped {
        val stopped = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
        assertEquals(ScreenCaptureStopReason.Requested, stopped.reason)
        assertEquals(PARAMETERS, stopped.requestedParameters)
        assertNull(stopped.lastOutputInfo)
        assertIs<CancellationException>(withTimeout(1.seconds) { start.await() })
        withTimeout(1.seconds) { harness.session.stop() }
        return stopped
    }

    private class BootstrapFixture {
        val platform = CapturePlatformFixture()
        val encoder = RecordingRgbaEncoderSession()
        val projectionStops = AtomicInteger()

        init {
            every { platform.projection.stop() } answers { projectionStops.incrementAndGet() }
            every { platform.projectionPlatform.stop(refEq(platform.projection)) } answers { projectionStops.incrementAndGet() }
        }

        fun harness(
            workerThreadCount: Int = 1,
            bootstrapFault: BootstrapFault = BootstrapFault.None,
            afterWorkerDispatch: (Boolean) -> Unit = {},
        ) = SessionHarness(
            workerThreadCount = workerThreadCount,
            bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
            bootstrapFault = bootstrapFault,
            metrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320),
            platformSdkInt = Build.VERSION_CODES.TIRAMISU,
            projection = platform.projection,
            projectionPlatform = platform.projectionPlatform,
            eglPlatform = platform.eglPlatform,
            glesPlatform = platform.glesPlatform,
            targetPlatform = platform.targetPlatform,
            encoderSessionOverride = encoder,
            afterWorkerDispatch = afterWorkerDispatch,
        )

        fun assertNoCaptureSetup() {
            verify(exactly = 0) {
                platform.projectionPlatform.registerCallback(refEq(platform.projection), any(), any())
                platform.projectionPlatform.createVirtualDisplay(refEq(platform.projection), any(), any(), any())
            }
            verify { platform.eglPlatform wasNot Called }
            verify { platform.glesPlatform wasNot Called }
            verify { platform.targetPlatform wasNot Called }
            assertTrue(encoder.preparations.isEmpty())
            assertTrue(encoder.submissions.isEmpty())
        }

        fun assertCallbackAndDisplayRetired() {
            val callback = slot<MediaProjection.Callback>()
            verify(exactly = 1) {
                platform.projectionPlatform.registerCallback(refEq(platform.projection), capture(callback), any())
            }
            verify(exactly = 1) {
                platform.projectionPlatform.unregisterCallback(refEq(platform.projection), refEq(callback.captured))
                platform.projectionPlatform.release(refEq(platform.virtualDisplay))
            }
        }
    }

    private class HeldCall {
        private val entered = CountDownLatch(1)
        private val released = CountDownLatch(1)

        fun hold() {
            entered.countDown()
            check(released.await(5L, TimeUnit.SECONDS)) { "Held call was not released" }
        }

        fun awaitEntered() {
            check(entered.await(5L, TimeUnit.SECONDS)) { "Held call was not entered" }
        }

        fun release() = released.countDown()
    }

    private companion object {
        val PARAMETERS = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
    }
}
