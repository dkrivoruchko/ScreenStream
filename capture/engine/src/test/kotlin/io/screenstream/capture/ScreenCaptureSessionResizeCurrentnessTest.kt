package io.screenstream.capture

import android.os.Build
import io.mockk.verify
import io.screenstream.capture.encoder.CaptureRevision
import io.screenstream.capture.encoder.EncoderInputEvents
import io.screenstream.capture.encoder.EncoderInputFailure
import io.screenstream.capture.encoder.EncoderInputResult
import io.screenstream.capture.encoder.EncoderSession
import io.screenstream.capture.encoder.EncodingInputSettlement
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.testutil.ControlledNonInlineDispatcher
import io.screenstream.capture.testutil.RecordingRgbaEncoderSession
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.CapturePlatformFixture
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.requestStopAndDrainSession
import io.screenstream.capture.testutil.SessionHarness
import kotlinx.coroutines.async
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.nanoseconds

/**
 * Exercises authoritative resize through the Coordinator and Capture owner with controlled platform and output fixtures.
 * Explicit Capture entry lets the old read overlap adoption. The lender records how its exact loan settles,
 * which bytes reach the replacement revision, and what gets counted.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
@LooperMode(LooperMode.Mode.PAUSED)
internal class ScreenCaptureSessionResizeCurrentnessTest {
    // Verification: SES-03
    // Verification: SES-06
    // Verification: SES-07
    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun enteredOldReadSettlesStaleAcrossAdoptionBeforeReplacementReadsAndPublishes() = runTest {
        val platform = CapturePlatformFixture()
        val encoder = RecordingRgbaEncoderSession()
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        SessionHarness(
            bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
            metrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320),
            platformSdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            projection = platform.projection,
            projectionPlatform = platform.projectionPlatform,
            eglPlatform = platform.eglPlatform,
            glesPlatform = platform.glesPlatform,
            targetPlatform = platform.targetPlatform,
            encoderSessionOverride = encoder,
        ).use { harness ->
            try {
                startWithAuthoritativeResize(harness, platform, parameters, widthPx = 8, heightPx = 6)
                val baselineStats = harness.session.stats.value

                harness.clock.setDefaultNanos(1_000_000_000L)
                platform.deliverSourceFrame(rgbaSeed = 31)
                check(harness.enterNextControlTask())
                val oldLoan = encoder.borrowed.single()
                val oldRead = checkNotNull(harness.claimNextCaptureTask())
                // Hold the old read while Control commits the resize. Its later return still settles the exact
                // borrowed buffer, even after the old revision loses output admission.
                harness.clock.enqueueValue(1_100_000_000L)
                platform.runOnceDuringNextReadback { view ->
                    assertSame(oldLoan.buffer, view)
                    assertEquals(8 * 6 * 4, view.capacity())

                    platform.deliverCapturedContentResize(widthPx = 6, heightPx = 4)
                    check(harness.enterNextControlTask())

                    assertIs<ScreenCaptureState.Reconfiguring>(harness.session.state.value)
                    assertEquals(listOf(oldLoan), encoder.borrowed)
                    assertTrue(encoder.discarded.isEmpty())
                    assertTrue(encoder.submissions.isEmpty())
                    platform.verifyNoProjectionTopologyChanges()
                    harness.clock.enqueueValue(1_100_000_123L)
                }

                oldRead.run()
                assertEquals(31.toByte(), oldLoan.buffer[0])
                check(harness.enterNextControlTask())
                harness.driveUntil {
                    val state = harness.session.state.value
                    (state is ScreenCaptureState.Active) &&
                            (state.outputInfo.captureGeometry.widthPx == 6) &&
                            (state.outputInfo.captureGeometry.heightPx == 4) &&
                            (harness.session.stats.value.staleInputDropCount == (baselineStats.staleInputDropCount + 1L))
                }

                val settledStats = harness.session.stats.value
                assertEquals(baselineStats.capturedFrameCount + 1L, settledStats.capturedFrameCount)
                assertEquals(baselineStats.staleInputDropCount + 1L, settledStats.staleInputDropCount)
                assertEquals(123.nanoseconds, settledStats.averageReadbackDuration)
                assertSame(oldLoan, encoder.discarded.single())
                assertEquals(listOf(oldLoan), encoder.borrowed)
                assertTrue(encoder.submissions.isEmpty())
                platform.verifyAuthoritativeResizeBoundaries(widthPx = 6, heightPx = 4, densityDpi = 320)

                harness.clock.setDefaultNanos(2_000_000_000L)
                platform.deliverSourceFrame(rgbaSeed = 89)
                harness.driveUntil { encoder.submissions.size == 1 }

                val replacement = encoder.submissions.single()
                val current = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
                assertSame(current.outputInfo, replacement.revision.outputInfo)
                assertEquals(CaptureGeometry.create(6, 4, 320), current.outputInfo.captureGeometry)
                assertEquals(ImageSize.create(6, 4), current.outputInfo.finalImageSize)
                assertEquals(CaptureRevision.Status.Active, replacement.statusAtSubmit)
                assertSame(encoder.borrowed.last(), replacement.loan)
                assertNotSame(oldLoan, replacement.loan)
                assertNotSame(oldLoan.buffer, replacement.loan.buffer)
                val freshRgba = replacement.copyPixels()
                assertEquals(6 * 4 * 4, freshRgba.size)
                assertEquals(89.toByte(), freshRgba[0])
                assertSame(oldLoan, encoder.discarded.single())
                assertEquals(2, encoder.borrowed.size)
                assertEquals(baselineStats.staleInputDropCount + 1L, harness.session.stats.value.staleInputDropCount)
                assertEquals(baselineStats.capturedFrameCount + 2L, harness.session.stats.value.capturedFrameCount)
                assertEquals(2, platform.sourceUpdateCount())
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: SES-07
    @Test
    fun rawSinkAccountsForReadbackStaleWorkAndInputFailure() = runTest {
        val platform = CapturePlatformFixture()
        val submitFailure = IllegalStateException("raw sink rejected submitted input")
        val submitted = AtomicInteger()
        val rgbaEncoderSession = RecordingRgbaEncoderSession(
            discardInput = {
                EncoderInputFailure(ScreenCaptureProblem.ResourceExhausted, IllegalStateException("discard failed"))
            },
            submitInput = { _, _ ->
                if (submitted.incrementAndGet() == 2) throw submitFailure
                EncodingInputSettlement.Settled
            },
        )
        SessionHarness(
            bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
            metrics = CaptureMetrics(8, 6, 320),
            platformSdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            projection = platform.projection,
            projectionPlatform = platform.projectionPlatform,
            eglPlatform = platform.eglPlatform,
            glesPlatform = platform.glesPlatform,
            targetPlatform = platform.targetPlatform,
            encoderSessionOverride = rgbaEncoderSession,
        ).use { harness ->
            try {
                val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
                startWithAuthoritativeResize(harness, platform, parameters, widthPx = 8, heightPx = 6)
                harness.clock.setDefaultNanos(1_000_000_000L)
                platform.deliverSourceFrame(rgbaSeed = 31)
                check(harness.enterNextControlTask())
                val oldLoan = rgbaEncoderSession.borrowed.single()
                val first = checkNotNull(harness.claimNextCaptureTask())
                harness.clock.enqueueValue(1_100_000_000L)
                platform.runOnceDuringNextReadback { carrier ->
                    assertSame(oldLoan.buffer, carrier)
                    platform.deliverCapturedContentResize(widthPx = 6, heightPx = 4)
                    check(harness.enterNextControlTask())
                    harness.clock.enqueueValue(1_100_000_123L)
                }
                first.run()
                harness.driveUntil {
                    (harness.session.state.value as? ScreenCaptureState.Active)?.outputInfo?.finalImageSize == ImageSize.create(6, 4) &&
                            harness.session.stats.value.staleInputDropCount == 1L
                }
                assertSame(oldLoan, rgbaEncoderSession.discarded.single())
                assertTrue(rgbaEncoderSession.submissions.isEmpty())
                assertEquals(1L, harness.session.stats.value.failedInputDropCount)
                assertEquals(123.nanoseconds, harness.session.stats.value.averageReadbackDuration)

                harness.clock.setDefaultNanos(2_000_000_000L)
                platform.deliverSourceFrame(rgbaSeed = 89)
                harness.driveUntil { rgbaEncoderSession.submissions.size == 1 }
                val successor = rgbaEncoderSession.submissions.single()
                val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
                assertSame(active.outputInfo, successor.revision.outputInfo)
                assertNotSame(oldLoan, successor.loan)
                assertEquals(89.toByte(), successor.copyPixels()[0])
                assertEquals(2L, harness.session.stats.value.capturedFrameCount)

                harness.clock.setDefaultNanos(3_000_000_000L)
                platform.deliverSourceFrame(rgbaSeed = 97)
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Failed }
                assertSame(oldLoan, rgbaEncoderSession.discarded.single())
                assertEquals(2, rgbaEncoderSession.submissions.size)
                assertEquals(97.toByte(), rgbaEncoderSession.submissions.last().copyPixels()[0])
                assertSame(ScreenCaptureProblem.InternalFailure, assertIs<ScreenCaptureState.Failed>(harness.session.state.value).problem)
                val final = harness.session.stats.value
                assertEquals(1L, final.staleInputDropCount)
                assertEquals(2L, final.failedInputDropCount)
                assertEquals(3L, final.capturedFrameCount)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: SES-08
    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun logicalStopSettlesWhilePluginWaitsForOldLayoutRetirement() = runTest {
        val platform = CapturePlatformFixture()
        val replacementCleanupEntered = CountDownLatch(1)
        val replacementCleanupMayReturn = CountDownLatch(1)
        val cutoffReached = CountDownLatch(1)
        val installedLayout = AtomicReference<Rgba8888Layout?>()
        val preparations = CopyOnWriteArrayList<Rgba8888Layout>()
        val setupCount = AtomicInteger()
        val cutoffCount = AtomicInteger()
        val borrowCount = AtomicInteger()
        val closeCount = AtomicInteger()
        lateinit var workerDispatcher: ControlledNonInlineDispatcher
        val encoderSession = object : EncoderSession {
            override fun prepare(layout: Rgba8888Layout, events: EncoderInputEvents) {
                preparations += layout
                val oldLayout = installedLayout.get()
                if (oldLayout == null) {
                    installedLayout.set(layout)
                    setupCount.incrementAndGet()
                    events.prepared()
                    return
                }
                check(
                    workerDispatcher.tryDispatch {
                        replacementCleanupEntered.countDown()
                        check(replacementCleanupMayReturn.await(5, TimeUnit.SECONDS)) { "The test did not release old-layout cleanup" }
                        check(installedLayout.compareAndSet(oldLayout, null))
                        if (cutoffReached.count == 0L) {
                            events.prepared(EncoderInputFailure(ScreenCaptureProblem.InternalFailure, null))
                        } else {
                            installedLayout.set(layout)
                            setupCount.incrementAndGet()
                            events.prepared()
                        }
                    },
                )
            }

            override fun tryBorrow(): EncoderInputResult {
                borrowCount.incrementAndGet()
                error("No source image was sent")
            }

            override fun requestCutoff() {
                cutoffCount.incrementAndGet()
                cutoffReached.countDown()
            }

            override fun requestClose() {
                check(installedLayout.get() == null) { "The old layout must settle before session close" }
                closeCount.incrementAndGet()
            }
        }
        SessionHarness(
            workerThreadCount = 2,
            bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
            metrics = CaptureMetrics(8, 6, 320),
            platformSdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            projection = platform.projection,
            projectionPlatform = platform.projectionPlatform,
            eglPlatform = platform.eglPlatform,
            glesPlatform = platform.glesPlatform,
            targetPlatform = platform.targetPlatform,
            encoderSessionOverride = encoderSession,
        ).use { harness ->
            workerDispatcher = harness.workerDispatcher
            try {
                val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
                startWithAuthoritativeResize(harness, platform, parameters, widthPx = 8, heightPx = 6)
                harness.drainWorkerTasks()
                val oldLayout = checkNotNull(installedLayout.get())
                platform.deliverCapturedContentResize(widthPx = 6, heightPx = 4)
                harness.driveUntil { workerDispatcher.pendingCount() > 0 }
                val replacing = checkNotNull(harness.enterNextWorker())
                assertTrue(replacementCleanupEntered.await(5, TimeUnit.SECONDS))
                assertIs<ScreenCaptureState.Reconfiguring>(harness.session.state.value)

                val stop = async(UnconfinedTestDispatcher(testScheduler)) { harness.session.stop() }
                harness.driveUntil { stop.isCompleted }
                stop.await()
                assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
                verify(exactly = 1) { platform.projectionPlatform.stop(refEq(platform.projection)) }
                assertSame(oldLayout, installedLayout.get())
                assertEquals(0, closeCount.get())
                assertEquals(2, preparations.size)
                val (initialLayout, replacementLayout) = preparations
                assertSame(oldLayout, initialLayout)
                assertEquals(6, replacementLayout.widthPx)
                assertEquals(4, replacementLayout.heightPx)
                assertEquals(0, borrowCount.get())

                // Logical stop and the plugin's physical entry fence are separate receipts.
                assertTrue(cutoffReached.await(5, TimeUnit.SECONDS))
                replacementCleanupMayReturn.countDown()
                replacing.awaitSuccessfulCompletion()
                harness.drainWorkerTasks()
                assertNull(installedLayout.get())
                assertEquals(1, cutoffCount.get())
                assertEquals(1, closeCount.get())
                assertEquals(2, preparations.size)
                assertEquals(1, setupCount.get())
                assertEquals(0, borrowCount.get())
            } finally {
                replacementCleanupMayReturn.countDown()
                requestStopAndDrainSession(harness)
            }
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun kotlinx.coroutines.test.TestScope.startWithAuthoritativeResize(
        harness: SessionHarness,
        platform: CapturePlatformFixture,
        parameters: ScreenCaptureParameters,
        widthPx: Int,
        heightPx: Int,
    ): ScreenCaptureState.Active {
        val start = async(UnconfinedTestDispatcher(testScheduler)) {
            harness.session.start(parameters)
        }
        harness.driveUntil(platform::initialVirtualDisplayReturned)
        platform.deliverCapturedContentResize(widthPx, heightPx)
        harness.driveUntil { harness.session.state.value is ScreenCaptureState.Active }
        start.await()
        return assertIs<ScreenCaptureState.Active>(harness.session.state.value)
    }
}
