package io.screenstream.capture

import android.os.Build
import io.mockk.Called
import io.mockk.verify
import io.screenstream.capture.encoder.CaptureInputChange
import io.screenstream.capture.testutil.RecordingRgbaEncoderSession
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.CapturePlatformFixture
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.drainAcceptedSessionWork
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.requestStopAndDrainSession
import io.screenstream.capture.testutil.SessionHarness
import io.screenstream.capture.testutil.withStateCollectorDispatchFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
internal class ScreenCaptureSessionStartupTest {
    // Verification: API-03
    @Test
    fun cancelledCallerEnteringFreshStartRequestsSessionStop() = runTest {
        SessionHarness(bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics).use { harness ->
            val projection = harness.projection()
            val initialStats = harness.session.stats.value
            val cancelledJob = Job(coroutineContext[Job]).apply { cancel() }
            var startCallEntered = false
            var startReturnedNormally = false
            var startThrewCancellation = false

            val result = CoroutineScope(coroutineContext + cancelledJob).async(start = CoroutineStart.UNDISPATCHED) {
                startCallEntered = true
                try {
                    harness.session.start()
                    startReturnedNormally = true
                } catch (failure: CancellationException) {
                    startThrewCancellation = true
                    throw failure
                }
            }

            try {
                result.await()
                fail("start completed from an already-cancelled caller context")
            } catch (_: CancellationException) {
            }

            assertTrue(startCallEntered)
            assertTrue(startThrewCancellation)
            assertFalse(startReturnedNormally)
            assertEquals(0, harness.clock.readCount())
            val stopped = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
            assertSame(ScreenCaptureStopReason.Requested, stopped.reason)
            assertEquals(initialStats, harness.session.stats.value)
            harness.drainWorkerTasks()
            assertShutdownDidNotStartCapture(harness)
            verify(exactly = 1) { projection.stop() }
        }
    }

    // Verification: API-03
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun cancellationObservedInsidePublicationGateLeavesNoAdmissionOrWork() = runTest {
        SessionHarness(bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics).use { harness ->
            val projection = harness.projection()
            val initialStats = harness.session.stats.value
            val callerJob = Job()
            val expectedCancellation = CancellationException("cancel after admission clock read")
            harness.clock.enqueueValue(0L) {
                callerJob.cancel(expectedCancellation)
            }

            val result = startWithCallerContext(harness.session, callerJob)

            assertSame(expectedCancellation, result.exceptionOrNull())
            assertTrue(callerJob.isCancelled)
            assertEquals(1, harness.clock.readCount())
            val stopped = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
            assertSame(ScreenCaptureStopReason.Requested, stopped.reason)
            assertSame(initialStats, harness.session.stats.value)
            harness.drainWorkerTasks()
            assertShutdownDidNotStartCapture(harness)

            verify(exactly = 1) { projection.stop() }
        }
    }

    // Verification: API-03
    @Test
    fun clockOrDeadlineFailureFailsStartBeforeAdmission() = runTest {
        val cases = listOf<Pair<String, (SessionHarness) -> Unit>>(
            "clock exception" to { harness -> harness.clock.enqueueFailure(IllegalStateException("clock failed")) },
            "negative clock" to { harness -> harness.clock.enqueueValue(-1L) },
            "deadline overflow" to { harness -> harness.clock.enqueueValue(Long.MAX_VALUE) },
        )

        cases.forEach { (name, arrangeClock) ->
            SessionHarness().use { harness ->
                val projection = harness.projection()
                val initialState = harness.session.state.value
                val initialStats = harness.session.stats.value
                arrangeClock(harness)

                val failure = try {
                    harness.session.start()
                    fail("$name did not fail start")
                } catch (failure: ScreenCaptureException) {
                    failure
                }

                assertSame(ScreenCaptureProblem.InternalFailure, failure.problem, name)
                assertEquals(1, harness.clock.readCount(), name)
                assertEquals(initialState, harness.session.state.value, name)
                assertEquals(initialStats, harness.session.stats.value, name)
                assertTrue(harness.workerDispatcher.submissions().isEmpty(), name)
                assertTrue(harness.delayedEntryScheduler.submissions().isEmpty(), name)
                assertCaptureSetupWasNotTouched(harness)
                verify { projection wasNot Called }

                harness.session.requestStop()
                val retirement = harness.enterNextWorker() ?: error("Accepted projection retirement was not retained")
                retirement.awaitSuccessfulCompletion()
                verify(exactly = 1) { projection.stop() }
            }
        }
    }

