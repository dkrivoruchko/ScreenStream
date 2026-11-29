package io.screenstream.capture

import android.os.Build
import io.mockk.Called
import io.mockk.verify
import io.screenstream.capture.testutil.DispatchAttemptKind
import io.screenstream.capture.testutil.DispatchOutcome
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.CapturePlatformFixture
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.drainAcceptedSessionWork
import io.screenstream.capture.testutil.SessionHarness
import io.screenstream.capture.testutil.withStateCollectorDispatchFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CancellationException
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.time.Duration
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
            val stopped = harness.session.state.value as ScreenCaptureState.Stopped
            assertSame(ScreenCaptureStopReason.Requested, stopped.reason)
            assertEquals(initialStats, harness.session.stats.value)
            val retirement = harness.enterNextWorker() ?: error("Accepted projection retirement was not retained")
            retirement.awaitSuccessfulCompletion()
            assertEquals(1, harness.workerDispatcher.submissions().size)
            assertTrue(harness.delayedEntryScheduler.submissions().isEmpty())
            assertPlatformFree(harness)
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
            val stopped = harness.session.state.value as ScreenCaptureState.Stopped
            assertSame(ScreenCaptureStopReason.Requested, stopped.reason)
            assertSame(initialStats, harness.session.stats.value)
            val retirement = harness.enterNextWorker() ?: error("Accepted projection retirement was not retained")
            retirement.awaitSuccessfulCompletion()
            assertNoStartWork(harness)

            verify(exactly = 1) { projection.stop() }
        }
    }

    // Verification: API-03
    @Test
    fun invalidAdmissionClockFailsInternalBeforeAdmission() = runTest {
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
                    error("unreachable")
                } catch (failure: ScreenCaptureException) {
                    failure
                }

                assertSame(name, ScreenCaptureProblem.InternalFailure, failure.problem)
                assertEquals(name, 1, harness.clock.readCount())
                assertEquals(name, initialState, harness.session.state.value)
                assertEquals(name, initialStats, harness.session.stats.value)
                assertTrue(name, harness.workerDispatcher.submissions().isEmpty())
                assertTrue(name, harness.delayedEntryScheduler.submissions().isEmpty())
                assertPlatformFree(harness)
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
    fun overlappingStartsRejectSecondAndCancelFirst() = runTest {
        SessionHarness(bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics).use { harness ->
            val acceptedProjection = harness.projection()
            val rejectedProjection = harness.projection()
            val acceptedParameters = ScreenCaptureParameters(jpegQuality = 81)
            val initialStats = harness.session.stats.value

            val acceptedStart = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
                harness.session.start(acceptedParameters)
            }

            assertSame(ScreenCaptureState.Starting, harness.session.state.value)
            assertFalse(acceptedStart.isCompleted)
            val workerSubmissionsBeforeLoser = harness.workerDispatcher.submissions().map { it.kind }
            val delayedSubmissionsBeforeLoser = harness.delayedEntryScheduler.submissions().map { it.kind }
            assertEquals(initialStats, harness.session.stats.value)
            assertPlatformFree(harness)
            verify { acceptedProjection wasNot Called }

            try {
                harness.session.start(ScreenCaptureParameters(jpegQuality = 82))
                fail("overlapping start was accepted")
            } catch (_: IllegalStateException) {
            }

            assertSame(ScreenCaptureState.Starting, harness.session.state.value)
            assertEquals(workerSubmissionsBeforeLoser, harness.workerDispatcher.submissions().map { it.kind })
            assertEquals(delayedSubmissionsBeforeLoser, harness.delayedEntryScheduler.submissions().map { it.kind })
            assertEquals(initialStats, harness.session.stats.value)
            assertPlatformFree(harness)
            verify { rejectedProjection wasNot Called }

            acceptedStart.cancel()
            runCurrent()
            try {
                acceptedStart.await()
                fail("cancelled accepted start completed successfully")
            } catch (_: CancellationException) {
            }

            val stopped = harness.session.state.value as ScreenCaptureState.Stopped
            assertSame(ScreenCaptureStopReason.Requested, stopped.reason)
            assertEquals(acceptedParameters, stopped.requestedParameters)
            assertNull(stopped.lastOutputInfo)
            assertZeroStats(harness.session.stats.value)
            assertPlatformFree(harness)
            verify { acceptedProjection wasNot Called }
            verify { rejectedProjection wasNot Called }
        }
    }

    // Verification: API-03
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun cancelledLosingStartCannotStopAdmittedWinner() = runTest {
        SessionHarness(bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics).use { harness ->
            val projection = harness.projection()
            val winnerParameters = ScreenCaptureParameters(jpegQuality = 81)
            val winner = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
                harness.session.start(winnerParameters)
            }
            val loserJob = Job(coroutineContext[Job]).apply { cancel() }
            var loserEntered = false
            var loserCaughtCancellation = false
            val loser = CoroutineScope(coroutineContext + loserJob).async(start = CoroutineStart.UNDISPATCHED) {
                loserEntered = true
                try {
                    harness.session.start(ScreenCaptureParameters(jpegQuality = 82))
                    fail("cancelled losing start completed normally")
                } catch (cancellation: CancellationException) {
                    loserCaughtCancellation = true
                    throw cancellation
                }
            }

            try {
                try {
                    loser.await()
                    fail("cancelled losing start completed normally")
                } catch (_: CancellationException) {
                }
                assertTrue(loserEntered)
                assertTrue(loserCaughtCancellation)
                assertSame(ScreenCaptureState.Starting, harness.session.state.value)
                verify { projection wasNot Called }

                winner.cancel()
                runCurrent()
                val stopped = harness.session.state.value as ScreenCaptureState.Stopped
                assertSame(ScreenCaptureStopReason.Requested, stopped.reason)
                assertEquals(winnerParameters, stopped.requestedParameters)
            } finally {
                winner.cancel()
                loser.cancel()
                runCurrent()
                while (harness.workerDispatcher.pendingCount() > 0) {
                    harness.enterNextWorker()?.awaitSuccessfulCompletion()
                }
            }
        }
    }

    // Verification: API-03
    @Test
    fun requestedStartupCancellationIsCatchableInAStillActiveCaller() = runTest {
        SessionHarness(bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics).use { harness ->
            val callerJob = Job()
            var callerWasActiveWhenCaught = false
            val operation = CoroutineScope(coroutineContext + callerJob).async(start = CoroutineStart.UNDISPATCHED) {
                try {
                    harness.session.start()
                    fail("requested startup cancellation completed normally")
                } catch (cancellation: CancellationException) {
                    callerWasActiveWhenCaught = currentCoroutineContext().isActive
                    cancellation
                }
            }

            harness.session.requestStop()
            val cancellation = operation.await()
            assertTrue(cancellation is CancellationException)
            assertTrue(callerWasActiveWhenCaught)
            assertTrue(callerJob.isActive)
            callerJob.cancel()
            while (harness.workerDispatcher.pendingCount() > 0) {
                harness.enterNextWorker()?.awaitSuccessfulCompletion()
            }
        }
    }

    // Verification: API-03
    @Test
    fun projectionStoppedStartupCancellationIsCatchableBeforeActive() = runTest {
        val platform = CapturePlatformFixture()
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        SessionHarness(
            bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
            metrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320),
            projection = platform.projection,
            projectionPlatform = platform.projectionPlatform,
            eglPlatform = platform.eglPlatform,
            glesPlatform = platform.glesPlatform,
            targetPlatform = platform.targetPlatform,
        ).use { harness ->
            val callerJob = Job()
            var callerWasActiveWhenCaught = false
            val operation = CoroutineScope(coroutineContext + callerJob).async(start = CoroutineStart.UNDISPATCHED) {
                try {
                    harness.session.start(parameters)
                    fail("projection stop completed startup normally")
                } catch (cancellation: CancellationException) {
                    callerWasActiveWhenCaught = currentCoroutineContext().isActive
                    cancellation
                }
            }

            repeat(32) {
                if (platform.initialVirtualDisplayReturned()) return@repeat
                var progressed = harness.enterNextWorkerSuccessfully()
                progressed = harness.enterNextControlTask() || progressed
                progressed = harness.enterNextCaptureTask() || progressed
                check(progressed || platform.initialVirtualDisplayReturned()) {
                    "Capture setup became idle before projection callback registration"
                }
            }
            check(platform.initialVirtualDisplayReturned()) { "Projection callback was not registered" }
            assertFalse(operation.isCompleted)
            platform.deliverProjectionStopped()

            repeat(32) {
                if (harness.session.state.value is ScreenCaptureState.Stopped) return@repeat
                var progressed = harness.enterNextWorkerSuccessfully()
                progressed = harness.enterNextControlTask() || progressed
                progressed = harness.enterNextCaptureTask() || progressed
                check(progressed) { "Projection stop became idle before terminal publication" }
            }
            assertTrue(harness.session.state.value is ScreenCaptureState.Stopped)
            val cancellation = operation.await()
            assertTrue(cancellation is CancellationException)
            assertTrue(callerWasActiveWhenCaught)
            assertTrue(callerJob.isActive)
            callerJob.cancel()
            while (harness.workerDispatcher.pendingCount() > 0) {
                harness.enterNextWorker()?.awaitSuccessfulCompletion()
            }
        }
    }

    // Verification: API-03
    // Verification: SES-01
    @Test
    fun bootstrapDispatchRejectionFailsStartInternally() = runTest {
        SessionHarness(workerOutcome = DispatchOutcome.Reject).use { harness ->
            val projection = harness.projection()
            val parameters = ScreenCaptureParameters(jpegQuality = 81)

            val failure = try {
                harness.session.start(parameters)
                fail("rejected Bootstrap dispatch completed start")
                error("unreachable")
            } catch (failure: ScreenCaptureException) {
                failure
            }

            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            assertTrue(failure.cause is IllegalStateException)
            assertEquals("Bootstrap dispatch was rejected", failure.cause?.message)
            assertSame(ScreenCaptureState.Starting, harness.workerSubmissionStates().first())
            assertTrue(harness.workerDispatcher.submissions().isNotEmpty())
            assertTrue(harness.workerDispatcher.submissions().none { it.kind == DispatchAttemptKind.Accepted })

            val failed = harness.session.state.value as ScreenCaptureState.Failed
            assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
            assertEquals(parameters, failed.requestedParameters)
            assertNull(failed.lastOutputInfo)
            assertZeroStats(harness.session.stats.value)
            assertPlatformFree(harness)
            verify { projection wasNot Called }
        }
    }

    // Verification: API-03
    // Verification: SES-08
    @Test
    fun startingPublicationDispatchFailureSettlesStartAndRetiresProjection() = runTest {
        SessionHarness().use { harness ->
            val session = harness.session
            val projection = harness.projection()
            withStateCollectorDispatchFailure(
                session.state,
                matchesPublication = { it === ScreenCaptureState.Starting },
            ) {
                val failure = try {
                    session.start()
                    error("Starting publication failure completed start")
                } catch (failure: ScreenCaptureException) {
                    failure
                }
                assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
                val failed = session.state.value as ScreenCaptureState.Failed
                assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
                assertTrue(harness.workerSubmissionStates().all { it is ScreenCaptureState.Failed })
                assertTrue(harness.delayedEntryScheduler.submissions().isEmpty())
                assertPlatformFree(harness)

                val stop = async(start = CoroutineStart.UNDISPATCHED) { session.stop() }
                val retirement = harness.enterNextWorker() ?: error("Accepted projection retirement was not retained")
                retirement.awaitSuccessfulCompletion()
                stop.await()
                verify(exactly = 1) { projection.stop() }
            }
        }
    }

    // Verification: API-03
    // Verification: SES-08
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun firstActiveDispatchFailureFailsStartAndRetiresProjection() = runTest {
        checkFirstActiveDispatchFailure(requestStopBeforeThrow = false)
    }

    // Verification: API-03
    // Verification: SES-08
    // Verification: SES-02
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun firstActiveDispatchFailurePreservesReentrantStopAndCancelsStart() = runTest {
        checkFirstActiveDispatchFailure(requestStopBeforeThrow = true)
    }

    private suspend fun TestScope.checkFirstActiveDispatchFailure(requestStopBeforeThrow: Boolean) {
        val platform = CapturePlatformFixture()
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        SessionHarness(
            bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
            metrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320),
            platformSdkInt = Build.VERSION_CODES.N,
            projection = platform.projection,
            projectionPlatform = platform.projectionPlatform,
            eglPlatform = platform.eglPlatform,
            glesPlatform = platform.glesPlatform,
            targetPlatform = platform.targetPlatform,
        ).use { harness ->
            val session = harness.session
            val startup = async(start = CoroutineStart.UNDISPATCHED) { runCatching { session.start(parameters) } }
            assertSame(ScreenCaptureState.Starting, session.state.value)
            assertFalse(startup.isCompleted)

            // Attach after Starting so the collector is already waiting when Control assigns the first Active.
            withStateCollectorDispatchFailure(
                session.state,
                matchesPublication = { it is ScreenCaptureState.Active },
                beforeThrow = { if (requestStopBeforeThrow) session.requestStop() },
            ) {
                // Let terminal arbitration finish before stop() can offer Requested itself.
                harness.driveUntil {
                    val state = session.state.value
                    state is ScreenCaptureState.Failed || state is ScreenCaptureState.Stopped
                }
                val terminal = session.state.value
                val failure = withTimeout(1.seconds) { startup.await() }.exceptionOrNull()
                if (requestStopBeforeThrow) {
                    assertTrue("Expected startup cancellation, got $failure", failure is CancellationException)
                    assertSame(ScreenCaptureStopReason.Requested, (terminal as ScreenCaptureState.Stopped).reason)
                } else {
                    assertSame(ScreenCaptureProblem.InternalFailure, (failure as ScreenCaptureException).problem)
                    assertSame(ScreenCaptureProblem.InternalFailure, (terminal as ScreenCaptureState.Failed).problem)
                }

                val stop = async(start = CoroutineStart.UNDISPATCHED) { session.stop() }
                assertFalse(stop.isCompleted)
                drainAcceptedSessionWork(harness)
                withTimeout(1.seconds) { stop.await() }
                verify(exactly = 1) { platform.projectionPlatform.stop(refEq(platform.projection)) }
                verify(exactly = 0) { platform.projection.stop() }
            }
        }
    }

    private fun assertPlatformFree(harness: SessionHarness) {
        assertEquals(0, harness.metricsSubscriptionCount())
        assertEquals(0, harness.handlerPlatformCallCount())
        assertEquals(0, harness.handlerPostCallCount())
    }

    private fun assertNoStartWork(harness: SessionHarness) {
        assertEquals(1, harness.workerSubmissionStates().size)
        assertTrue(harness.workerSubmissionStates().single() is ScreenCaptureState.Stopped)
        assertEquals(1, harness.workerDispatcher.submissions().size)
        assertTrue(harness.delayedEntryScheduler.submissions().isEmpty())
        assertPlatformFree(harness)
    }

    private fun startWithCallerContext(session: ScreenCaptureSession, callerContext: CoroutineContext): Result<Unit> {
        var outcome: Result<Unit>? = null
        suspend { session.start() }.startCoroutine(object : Continuation<Unit> {
            override val context: CoroutineContext = callerContext

            override fun resumeWith(result: Result<Unit>) {
                check(outcome == null)
                outcome = result
            }
        })
        return outcome ?: error("Pre-admission cancellation unexpectedly suspended start")
    }

    private fun assertZeroStats(stats: ScreenCaptureStats) {
        assertEquals(0L, stats.encodedFrameCount)
        assertEquals(0L, stats.producedFrameCount)
        assertEquals(0L, stats.frameProductionDrops.byStaleWork)
        assertEquals(0L, stats.frameProductionDrops.byFailure)
        assertEquals(0L, stats.frameProductionDrops.total)
        assertEquals(0L, stats.droppedDeliveries.byConsumerBusy)
        assertEquals(0L, stats.droppedDeliveries.byCallbackFailure)
        assertEquals(0L, stats.droppedDeliveries.total)
        assertEquals(0.0, stats.averageProducedFps, 0.0)
        assertEquals(Duration.ZERO, stats.averageEncodingDuration)
        assertEquals(Duration.ZERO, stats.averageReadbackDuration)
        assertEquals(0, stats.lastEncodedByteCount)
        assertEquals(0, stats.averageEncodedByteCount)
    }
}
