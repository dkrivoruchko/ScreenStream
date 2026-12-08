package io.screenstream.capture


import android.media.projection.MediaProjection
import android.os.Build
import io.mockk.Called
import io.mockk.Runs
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import io.screenstream.capture.internal.capture.EglPlatform
import io.screenstream.capture.internal.capture.GlesPlatform
import io.screenstream.capture.internal.capture.ProjectionPlatform
import io.screenstream.capture.internal.capture.TargetPlatform
import io.screenstream.capture.testutil.RecordingRgbaEncoderSession
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.CapturePlatformFixture
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.drainAcceptedSessionWork
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.requestStopAndDrainSession
import io.screenstream.capture.testutil.SessionHarness
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/*
 * Public Bootstrap contract evidence through the real Session Coordinator.
 *
 * Injected platform outcomes and manual task entry arrange the scenario. Public start and State outcomes
 * establish the result. Projection calls distinguish Bootstrap-owned retirement from Capture-owned retirement.
 * Private checkpoints and queue shape only arrange the history. HandlerThread quit calls establish request
 * cardinality. Thread termination and full cleanup are separate.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
@LooperMode(LooperMode.Mode.PAUSED)
internal class ScreenCaptureSessionBootstrapTest {
    // Verification: SES-08
    // Verification: SES-01
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun cancelledEnteredStopStillStopsNeverStartedSessionAndAnotherWaiterCompletes() = runTest {
        SessionHarness().use { harness ->
            every { harness.projection().stop() } just Runs
            val cancellation = AtomicReference<Throwable?>()
            val cancelled = launch(UnconfinedTestDispatcher(testScheduler)) {
                currentCoroutineContext().cancel()
                cancellation.set(runCatching { harness.session.stop() }.exceptionOrNull())
            }
            cancelled.join()
            assertIs<CancellationException>(cancellation.get())
            assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
            val stopped = async(UnconfinedTestDispatcher(testScheduler)) { harness.session.stop() }
            assertFalse(stopped.isCompleted)
            check(harness.enterNextWorkerSuccessfully())
            stopped.await()
            harness.session.stop()
            assertFailsWith<IllegalStateException> { harness.session.start() }
            verify(exactly = 1) { harness.projection().stop() }
        }
    }

    // Verification: SES-08
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun bootstrapStopFailureIsDurableAndSeparateFromRequestedTerminalState() = runTest {
        SessionHarness().use { harness ->
            val cause = IllegalStateException("bootstrap projection stop failed")
            every { harness.projection().stop() } throws cause
            val stopped = async(UnconfinedTestDispatcher(testScheduler)) { runCatching { harness.session.stop() } }
            assertFalse(stopped.isCompleted)
            check(harness.enterNextWorkerSuccessfully())
            val failure = assertIs<ScreenCaptureException>(stopped.await().exceptionOrNull())
            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            assertSame(cause, failure.cause)
            assertSame(failure, runCatching { harness.session.stop() }.exceptionOrNull())
            assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
            verify(exactly = 1) { harness.projection().stop() }
        }
    }

    // Verification: SES-08
    @Test
    fun rejectedBootstrapRetirementFailsStopWithoutCallingProjectionStop() = runTest {
        SessionHarness().use { harness ->
            harness.workerDispatcher.enqueueReject()
            val failure = assertFailsWith<ScreenCaptureException> { harness.session.stop() }
            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            assertSame(failure, runCatching { harness.session.stop() }.exceptionOrNull())
            assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
            harness.drainWorkerTasks()
            verify(exactly = 0) { harness.projection().stop() }
        }
    }

    // Verification: SES-01
    // Verification: BSP-01
    // Verification: SES-08
    @Test
    fun controlThreadStartFailureFailsStartAndStopsProjectionOnce() = runTest {
        assertFatalBootstrapFault(
            fault = SessionHarness.BootstrapFault.ControlThreadStartThrows,
            expectedControlQuitRequests = 1,
            expectedCaptureQuitRequests = 0,
            verifyLogicalStop = true,
        )
    }

    // Verification: SES-01
    // Verification: BSP-02
    @Test
    fun missingControlLooperFailsStartAndStopsProjectionOnce() = runTest {
        assertFatalBootstrapFault(
            fault = SessionHarness.BootstrapFault.ControlLooperReturnsNull,
            expectedControlQuitRequests = 1,
            expectedCaptureQuitRequests = 0,
        )
    }

    // Verification: SES-01
    // Verification: BSP-03
    @Test
    fun controlHandlerConstructionFailureFailsStartAndStopsProjectionOnce() = runTest {
        assertFatalBootstrapFault(
            fault = SessionHarness.BootstrapFault.ControlHandlerConstructionThrows,
            expectedControlQuitRequests = 1,
            expectedCaptureQuitRequests = 0,
        )
    }

    // Verification: SES-01
    // Verification: BSP-04
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun rejectedFirstControlPostFailsStartAndRetiresProjectionWithoutSeparateRequestStop() = runTest {
        val platforms = CapturePlatformProbes()
        SessionHarness(
            bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
            bootstrapFault = SessionHarness.BootstrapFault.FirstControlPostReturnsFalse,
            projectionPlatform = platforms.projection,
            eglPlatform = platforms.egl,
            glesPlatform = platforms.gles,
            targetPlatform = platforms.target,
        ).use { harness ->
            val projection = harness.projection()
            every { projection.stop() } just Runs
            val initialStats = harness.session.stats.value
            val start = async {
                runCatching { harness.session.start() }.exceptionOrNull()
            }

            try {
                testScheduler.runCurrent()
                val bootstrapTaskHandle = harness.enterNextWorker() ?: error("Accepted Bootstrap work was not retained")
                bootstrapTaskHandle.awaitSuccessfulCompletion()
                testScheduler.runCurrent()

                // Test-seam receipt only: it validates that the arranged post(false) outcome was consumed.
                assertSame(
                    SessionHarness.BootstrapFault.FirstControlPostReturnsFalse,
                    harness.consumedBootstrapFault(),
                )
                val terminal = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
                val terminalStats = harness.session.stats.value
                assertSame(ScreenCaptureProblem.InternalFailure, terminal.problem)
                assertEquals(initialStats, terminalStats)
                val startFailure = assertIs<ScreenCaptureException>(start.await())
                assertSame(ScreenCaptureProblem.InternalFailure, startFailure.problem)
                assertEquals(initialStats, harness.session.stats.value)
                platforms.verifyUntouched()
                verify(exactly = 1) { projection.stop() }
                // The fixture rejects only its first Control post. Drain any subsequently accepted work
                // before checking that Bootstrap never retried.
                drainAcceptedSessionWork(harness)
                assertEquals(1, harness.controlPostCount())
                assertEquals(0, harness.capturePostCount())
                assertEquals(0, harness.metricsSubscriptionCount())

                assertEquals(terminal, harness.session.state.value)
                assertEquals(terminalStats, harness.session.stats.value)
                platforms.verifyUntouched()
                verify(exactly = 1) { harness.controlThread().quitSafely() }
                verify(exactly = 1) { harness.captureThread().quitSafely() }
                confirmVerified(projection)
            } finally {
                try {
                    requestStopAndDrainAcceptedWork(harness)
                } finally {
                    start.cancelAndJoin()
                }
            }
        }
    }

    // Verification: SES-01
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun acceptedFirstControlPostMayEnterDuringCallAndRetiresProjectionOnce() = runTest {
        val platform = CapturePlatformFixture()
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        val projectionStopReturned = AtomicBoolean(false)
        every { platform.projection.stop() } just Runs
        every { platform.projectionPlatform.unregisterCallback(refEq(platform.projection), any()) } just Runs
        every { platform.projectionPlatform.stop(refEq(platform.projection)) } answers {
            projectionStopReturned.set(true)
        }
        SessionHarness(
            bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
            bootstrapFault = SessionHarness.BootstrapFault.FirstControlPostEntersDuringCall,
            metrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320),
            platformSdkInt = Build.VERSION_CODES.TIRAMISU,
            projection = platform.projection,
            projectionPlatform = platform.projectionPlatform,
            eglPlatform = platform.eglPlatform,
            glesPlatform = platform.glesPlatform,
            targetPlatform = platform.targetPlatform,
        ).use { harness ->
            val initialStats = harness.session.stats.value
            val start = async(UnconfinedTestDispatcher(testScheduler)) {
                runCatching { harness.session.start(parameters) }.exceptionOrNull()
            }

            try {
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Active }

                assertSame(
                    SessionHarness.BootstrapFault.FirstControlPostEntersDuringCall,
                    harness.consumedBootstrapFault(),
                )
                assertTrue(start.isCompleted)
                assertNull(start.await())
                assertIs<ScreenCaptureState.Active>(harness.session.state.value)
                assertEquals(initialStats, harness.session.stats.value)

                harness.session.requestStop()
                requestStopAndDrainSession(harness)

                val terminal = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
                val terminalStats = harness.session.stats.value
                assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
                assertEquals(initialStats, terminalStats)
                assertTrue(projectionStopReturned.get(), "Projection stop did not return before capture retirement completed")
                verify(exactly = 1) { platform.projectionPlatform.stop(refEq(platform.projection)) }
                verify(exactly = 1) { platform.projectionPlatform.unregisterCallback(refEq(platform.projection), any()) }
                verify(exactly = 0) { platform.projection.stop() }
            } finally {
                try {
                    requestStopAndDrainAcceptedWork(harness)
                } finally {
                    start.cancelAndJoin()
                }
            }
        }
    }

    // Verification: SES-01
    // Verification: BSP-05
    @Test
    fun firstControlPostExceptionFailsStartupAndStopsProjectionOnce() = runTest {
        assertFatalBootstrapFault(
            fault = SessionHarness.BootstrapFault.FirstControlPostThrows,
            expectedControlQuitRequests = 1,
            expectedCaptureQuitRequests = 1,
        )
    }

    // Verification: SES-01
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun requestStopBeforeBootstrapWorkerEntryMakesLateWorkerCleanupOnly() = runTest {
        val platforms = CapturePlatformProbes()
        SessionHarness(
            bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
            projectionPlatform = platforms.projection,
            eglPlatform = platforms.egl,
            glesPlatform = platforms.gles,
            targetPlatform = platforms.target,
        ).use { harness ->
            val projection = harness.projection()
            every { projection.stop() } just Runs
            val initialStats = harness.session.stats.value
            val start = async(UnconfinedTestDispatcher(testScheduler)) {
                runCatching { harness.session.start() }.exceptionOrNull()
            }

            try {
                assertSame(ScreenCaptureState.Starting, harness.session.state.value)
                assertFalse(start.isCompleted)
                assertEquals(initialStats, harness.session.stats.value)
                platforms.verifyUntouched()
                verify { projection wasNot Called }

                harness.session.requestStop()

                val terminal = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
                val terminalStats = harness.session.stats.value
                assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
                assertEquals(initialStats, terminalStats)
                assertIs<CancellationException>(start.await())
                platforms.verifyUntouched()

                val lateBootstrapTaskHandle = harness.enterNextWorker() ?: error("Accepted bootstrap worker was not retained")
                lateBootstrapTaskHandle.awaitSuccessfulCompletion()

                assertEquals(terminal, harness.session.state.value)
                assertEquals(terminalStats, harness.session.stats.value)
                assertEquals(0, harness.metricsSubscriptionCount())
                platforms.verifyUntouched()
                verify(exactly = 1) { projection.stop() }
                confirmVerified(projection)
            } finally {
                try {
                    requestStopAndDrainAcceptedWork(harness)
                } finally {
                    start.cancelAndJoin()
                }
            }
        }
    }

    // Verification: SES-01
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun requestStopBeforeAcceptedFirstControlEntryMakesLateEntryCleanupOnly() = runTest {
        val platforms = CapturePlatformProbes()
        SessionHarness(
            bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
            projectionPlatform = platforms.projection,
            eglPlatform = platforms.egl,
            glesPlatform = platforms.gles,
            targetPlatform = platforms.target,
        ).use { harness ->
            val projection = harness.projection()
            every { projection.stop() } just Runs
            val initialStats = harness.session.stats.value
            val start = async(UnconfinedTestDispatcher(testScheduler)) {
                runCatching { harness.session.start() }.exceptionOrNull()
            }

            try {
                val bootstrapTaskHandle = harness.enterNextWorker() ?: error("Accepted bootstrap worker was not retained")
                bootstrapTaskHandle.awaitSuccessfulCompletion()
                assertSame(ScreenCaptureState.Starting, harness.session.state.value)
                assertFalse(start.isCompleted)
                assertEquals(initialStats, harness.session.stats.value)
                platforms.verifyUntouched()
                verify { projection wasNot Called }

                harness.session.requestStop()

                val terminal = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
                val terminalStats = harness.session.stats.value
                assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
                assertEquals(initialStats, terminalStats)
                assertIs<CancellationException>(start.await())
                platforms.verifyUntouched()

                check(harness.enterNextControlTask()) { "Accepted first Control work was not retained" }
                val bootstrapRetirementTaskHandle = harness.enterNextWorker() ?: error("Accepted projection retirement was not retained")
                bootstrapRetirementTaskHandle.awaitSuccessfulCompletion()

                assertEquals(terminal, harness.session.state.value)
                assertEquals(terminalStats, harness.session.stats.value)
                assertEquals(0, harness.metricsSubscriptionCount())
                platforms.verifyUntouched()
                verify(exactly = 1) { projection.stop() }
                confirmVerified(projection)
            } finally {
                try {
                    requestStopAndDrainAcceptedWork(harness)
                } finally {
                    start.cancelAndJoin()
                }
            }
        }
    }

    // Verification: SES-01
    // Verification: MET-01
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun requestStopDuringMetricsSubscribeClosesLateHandleOnce() = runTest {
        val platforms = CapturePlatformProbes()
        val encoder = RecordingRgbaEncoderSession()
        SessionHarness(
            bootstrapMode = SessionHarness.BootstrapMode.BlockingMetrics,
            projectionPlatform = platforms.projection,
            eglPlatform = platforms.egl,
            glesPlatform = platforms.gles,
            targetPlatform = platforms.target,
            encoderSessionOverride = encoder,
        ).use { harness ->
            val projection = harness.projection()
            platforms.allowProjectionCleanup(projection)
            val initialStats = harness.session.stats.value
            val start = async(UnconfinedTestDispatcher(testScheduler)) {
                runCatching { harness.session.start() }.exceptionOrNull()
            }

            try {
                check(harness.enterNextWorkerSuccessfully()) { "Bootstrap worker did not complete" }
                check(harness.enterNextControlTask()) { "First Control work was not retained" }
                val metricsTask = checkNotNull(harness.enterNextWorker()) { "Metrics attachment was not retained" }
                assertTrue(harness.awaitMetricsSubscribeEntered())
                harness.emitMetrics(CaptureMetrics(8, 6, 320))
                assertEquals(1, harness.metricsSubscriptionCount())
                assertEquals(0, harness.metricsHandleCloseCount())
                assertSame(ScreenCaptureState.Starting, harness.session.state.value)
                assertFalse(start.isCompleted)
                platforms.verifyUntouched()

                harness.session.requestStop()
                driveControlUntilStopped(harness)
                val terminal = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
                assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
                assertNull(terminal.lastOutputInfo)
                assertEquals(initialStats, harness.session.stats.value)
                assertEquals(0, harness.metricsHandleCloseCount())
                assertIs<CancellationException>(withTimeout(1.seconds) { start.await() })
                platforms.verifyUntouched()

                harness.releaseMetricsSubscribeReturn()
                metricsTask.awaitSuccessfulCompletion()
                driveWorkersUntil(harness) { harness.metricsHandleCloseCount() == 1 }
                requestStopAndDrainAcceptedWork(harness)

                assertSame(terminal, harness.session.state.value)
                assertEquals(initialStats, harness.session.stats.value)
                assertEquals(1, harness.metricsHandleCloseCount())
                assertTrue(encoder.preparations.isEmpty())
                assertTrue(encoder.borrowed.isEmpty())
                platforms.verifyProjectionCleanupOnly(projection)
                verify { projection wasNot Called }
            } finally {
                try {
                    harness.releaseMetricsSubscribeReturn()
                    requestStopAndDrainAcceptedWork(harness)
                } finally {
                    start.cancelAndJoin()
                }
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun TestScope.assertFatalBootstrapFault(
        fault: SessionHarness.BootstrapFault,
        expectedControlQuitRequests: Int,
        expectedCaptureQuitRequests: Int,
        verifyLogicalStop: Boolean = false,
    ) {
        val platforms = CapturePlatformProbes()
        SessionHarness(
            bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
            bootstrapFault = fault,
            projectionPlatform = platforms.projection,
            eglPlatform = platforms.egl,
            glesPlatform = platforms.gles,
            targetPlatform = platforms.target,
        ).use { harness ->
            val projection = harness.projection()
            every { projection.stop() } just Runs
            val initialStats = harness.session.stats.value
            val start = async {
                runCatching { harness.session.start() }.exceptionOrNull()
            }

            try {
                testScheduler.runCurrent()
                assertSame(ScreenCaptureState.Starting, harness.session.state.value)
                assertFalse(start.isCompleted)
                platforms.verifyUntouched()
                verify { projection wasNot Called }

                val bootstrapTaskHandle = harness.enterNextWorker() ?: error("Accepted Bootstrap work was not retained")
                bootstrapTaskHandle.awaitSuccessfulCompletion()
                harness.drainWorkerTasks()
                testScheduler.runCurrent()

                assertSame(fault, harness.consumedBootstrapFault())
                val terminal = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
                val terminalStats = harness.session.stats.value
                assertSame(ScreenCaptureProblem.InternalFailure, terminal.problem)
                assertEquals(initialStats, terminalStats)
                val startFailure = assertIs<ScreenCaptureException>(withTimeout(1.seconds) { start.await() })
                assertSame(ScreenCaptureProblem.InternalFailure, startFailure.problem)
                assertEquals(ScreenCaptureParameters.DEFAULT, terminal.requestedParameters)
                assertNull(terminal.lastOutputInfo)
                if (verifyLogicalStop) {
                    withTimeout(1.seconds) { harness.session.stop() }
                    assertSame(terminal, harness.session.state.value)
                }
                platforms.verifyUntouched()
                verify(exactly = expectedControlQuitRequests) { harness.controlThread().quitSafely() }
                verify(exactly = expectedCaptureQuitRequests) { harness.captureThread().quitSafely() }
                verify(exactly = 1) { projection.stop() }
                confirmVerified(projection)
            } finally {
                try {
                    requestStopAndDrainAcceptedWork(harness)
                } finally {
                    start.cancelAndJoin()
                }
            }
        }
    }

    private fun driveControlUntilStopped(harness: SessionHarness) {
        repeat(ACCEPTED_WORK_LIMIT) {
            if (harness.session.state.value is ScreenCaptureState.Stopped) return
            check(harness.enterNextControlTask()) { "Control work became idle before terminal publication" }
        }
        check(harness.session.state.value is ScreenCaptureState.Stopped) {
            "Control work did not reach terminal publication within the bounded drive"
        }
    }

    private fun driveWorkersUntil(harness: SessionHarness, condition: () -> Boolean) {
        repeat(ACCEPTED_WORK_LIMIT) {
            if (condition()) return
            val worker = harness.enterNextWorker() ?: error("Worker work became idle before the owner boundary settled")
            worker.awaitSuccessfulCompletion()
        }
        check(condition()) { "Worker work did not settle the owner boundary within the bounded drive" }
    }

    private fun requestStopAndDrainAcceptedWork(harness: SessionHarness) {
        harness.session.requestStop()
        repeat(ACCEPTED_WORK_LIMIT) {
            var progressed = false
            harness.enterNextWorker()?.let { worker ->
                worker.awaitSuccessfulCompletion()
                progressed = true
            }
            progressed = harness.enterNextControlTask() || progressed
            progressed = harness.enterNextCaptureTask() || progressed
            if (!progressed) return
        }
        error("Accepted cleanup work did not drain within the bounded limit")
    }

    private class CapturePlatformProbes {
        val projection: ProjectionPlatform = mockk()
        val egl: EglPlatform = mockk()
        val gles: GlesPlatform = mockk()
        val target: TargetPlatform = mockk()

        fun allowProjectionCleanup(mediaProjection: MediaProjection) {
            every { projection.stop(refEq(mediaProjection)) } just Runs
        }

        fun verifyUntouched() {
            verify { projection wasNot Called }
            verify { egl wasNot Called }
            verify { gles wasNot Called }
            verify { target wasNot Called }
        }

        fun verifyProjectionCleanupOnly(mediaProjection: MediaProjection) {
            verify(exactly = 1) { projection.stop(refEq(mediaProjection)) }
            confirmVerified(projection)
            verify { egl wasNot Called }
            verify { gles wasNot Called }
            verify { target wasNot Called }
        }
    }

    private companion object {
        private const val ACCEPTED_WORK_LIMIT = 32
    }
}