    // Verification: API-03
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun overlappingStartRejectsSecondAndFirstCallerCancellationStopsSession() = runTest {
        SessionHarness(bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics).use { harness ->
            val acceptedProjection = harness.projection()
            val acceptedParameters = ScreenCaptureParameters(rotation = Rotation.Degrees90)
            val initialStats = harness.session.stats.value

            val acceptedStart = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
                harness.session.start(acceptedParameters)
            }

            assertSame(ScreenCaptureState.Starting, harness.session.state.value)
            assertFalse(acceptedStart.isCompleted)
            assertEquals(initialStats, harness.session.stats.value)
            assertNoManualCaptureSetup(harness)
            verify { acceptedProjection wasNot Called }

            try {
                harness.session.start(ScreenCaptureParameters(rotation = Rotation.Degrees180))
                fail("overlapping start was accepted")
            } catch (_: IllegalStateException) {
            }

            assertSame(ScreenCaptureState.Starting, harness.session.state.value)
            assertEquals(initialStats, harness.session.stats.value)
            assertNoManualCaptureSetup(harness)

            acceptedStart.cancel()
            runCurrent()
            try {
                acceptedStart.await()
                fail("cancelled accepted start completed successfully")
            } catch (_: CancellationException) {
            }

            val stopped = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
            assertSame(ScreenCaptureStopReason.Requested, stopped.reason)
            assertEquals(acceptedParameters, stopped.requestedParameters)
            assertNull(stopped.lastOutputInfo)
            assertZeroStats(harness.session.stats.value)
            assertNoManualCaptureSetup(harness)
            verify { acceptedProjection wasNot Called }
            harness.drainWorkerTasks()
            harness.session.stop()
            verify(exactly = 1) { acceptedProjection.stop() }
        }
    }

    // Verification: API-03
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun cancelledLosingStartCannotStopAdmittedWinner() = runTest {
        val platform = CapturePlatformFixture()
        val winnerParameters = ScreenCaptureParameters(rotation = Rotation.Degrees90)
        activeStartupHarness(platform).use { harness ->
            val winner = async(start = CoroutineStart.UNDISPATCHED) { harness.session.start(winnerParameters) }
            val loserJob = Job(coroutineContext[Job]).apply { cancel() }
            try {
                var loserCancellation: CancellationException? = null
                val loser = CoroutineScope(coroutineContext + loserJob).launch(start = CoroutineStart.UNDISPATCHED) {
                    loserCancellation = try {
                        harness.session.start(ScreenCaptureParameters(rotation = Rotation.Degrees180))
                        error("cancelled loser returned normally")
                    } catch (cancelled: CancellationException) {
                        cancelled
                    }
                }
                loser.join()
                assertNotNull(loserCancellation, "Expected the losing caller to observe cancellation")
                assertSame(ScreenCaptureState.Starting, harness.session.state.value)
                verify(exactly = 0) { platform.projectionPlatform.stop(refEq(platform.projection)) }

                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Active }
                withTimeout(1.seconds) { winner.await() }
                val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
                assertEquals(winnerParameters, active.outputInfo.parameters)
            } finally {
                requestStopAndDrainSession(harness)
                winner.cancel()
            }
        }
    }

    // Verification: API-03
    @Test
    fun projectionStoppedStartupCancellationIsCatchableBeforeActive() = runTest {
        val platform = CapturePlatformFixture()
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        activeStartupHarness(platform).use { harness ->
            var callerWasActiveWhenCaught = false
            val startup = async(start = CoroutineStart.UNDISPATCHED) {
                try {
                    harness.session.start(parameters)
                    error("projection stop completed startup normally")
                } catch (cancelled: CancellationException) {
                    callerWasActiveWhenCaught = currentCoroutineContext().isActive
                    cancelled
                }
            }
            try {
                harness.driveUntil(platform::initialVirtualDisplayReturned)
                assertSame(ScreenCaptureState.Starting, harness.session.state.value)
                assertFalse(startup.isCompleted)
                platform.deliverProjectionStopped()
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Stopped }
                val terminal = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
                assertSame(ScreenCaptureStopReason.ProjectionStopped, terminal.reason)
                assertEquals(parameters, terminal.requestedParameters)
                assertNull(terminal.lastOutputInfo)
                withTimeout(1.seconds) { startup.await() }
                assertTrue(callerWasActiveWhenCaught)

                drainAcceptedSessionWork(harness)
                withTimeout(1.seconds) { harness.session.stop() }
                assertEquals(terminal, harness.session.state.value)
                verify(exactly = 1) { platform.projectionPlatform.stop(refEq(platform.projection)) }
            } finally {
                requestStopAndDrainSession(harness)
                startup.cancel()
            }
        }
    }

    // Verification: API-03
    // Verification: SES-02
    // Verification: SES-08
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    @OptIn(ExperimentalCoroutinesApi::class)
    fun normalStopDuringFirstActiveCancelsStartupInTheStillActiveCaller() = runTest {
        val platform = CapturePlatformFixture()
        val encoder = RecordingRgbaEncoderSession()
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        activeStartupHarness(platform, encoder).use { harness ->
            val session = harness.session
            var assignedActive: ScreenCaptureState.Active? = null
            var callerWasActive = false
            val startup = async(start = CoroutineStart.UNDISPATCHED) {
                try {
                    session.start(parameters)
                    error("startup settled successfully before normal cutoff")
                } catch (cancelled: CancellationException) {
                    callerWasActive = currentCoroutineContext().isActive
                    cancelled
                }
            }
            val observer = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
                session.state.collect { state ->
                    if ((state is ScreenCaptureState.Active) && (assignedActive == null)) {
                        assertFalse(startup.isCompleted)
                        assignedActive = state
                        platform.deliverSourceFrame(rgbaSeed = 43)
                        session.requestStop()
                    }
                }
            }
            try {
                harness.driveUntil { session.state.value is ScreenCaptureState.Stopped }
                val active = checkNotNull(assignedActive)
                val terminal = assertIs<ScreenCaptureState.Stopped>(session.state.value)
                assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
                assertEquals(parameters, terminal.requestedParameters)
                assertEquals(active.outputInfo, terminal.lastOutputInfo)
                withTimeout(1.seconds) { startup.await() }
                assertTrue(callerWasActive)
                val stop = async(start = CoroutineStart.UNDISPATCHED) { session.stop() }
                assertFalse(stop.isCompleted)
                drainAcceptedSessionWork(harness)
                withTimeout(1.seconds) { stop.await() }
                assertTrue(encoder.borrowed.isEmpty())
                assertTrue(encoder.submissions.isEmpty())
                assertTrue(encoder.inputChanges.none { it is CaptureInputChange.Active })
                assertEquals(terminal, session.state.value)
                verify(exactly = 1) { platform.projectionPlatform.stop(refEq(platform.projection)) }
            } finally {
                observer.cancel()
                requestStopAndDrainSession(harness)
                startup.cancel()
            }
        }
    }

    // Verification: API-03
    // Verification: SES-02
    // Verification: SES-08
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun settledStartupRetainsSuccessWhenStopPublishesBeforeCallerResumes() = runTest {
        val platform = CapturePlatformFixture()
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        activeStartupHarness(platform).use { harness ->
            val session = harness.session
            val startup = async(start = CoroutineStart.UNDISPATCHED) {
                session.start(parameters)
                session.state.value
            }
            try {
                harness.driveUntil { session.state.value is ScreenCaptureState.Active }
                val active = assertIs<ScreenCaptureState.Active>(session.state.value)
                // Control returned from the usable Active publication. The caller's StandardTestDispatcher
                // continuation stays queued while this test drives terminal publication.
                assertFalse(startup.isCompleted)
                requestStopAndDrainSession(harness)
                val terminal = assertIs<ScreenCaptureState.Stopped>(session.state.value)
                assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
                assertEquals(active.outputInfo, terminal.lastOutputInfo)
                assertFalse(startup.isCompleted)

                assertSame(terminal, withTimeout(1.seconds) { startup.await() })
                withTimeout(1.seconds) { session.stop() }
                verify(exactly = 1) { platform.projectionPlatform.stop(refEq(platform.projection)) }
            } finally {
                requestStopAndDrainSession(harness)
                startup.cancel()
            }
        }
    }

    // Verification: API-03
    // Verification: SES-01
    @Test
    fun bootstrapDispatchRejectionFailsStartInternally() = runTest {
        SessionHarness().use { harness ->
            harness.workerDispatcher.enqueueReject()
            val projection = harness.projection()
            val parameters = ScreenCaptureParameters(rotation = Rotation.Degrees90)

            val failure = assertFailsWith<ScreenCaptureException> { harness.session.start(parameters) }
            val terminal = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            assertSame(failure.problem, terminal.problem)
            assertEquals(parameters, terminal.requestedParameters)
            assertNull(terminal.lastOutputInfo)
            assertZeroStats(harness.session.stats.value)
            assertCaptureSetupWasNotTouched(harness)
            verify { projection wasNot Called }

            harness.drainWorkerTasks()
            withTimeout(1.seconds) { harness.session.stop() }
            assertSame(terminal, harness.session.state.value)
            verify(exactly = 1) { projection.stop() }
        }
    }

    // Verification: API-03
    // Verification: SES-08
    @Test
    fun startingStateCollectorDispatchFailureFailsStartAndRetiresProjection() = runTest {
        SessionHarness().use { harness ->
            val session = harness.session
            val projection = harness.projection()
            val fault = IllegalStateException("Starting dispatch fault")
            withStateCollectorDispatchFailure(
                session.state,
                matchesPublication = { it === ScreenCaptureState.Starting },
                failure = fault,
            ) {
                val failure = try {
                    session.start()
                    error("Starting publication failure completed start")
                } catch (failure: ScreenCaptureException) {
                    failure
                }
                assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
                assertTrue(generateSequence(failure.cause, Throwable::cause).any { it === fault })
                val failed = assertIs<ScreenCaptureState.Failed>(session.state.value)
                assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
                assertTrue(harness.delayedEntryScheduler.submissions().isEmpty())
                assertCaptureSetupWasNotTouched(harness)

                val stop = async(start = CoroutineStart.UNDISPATCHED) { session.stop() }
                val retirement = harness.enterNextWorker() ?: error("Accepted projection retirement was not retained")
                retirement.awaitSuccessfulCompletion()
                stop.await()
                verify(exactly = 1) { projection.stop() }
            }
        }
    }

    // Verification: INP-01
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun inlineDuplicateFailsStartupAfterThePluginReturnsNormally() = runTest {
        val platform = CapturePlatformFixture()
        val bothReportsReturned = AtomicBoolean()
        val encoder = RecordingRgbaEncoderSession(prepareInput = { _, events ->
            events.prepared()
            events.prepared()
            bothReportsReturned.set(true)
        })
        activeStartupHarness(platform, encoder).use { harness ->
            val session = harness.session
            val startup = async(start = CoroutineStart.UNDISPATCHED) { runCatching { session.start() } }
            try {
                harness.driveUntil { session.state.value is ScreenCaptureState.Failed }
                val failure = assertIs<ScreenCaptureException>(withTimeout(1.seconds) { startup.await() }.exceptionOrNull())
                assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
                val terminal = assertIs<ScreenCaptureState.Failed>(session.state.value)
                assertSame(failure.problem, terminal.problem)
                assertNull(terminal.lastOutputInfo)
                assertTrue(bothReportsReturned.get())
                assertTrue(encoder.borrowed.isEmpty())
                drainAcceptedSessionWork(harness)
                withTimeout(1.seconds) { session.stop() }
                assertSame(terminal, session.state.value)
            } finally {
                requestStopAndDrainSession(harness)
                startup.cancel()
            }
        }
    }

    // Verification: API-03
    // Verification: SES-08
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun firstActiveCollectorDispatchFailureFailsStartAndRetiresProjection() = runTest {
        checkFirstActiveCollectorDispatchFailure(requestStopBeforeThrow = false)
    }

    // Verification: API-03
    // Verification: SES-08
    // Verification: SES-02
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun firstActiveCollectorDispatchFailurePreservesReentrantStopAndCancelsStart() = runTest {
        checkFirstActiveCollectorDispatchFailure(requestStopBeforeThrow = true)
    }

    private suspend fun TestScope.checkFirstActiveCollectorDispatchFailure(requestStopBeforeThrow: Boolean) {
        val platform = CapturePlatformFixture()
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        val encoder = RecordingRgbaEncoderSession()
        val fault = IllegalStateException("first Active dispatch fault")
        activeStartupHarness(platform, encoder).use { harness ->
            val session = harness.session
            val startup = async(start = CoroutineStart.UNDISPATCHED) { runCatching { session.start(parameters) } }
            assertSame(ScreenCaptureState.Starting, session.state.value)
            assertFalse(startup.isCompleted)

            // Attach after Starting so the collector is already waiting when Control assigns the first Active.
            withStateCollectorDispatchFailure(
                session.state,
                matchesPublication = { it is ScreenCaptureState.Active },
                beforeThrow = { if (requestStopBeforeThrow) session.requestStop() },
                failure = fault,
            ) {
                // Let terminal arbitration finish before stop() can offer Requested itself.
                harness.driveUntil {
                    val state = session.state.value
                    state is ScreenCaptureState.Failed || state is ScreenCaptureState.Stopped
                }
                val terminal = session.state.value
                val failure = withTimeout(1.seconds) { startup.await() }.exceptionOrNull()
                if (requestStopBeforeThrow) {
                    assertIs<CancellationException>(failure, "Expected startup cancellation, got $failure")
                    assertSame(ScreenCaptureStopReason.Requested, assertIs<ScreenCaptureState.Stopped>(terminal).reason)
                } else {
                    assertSame(ScreenCaptureProblem.InternalFailure, assertIs<ScreenCaptureException>(failure).problem)
                    assertTrue(generateSequence(failure.cause, Throwable::cause).any { it === fault })
                    assertSame(ScreenCaptureProblem.InternalFailure, assertIs<ScreenCaptureState.Failed>(terminal).problem)
                }
                assertTrue(encoder.borrowed.isEmpty())
                assertTrue(encoder.submissions.isEmpty())
                assertZeroStats(session.stats.value)

                val stop = async(start = CoroutineStart.UNDISPATCHED) { session.stop() }
                assertFalse(stop.isCompleted)
                drainAcceptedSessionWork(harness)
                withTimeout(1.seconds) { stop.await() }
                verify(exactly = 1) { platform.projectionPlatform.stop(refEq(platform.projection)) }
                verify(exactly = 0) { platform.projection.stop() }
            }
        }
    }

    private fun assertCaptureSetupWasNotTouched(harness: SessionHarness) {
        assertEquals(0, harness.metricsSubscriptionCount())
        assertEquals(0, harness.handlerPlatformCallCount())
        assertEquals(0, harness.handlerPostCallCount())
    }

    private fun assertShutdownDidNotStartCapture(harness: SessionHarness) {
        assertTrue(harness.delayedEntryScheduler.submissions().isEmpty())
        assertNoManualCaptureSetup(harness)
    }

    private fun assertNoManualCaptureSetup(harness: SessionHarness) {
        assertEquals(0, harness.metricsSubscriptionCount())
        // This harness uses a real recording poster, not the fail-fast-only counters.
        assertEquals(0, harness.controlPostCount())
        assertEquals(0, harness.capturePostCount())
    }

    private fun activeStartupHarness(
        platform: CapturePlatformFixture,
        encoder: RecordingRgbaEncoderSession? = null,
    ): SessionHarness = SessionHarness(
        bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
        metrics = CaptureMetrics(8, 6, 320),
        platformSdkInt = Build.VERSION_CODES.N,
        projection = platform.projection,
        projectionPlatform = platform.projectionPlatform,
        eglPlatform = platform.eglPlatform,
        glesPlatform = platform.glesPlatform,
        targetPlatform = platform.targetPlatform,
        encoderSessionOverride = encoder,
    )

    /** Starts directly in the supplied context to observe failures occurring before the first suspension. */
    private fun startWithCallerContext(session: ScreenCaptureSession, callerContext: CoroutineContext): Result<Unit> {
        var outcome: Result<Unit>? = null
        suspend { session.start() }.startCoroutine(
            object : Continuation<Unit> {
                override val context: CoroutineContext = callerContext

                override fun resumeWith(result: Result<Unit>) {
                    check(outcome == null)
                    outcome = result
                }
            },
        )
        return outcome ?: error("Pre-admission cancellation unexpectedly suspended start")
    }

    private fun assertZeroStats(stats: ScreenCaptureStats) {
        assertEquals(0L, stats.capturedFrameCount)
        assertEquals(0L, stats.staleInputDropCount)
        assertEquals(0L, stats.failedInputDropCount)
        assertEquals(0L, stats.inputDropReasonCount)
        assertNull(stats.averageReadbackDuration)
    }
}
