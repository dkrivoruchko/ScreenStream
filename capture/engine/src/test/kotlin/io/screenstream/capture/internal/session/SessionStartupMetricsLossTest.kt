package io.screenstream.capture.internal.session

import android.os.Build
import android.view.Surface
import io.mockk.every
import io.mockk.verify
import io.screenstream.capture.CaptureGeometry
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.sink.BorrowResult
import io.screenstream.capture.sink.InputFailure
import io.screenstream.capture.sink.RecordingRgbaSession
import io.screenstream.capture.sink.RgbaPreparation
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.N])
@LooperMode(LooperMode.Mode.PAUSED)
internal class SessionStartupMetricsLossTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    private val initial = CaptureMetrics(8, 6, 320)
    private val platform by lazy { CapturePlatformFixture() }

    @Test
    fun openDuringMetricsLossWaitsForRecoveredGeometryBeforePreparingInput() = withStartup(metrics = null) { harness, start, sink ->
        harness.drainAcceptedWork()
        harness.emitMetrics(null)
        harness.drainAcceptedWork()
        assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
        assertFalse(start.isCompleted)
        assertTrue(sink.preparedLayouts.isEmpty())

        harness.emitMetrics(initial)
        harness.loseMetricsBeforeCaptureReturns()
        platform.deliverSourceFrame(rgbaSeed = 13)
        harness.emitMetrics(null)
        harness.drainAcceptedWork()
        assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
        assertFalse(start.isCompleted)
        assertTrue(sink.preparedLayouts.isEmpty())
        assertTrue(sink.borrowed.isEmpty())

        harness.emitMetrics(CaptureMetrics(6, 4, 480))
        harness.drainAcceptedWork()
        val output = assertIs<ScreenCaptureState.Active>(harness.session.state.value).outputInfo
        assertEquals(ScreenCaptureStart.Ready, start.await().getOrThrow())
        assertEquals(CaptureGeometry.create(6, 4, 480), output.captureGeometry)
        val layout = sink.preparedLayouts.single()
        assertEquals(6, layout.widthPx)
        assertEquals(4, layout.heightPx)
        verify(exactly = 1) { platform.projectionPlatform.createVirtualDisplay(refEq(platform.projection), any(), any(), any()) }
        platform.deliverSourceFrame(rgbaSeed = 17)
        harness.drainAcceptedWork()
        assertSubmittedRgba(sink.submissions.single(), output, seed = 17)
    }

    @Test
    fun projectionDenialDuringMetricsLossStillFailsStartup() = withStartup { harness, start, _ ->
        val failure = SecurityException("Projection denied")
        platform.onInitialDisplayCreation = { throw failure }
        harness.loseMetricsBeforeCaptureReturns()
        val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
        assertEquals(ScreenCaptureProblem.CaptureUnavailable, failed.problem)
        val startFailure = assertIs<ScreenCaptureException>(start.await().exceptionOrNull())
        assertEquals(failed.problem, startFailure.problem)
        assertSame(failure, startFailure.cause)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun successfulResizeDuringMetricsLossWaitsForRecoveryWithoutResizingAgain() = withStartup { harness, start, sink ->
        harness.assertWaitingForFirstResize(start, sink)
        platform.deliverCapturedContentResize(6, 4)
        harness.loseMetricsBeforeCaptureReturns()
        assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
        assertFalse(start.isCompleted)
        assertTrue(sink.preparedLayouts.isEmpty())
        verify(exactly = 1) { platform.projectionPlatform.resize(refEq(platform.virtualDisplay), 6, 4, 320) }

        harness.emitMetrics(initial)
        harness.drainAcceptedWork()
        val output = assertIs<ScreenCaptureState.Active>(harness.session.state.value).outputInfo
        assertEquals(ScreenCaptureStart.Ready, start.await().getOrThrow())
        assertEquals(CaptureGeometry.create(6, 4, 320), output.captureGeometry)
        verify(exactly = 1) { platform.projectionPlatform.createVirtualDisplay(refEq(platform.projection), any(), any(), any()) }
        verify(exactly = 1) { platform.projectionPlatform.resize(refEq(platform.virtualDisplay), 6, 4, 320) }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun obsoleteTargetDenialAllowsRecoveryWithTheLatestResize() = withStartup { harness, start, sink ->
        harness.assertWaitingForFirstResize(start, sink)
        platform.failNextReplacementSurfaceTextureCreation(Surface.OutOfResourcesException("Target denied"))
        platform.deliverCapturedContentResize(6, 4)
        harness.loseMetricsBeforeCaptureReturns()
        platform.deliverCapturedContentResize(4, 6)
        harness.drainAcceptedWork()
        assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
        assertFalse(start.isCompleted)
        assertTrue(sink.preparedLayouts.isEmpty())

        harness.emitMetrics(CaptureMetrics(10, 12, 480))
        harness.drainAcceptedWork()
        val output = assertIs<ScreenCaptureState.Active>(harness.session.state.value).outputInfo
        assertEquals(ScreenCaptureStart.Ready, start.await().getOrThrow())
        assertEquals(CaptureGeometry.create(4, 6, 480), output.captureGeometry)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun ownerInvalidationDuringObsoleteResizeFailsStartup() = withStartup { harness, start, sink ->
        harness.assertWaitingForFirstResize(start, sink)
        val failure = IllegalStateException("Resize failed after replacement")
        every { platform.projectionPlatform.resize(any(), any(), any(), any()) } throws failure
        platform.deliverCapturedContentResize(6, 4)
        harness.loseMetricsBeforeCaptureReturns()
        val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
        assertEquals(ScreenCaptureProblem.InternalFailure, failed.problem)
        val startFailure = assertIs<ScreenCaptureException>(start.await().exceptionOrNull())
        assertEquals(failed.problem, startFailure.problem)
        assertTrue(generateSequence(startFailure.cause, Throwable::cause).any { it === failure })
    }

    @Test
    fun obsoletePreparationFailureDoesNotPreventSameSizeRecovery() {
        val pending = HeldPreparations()
        withStartup(pending = pending) { harness, start, sink ->
            harness.drainAcceptedWork()
            harness.emitMetrics(null)
            harness.drainAcceptedWork()
            pending.reject()
            harness.drainAcceptedWork()
            assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
            assertFalse(start.isCompleted)

            harness.emitMetrics(initial)
            harness.drainAcceptedWork()
            assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
            assertFalse(start.isCompleted)
            assertFreshPreparation(sink)
            pending.ready()
            harness.drainAcceptedWork()
            assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            assertEquals(ScreenCaptureStart.Ready, start.await().getOrThrow())
            verify(exactly = 1) { platform.projectionPlatform.createVirtualDisplay(refEq(platform.projection), any(), any(), any()) }
            verify(exactly = 0) { platform.projectionPlatform.resize(refEq(platform.virtualDisplay), any(), any(), any()) }
        }
    }

    @Test
    fun recoveryWaitsForOutstandingPreparationThenRequiresFreshReadiness() {
        val pending = HeldPreparations()
        withStartup(pending = pending) { harness, start, sink ->
            harness.drainAcceptedWork()
            val outstanding = sink.preparations.single()
            harness.emitMetrics(null)
            harness.drainAcceptedWork()
            harness.emitMetrics(initial)
            harness.drainAcceptedWork()
            assertSame(outstanding, sink.preparations.single())
            assertFalse(start.isCompleted)
            assertEquals(ScreenCaptureState.Starting, harness.session.state.value)

            pending.ready()
            harness.drainAcceptedWork()
            assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
            assertFalse(start.isCompleted)
            assertFreshPreparation(sink)
            pending.ready()
            harness.drainAcceptedWork()
            assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            assertEquals(ScreenCaptureStart.Ready, start.await().getOrThrow())
        }
    }

    @Test
    fun layoutFailureDuringObsoletePreparationFailsStartup() {
        val pending = HeldPreparations()
        withStartup(pending = pending) { harness, start, sink ->
            harness.drainAcceptedWork()
            harness.emitMetrics(null)
            harness.drainAcceptedWork()
            val cause = IllegalStateException("Layout exceeded storage capacity")
            // A layout failure does not discharge the outstanding preparation.
            sink.preparations.single().reportLayoutFailure(InputFailure(ScreenCaptureProblem.ResourceExhausted, cause))
            pending.ready()
            harness.drainAcceptedWork()
            val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
            assertEquals(ScreenCaptureProblem.ResourceExhausted, failed.problem)
            val startFailure = assertIs<ScreenCaptureException>(start.await().exceptionOrNull())
            assertEquals(failed.problem, startFailure.problem)
            assertTrue(generateSequence(startFailure.cause, Throwable::cause).any { it === cause })
        }
    }

    @Test
    fun metricsLossDoesNotExtendStartupDeadline() = withStartup { harness, start, _ ->
        harness.driveUntil { harness.pendingCaptureTaskCount() > 0 }
        harness.clock.setDefaultNanos(9.seconds.inWholeNanoseconds)
        harness.loseMetricsBeforeCaptureReturns()
        assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
        harness.clock.setDefaultNanos(10.seconds.inWholeNanoseconds)
        checkNotNull(harness.enterNextDelayedEntry()).awaitSuccessfulCompletion()
        harness.drainAcceptedWork()
        val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
        assertEquals(ScreenCaptureProblem.CaptureUnavailable, failed.problem)
        assertEquals(failed.problem, assertIs<ScreenCaptureException>(start.await().exceptionOrNull()).problem)
    }

    private fun assertFreshPreparation(sink: RecordingRgbaSession) {
        val preparations = sink.preparations
        assertEquals(2, preparations.size)
        val (previous, current) = preparations
        assertNotSame(previous, current)
        assertTrue(previous.layout.hasSameDimensionsAs(current.layout))
        assertEquals(0, sink.borrowAttempts)
    }

    private fun SessionHarness.assertWaitingForFirstResize(start: Deferred<Result<ScreenCaptureStart>>, sink: RecordingRgbaSession) {
        drainAcceptedWork()
        check(platform.initialVirtualDisplayReturned())
        assertEquals(ScreenCaptureState.Starting, session.state.value)
        assertFalse(start.isCompleted)
        assertTrue(sink.preparations.isEmpty())
    }

    // Keep the dispatched Open or Apply out of the queue while Control adopts the outage.
    private fun SessionHarness.loseMetricsBeforeCaptureReturns() {
        driveUntil { pendingCaptureTaskCount() > 0 }
        val capture = checkNotNull(claimNextCaptureTask())
        try {
            emitMetrics(null)
            drainAcceptedWork()
        } finally {
            capture.run()
        }
        drainAcceptedWork()
    }

    private class HeldPreparations {
        private class Pending(val input: RgbaPreparation, val lend: () -> BorrowResult)

        private var pending: Pending? = null
        val sink = RecordingRgbaSession(prepareInput = { input, lend ->
            check(pending == null) { "Previous preparation has not settled" }
            pending = Pending(input, lend)
        })

        private fun takePending(): Pending = checkNotNull(pending).also { pending = null }

        fun ready() {
            val preparation = takePending()
            preparation.input.ready(preparation.lend)
        }

        fun reject() {
            takePending().input.reject(InputFailure(ScreenCaptureProblem.ResourceExhausted))
        }

        fun settleAfterCutoff() {
            if (pending != null) reject()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun withStartup(
        metrics: CaptureMetrics? = initial,
        pending: HeldPreparations? = null,
        scenario: suspend (SessionHarness, Deferred<Result<ScreenCaptureStart>>, RecordingRgbaSession) -> Unit,
    ) = runTest {
        val sink = pending?.sink ?: RecordingRgbaSession()
        val request = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        SessionHarness(
            metrics = metrics,
            platformSdkInt = Build.VERSION.SDK_INT,
            platform = platform,
            sinkSession = sink,
        ).use { harness ->
            try {
                val start = async(UnconfinedTestDispatcher(testScheduler)) {
                    runCatching { harness.session.start(request) }
                }
                scenario(harness, start, sink)
                when (val state = harness.session.state.value) {
                    is ScreenCaptureState.Active -> {
                        assertEquals(request, state.requestedParameters)
                        assertEquals(request, state.outputInfo.parameters)
                        val layout = sink.preparedLayouts.last()
                        val size = state.outputInfo.finalImageSize
                        assertEquals(size.widthPx, layout.widthPx)
                        assertEquals(size.heightPx, layout.heightPx)
                    }

                    is ScreenCaptureState.Failed -> {
                        assertEquals(request, state.requestedParameters)
                        assertNull(state.lastOutputInfo)
                        assertEquals(0, sink.borrowAttempts)
                        assertTrue(sink.borrowed.isEmpty())
                    }

                    else -> error("Unexpected startup state: $state")
                }
            } finally {
                harness.session.requestStop()
                pending?.settleAfterCutoff()
                requestStopAndDrainSession(harness)
            }
            assertEquals(harness.session.state.value, harness.session.awaitStopped())
            assertEquals(1, platform.projectionStopCount())
            assertEquals(1, platform.projectionStopReturnCount())
            assertEquals(1, sink.closeRequestCount)
        }
    }
}
