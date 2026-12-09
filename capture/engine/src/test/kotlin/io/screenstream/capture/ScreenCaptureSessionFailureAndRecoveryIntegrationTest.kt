package io.screenstream.capture

import android.opengl.GLES20
import android.os.Build
import android.view.Surface
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import io.screenstream.capture.encoder.EncoderSession
import io.screenstream.capture.testutil.DispatchOutcome
import io.screenstream.capture.testutil.ManualDelayedEntryScheduler
import io.screenstream.capture.testutil.RecordingRgbaEncoderSession
import io.screenstream.capture.testutil.ScheduleAttemptKind
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.CapturePlatformFixture
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.assertFixtureRgba
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.drainAcceptedSessionWork
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.driveControlAndCaptureUntil
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.requestStopAndDrainSession
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.startActiveSession
import io.screenstream.capture.testutil.SessionHarness
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.nanoseconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
internal class ScreenCaptureSessionFailureAndRecoveryIntegrationTest {
    // Verification: SES-03
    @Test
    @Config(sdk = [Build.VERSION_CODES.S_V2])
    fun glCapacityDenialSuspendsWithoutOldFramesAndRecoversAfterCorrection() = runTest {
        val platform = CapturePlatformFixture()
        val encoder = RecordingRgbaEncoderSession()
        capacityHarness(platform, encoder = encoder).use { harness ->
            try {
                val initial = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
                startActiveSession(harness, initial)
                val initialOutput = assertIs<ScreenCaptureState.Active>(harness.session.state.value).outputInfo
                val denied = initial.copy(outputSize = OutputSize.TargetSize(4_097, 1, OutputSize.ContentMode.Stretch))

                harness.session.updateParameters(denied)
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Suspended }
                val suspended = harness.session.state.value
                assertSuspended(suspended, ScreenCaptureProblem.ResourceExhausted, denied, initialOutput)
                platform.deliverSourceFrame(31)
                drainAcceptedSessionWork(harness)
                assertEquals(suspended, harness.session.state.value)
                assertTrue(encoder.borrowed.isEmpty())
                assertTrue(encoder.submissions.isEmpty())
                platform.verifyNoReplacementTargetWasCreated()
                platform.verifyNoProjectionTopologyChanges()

                val corrected = initial.copy(outputSize = OutputSize.TargetSize(4, 4, OutputSize.ContentMode.Stretch))
                harness.session.updateParameters(corrected)
                harness.driveUntil {
                    (harness.session.state.value as? ScreenCaptureState.Active)?.outputInfo?.parameters == corrected
                }
                platform.deliverSourceFrame(41)
                harness.driveUntil { encoder.submissions.isNotEmpty() }
                val submitted = encoder.submissions.single()
                assertEquals(corrected, submitted.revision.outputInfo.parameters)
                assertFixtureRgba(submitted.copyPixels(), widthPx = 4, heightPx = 4, seed = 41)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: SES-03
    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun glCapacityApplyDenialBeforeFirstActiveFailsStartup() = runTest {
        val platform = CapturePlatformFixture()
        capacityHarness(platform, Build.VERSION_CODES.UPSIDE_DOWN_CAKE).use { harness ->
            val denied = ScreenCaptureParameters(outputSize = OutputSize.TargetSize(4_097, 1, OutputSize.ContentMode.Stretch))
            val states = CopyOnWriteArrayList<ScreenCaptureState>()
            val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                harness.session.state.collect(states::add)
            }
            val start = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { harness.session.start(denied) }.exceptionOrNull()
            }
            try {
                harness.driveUntil(platform::initialVirtualDisplayReturned)
                platform.deliverCapturedContentResize(8, 6)
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Failed }
                assertSame(ScreenCaptureProblem.ResourceExhausted, assertIs<ScreenCaptureException>(start.await()).problem)
                val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
                assertSame(ScreenCaptureProblem.ResourceExhausted, failed.problem)
                assertEquals(denied, failed.requestedParameters)
                assertNull(failed.lastOutputInfo)
                assertFalse(states.any { (it is ScreenCaptureState.Active) || (it is ScreenCaptureState.Suspended) })
            } finally {
                collector.cancelAndJoin()
            }
        }
    }

    // Verification: SES-03
    // Verification: CAP-03
    @Test
    @Config(sdk = [Build.VERSION_CODES.S_V2])
    fun reusedTargetRendererAllocationOutOfMemoryFailsWithoutSubmittingAFrame() = runTest {
        val platform = CapturePlatformFixture()
        val encoder = RecordingRgbaEncoderSession()
        capacityHarness(platform, encoder = encoder).use { harness ->
            try {
                val initial = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
                startActiveSession(harness, initial)
                drainAcceptedSessionWork(harness)
                val initialOutput = assertIs<ScreenCaptureState.Active>(harness.session.state.value).outputInfo
                val next = initial.copy(outputSize = OutputSize.TargetSize(4, 4, OutputSize.ContentMode.Stretch))

                // Fail the checked GLES group that allocates the new output on the existing Full target.
                val newOutputAllocation = AtomicBoolean()
                every { platform.glesPlatform.texImage2D(4, 4) } answers { newOutputAllocation.set(true) }
                every { platform.glesPlatform.getError() } answers {
                    if (newOutputAllocation.getAndSet(false)) GLES20.GL_OUT_OF_MEMORY else GLES20.GL_NO_ERROR
                }
                harness.session.updateParameters(next)
                check(harness.enterNextControlTask())
                platform.deliverSourceFrame(rgbaSeed = 57)
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Failed }

                val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
                assertSame(ScreenCaptureProblem.ResourceExhausted, failed.problem)
                assertEquals(next, failed.requestedParameters)
                assertSame(initialOutput, failed.lastOutputInfo)
                assertTrue(encoder.submissions.isEmpty())
                assertTrue(encoder.borrowed.isEmpty())
                assertEquals(0L, harness.session.stats.value.capturedFrameCount)
                drainAcceptedSessionWork(harness)
                platform.verifyEglContextAndPbufferRetired()
                assertEquals(failed, harness.session.state.value)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    private fun capacityHarness(
        platform: CapturePlatformFixture,
        platformSdkInt: Int = Build.VERSION_CODES.S_V2,
        delayedEntryScheduler: ManualDelayedEntryScheduler? = null,
        encoder: RecordingRgbaEncoderSession? = null,
        workerThreadCount: Int = 1,
        afterWorkerDispatch: (Boolean) -> Unit = {},
    ): SessionHarness = SessionHarness(
        workerThreadCount = workerThreadCount,
        bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
        metrics = CaptureMetrics(8, 6, 320),
        platformSdkInt = platformSdkInt,
        projection = platform.projection,
        projectionPlatform = platform.projectionPlatform,
        eglPlatform = platform.eglPlatform,
        glesPlatform = platform.glesPlatform,
        targetPlatform = platform.targetPlatform,
        delayedEntryScheduler = delayedEntryScheduler,
        encoderSessionOverride = encoder,
        afterWorkerDispatch = afterWorkerDispatch,
    )

    // Verification: API-03
    // Verification: SES-01
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun exactFirstActiveCutoffFailsStartAndRetiresAcceptedProjection() = runTest {
        SessionHarness(bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics).use { harness ->
            val projection = harness.projection()
            every { projection.stop() } just Runs
            val parameters = ScreenCaptureParameters(rotation = Rotation.Degrees90)
            val initialStats = harness.session.stats.value
            harness.clock.enqueueValue(0L)
            harness.clock.enqueueValue(0L)
            val start = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { harness.session.start(parameters) }.exceptionOrNull()
            }
            assertTrue(harness.enterNextWorkerSuccessfully())
            harness.clock.setDefaultNanos(10L * 1_000_000_000L)

            val deadlineEntry = checkNotNull(harness.enterNextDelayedEntry()) {
                "Accepted startup cutoff did not enter"
            }
            deadlineEntry.awaitSuccessfulCompletion()
            assertTrue(harness.enterNextWorkerSuccessfully())
            runCurrent()

            val startFailure = assertIs<ScreenCaptureException>(start.await())
            assertSame(ScreenCaptureProblem.CaptureUnavailable, startFailure.problem)
            val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
            assertSame(ScreenCaptureProblem.CaptureUnavailable, failed.problem)
            assertEquals(parameters, failed.requestedParameters)
            assertNull(failed.lastOutputInfo)
            assertZeroStats(harness.session.stats.value)
            assertEquals(initialStats, harness.session.stats.value)

            harness.drainWorkerTasks()
            assertEquals(failed, harness.session.state.value)
            assertZeroStats(harness.session.stats.value)
            assertEquals(initialStats, harness.session.stats.value)
            verify(exactly = 1) { projection.stop() }
        }
    }

    // Verification: API-03
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun rejectedRearmWhileStartingFailsStart() = runTest {
        SessionHarness(bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics).use { harness ->
            val start = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { harness.session.start(ScreenCaptureParameters()) }
            }
            assertTrue(harness.enterNextWorkerSuccessfully())
            // Run the accepted startup deadline check early with the first Control task still queued.
            harness.clock.setDefaultNanos(1_000_000_000L)
            harness.delayedEntryScheduler.enqueueReject()
            checkNotNull(harness.enterNextDelayedEntry()).awaitSuccessfulCompletion()
            assertTrue(harness.enterNextWorkerSuccessfully())

            val failure = assertIs<ScreenCaptureException>(start.await().exceptionOrNull())
            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            assertSame(ScreenCaptureProblem.InternalFailure, assertIs<ScreenCaptureState.Failed>(harness.session.state.value).problem)
            assertEquals(
                listOf(ScheduleAttemptKind.Accepted, ScheduleAttemptKind.Rejected),
                harness.delayedEntryScheduler.submissions().map { it.kind },
            )
        }
    }

    // Verification: API-03
    @Test
    @Config(sdk = [Build.VERSION_CODES.S_V2])
    fun rearmRejectionReportedAfterFirstActiveLeavesSessionRunning() = runTest {
        val rearmSubmissionReached = CountDownLatch(1)
        val rearmSubmissionMayReturn = CountDownLatch(1)
        var firstSubmission = true
        val scheduler = ManualDelayedEntryScheduler {
            if (firstSubmission) {
                firstSubmission = false
            } else {
                rearmSubmissionReached.countDown()
                check(rearmSubmissionMayReturn.await(5L, TimeUnit.SECONDS)) { "Rearm rejection was not released" }
            }
        }

        scheduler.use {
            capacityHarness(CapturePlatformFixture(), delayedEntryScheduler = scheduler, workerThreadCount = 2).use { harness ->
                val start = async(start = CoroutineStart.UNDISPATCHED) { harness.session.start(ScreenCaptureParameters()) }
                assertTrue(harness.enterNextWorkerSuccessfully())
                harness.clock.setDefaultNanos(1_000_000_000L)
                scheduler.enqueueReject()
                checkNotNull(harness.enterNextDelayedEntry()).awaitSuccessfulCompletion()
                val deadlineCheck = checkNotNull(harness.enterNextWorker())
                val active = try {
                    // Pause the rearm submission after the scheduler selects rejection. Control can publish Active
                    // and settle start before the scheduling call returns.
                    check(rearmSubmissionReached.await(5L, TimeUnit.SECONDS)) { "Rearm submission did not enter" }
                    harness.driveUntil { harness.session.state.value is ScreenCaptureState.Active }
                    start.await()
                    assertIs<ScreenCaptureState.Active>(harness.session.state.value)
                } finally {
                    rearmSubmissionMayReturn.countDown()
                }
                deadlineCheck.awaitSuccessfulCompletion()
                assertEquals(
                    listOf(ScheduleAttemptKind.Accepted, ScheduleAttemptKind.Rejected),
                    scheduler.submissions().map { it.kind },
                )
                drainAcceptedSessionWork(harness)

                assertSame(active, harness.session.state.value)
            }
        }
    }

    // Verification: API-03
    @Test
    @Config(sdk = [Build.VERSION_CODES.S_V2])
    fun rearmClockReturningAfterFirstActiveDoesNotRescheduleDeadline() = runTest {
        val rearmClockEntered = CountDownLatch(1)
        val rearmClockMayReturn = CountDownLatch(1)
        capacityHarness(CapturePlatformFixture(), workerThreadCount = 2).use { harness ->
            val start = async(start = CoroutineStart.UNDISPATCHED) { harness.session.start(ScreenCaptureParameters()) }
            assertTrue(harness.enterNextWorkerSuccessfully())
            val earlyNanos = 1_000_000_000L
            harness.clock.setDefaultNanos(earlyNanos)
            // The check starts before first Control entry. Hold the rearm's second clock read while Control
            // settles start, before the attempted second scheduling.
            harness.clock.enqueueValue(earlyNanos)
            harness.clock.enqueueValue(earlyNanos) {
                rearmClockEntered.countDown()
                assertTrue(rearmClockMayReturn.await(5L, TimeUnit.SECONDS), "Rearm clock read was not released")
            }
            checkNotNull(harness.enterNextDelayedEntry()).awaitSuccessfulCompletion()
            val deadlineCheck = checkNotNull(harness.enterNextWorker())
            val active = try {
                assertTrue(rearmClockEntered.await(5L, TimeUnit.SECONDS), "Rearm clock read did not enter")
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Active }
                start.await()
                assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            } finally {
                rearmClockMayReturn.countDown()
            }
            deadlineCheck.awaitSuccessfulCompletion()
            assertEquals(
                listOf(ScheduleAttemptKind.Accepted),
                harness.delayedEntryScheduler.submissions().map { it.kind },
            )
            drainAcceptedSessionWork(harness)
            assertSame(active, harness.session.state.value)
        }
    }

    // Verification: API-03
    @Test
    @Config(sdk = [Build.VERSION_CODES.S_V2])
    fun deadlineEnteredAfterFirstActiveLeavesClockUnreadAndSessionRunning() = runTest {
        capacityHarness(CapturePlatformFixture()).use { harness ->
            startActiveSession(harness, ScreenCaptureParameters())
            drainAcceptedSessionWork(harness)
            val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            val clockReads = harness.clock.readCount()
            harness.clock.enqueueFailure(IllegalStateException("Obsolete deadline read the clock"))

            checkNotNull(harness.enterNextDelayedEntry()).awaitSuccessfulCompletion()
            drainAcceptedSessionWork(harness)

            assertSame(active, harness.session.state.value)
            assertEquals(clockReads, harness.clock.readCount())
        }
    }

    // Verification: API-03
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun deadlineWorkerHandoffFailureWaitsForFirstControlEntry() = runTest {
        val dispatchFailure = IllegalStateException("deadline worker submit failed")
        for (outcome in listOf(DispatchOutcome.Reject, DispatchOutcome.Throw(dispatchFailure))) {
            SessionHarness(bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics).use { harness ->
                val start = async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { harness.session.start(ScreenCaptureParameters()) }
                }
                harness.workerDispatcher.enqueue(outcome)

                checkNotNull(harness.enterNextDelayedEntry()).awaitSuccessfulCompletion()
                assertSame(ScreenCaptureState.Starting, harness.session.state.value)
                assertFalse(start.isCompleted)

                // The deadline failure leaves Bootstrap free to reach the first Control checkpoint.
                assertTrue(harness.enterNextWorkerSuccessfully())
                assertTrue(harness.enterNextControlTask())
                val failure = assertIs<ScreenCaptureException>(start.await().exceptionOrNull())
                assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
                if (outcome is DispatchOutcome.Throw) assertSame(dispatchFailure, failure.cause)
                assertSame(ScreenCaptureProblem.InternalFailure, assertIs<ScreenCaptureState.Failed>(harness.session.state.value).problem)
                harness.drainWorkerTasks()
            }
        }
    }

    // Verification: API-03
    @Test
    @Config(sdk = [Build.VERSION_CODES.S_V2])
    fun lateDeadlineHandoffExceptionCannotReplaceAnEnteredCheck() = runTest {
        val throwAfterPlacement = AtomicBoolean()
        val workerPlaced = CountDownLatch(1)
        val handoffMayThrow = CountDownLatch(1)
        capacityHarness(
            CapturePlatformFixture(),
            afterWorkerDispatch = { accepted ->
                if (accepted && throwAfterPlacement.compareAndSet(true, false)) {
                    workerPlaced.countDown()
                    check(handoffMayThrow.await(5L, TimeUnit.SECONDS)) { "Deadline worker handoff was not released" }
                    throw IllegalStateException("Deadline worker submit threw after placement")
                }
            },
        ).use { harness ->
            val start = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { harness.session.start(ScreenCaptureParameters()) }
            }
            assertTrue(harness.enterNextWorkerSuccessfully())
            harness.clock.setDefaultNanos(1_000_000_000L)
            throwAfterPlacement.set(true)
            val timerEntry = checkNotNull(harness.enterNextDelayedEntry())
            try {
                assertTrue(workerPlaced.await(5L, TimeUnit.SECONDS), "Deadline worker was not placed")
                assertTrue(harness.enterNextWorkerSuccessfully())
                assertEquals(
                    listOf(ScheduleAttemptKind.Accepted, ScheduleAttemptKind.Accepted),
                    harness.delayedEntryScheduler.submissions().map { it.kind },
                )
            } finally {
                handoffMayThrow.countDown()
            }
            timerEntry.awaitSuccessfulCompletion()
            harness.driveUntil { harness.session.state.value !is ScreenCaptureState.Starting }
            start.await().getOrThrow()
            assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            requestStopAndDrainSession(harness)
        }
    }

    // Verification: API-03
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun handedOffDeadlineAfterStopLeavesClockUnread() = runTest {
        SessionHarness(bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics).use { harness ->
            val start = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { harness.session.start(ScreenCaptureParameters()) }
            }
            assertTrue(harness.enterNextWorkerSuccessfully())
            checkNotNull(harness.enterNextDelayedEntry()).awaitSuccessfulCompletion()
            harness.session.requestStop()

            val stopped = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
            assertIs<CancellationException>(start.await().exceptionOrNull())
            val clockReads = harness.clock.readCount()
            // The timer already handed off this worker task before the stop fenced the deadline.
            assertTrue(harness.enterNextWorkerSuccessfully())
            assertEquals(clockReads, harness.clock.readCount())
            assertSame(stopped, harness.session.state.value)
            harness.drainWorkerTasks()
        }
    }

    // Verification: API-03
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun blockedDeadlineCutoffLeavesSharedTimerFreeAndWorkerThrowableIsCaptured() = runTest {
        val cutoffEntered = CountDownLatch(1)
        val cutoffMayThrow = CountDownLatch(1)
        val encoder = mockk<EncoderSession>()
        every { encoder.requestCutoff() } answers {
            cutoffEntered.countDown()
            check(cutoffMayThrow.await(5L, TimeUnit.SECONDS)) { "Expected test to release cutoff" }
            throw AssertionError("Uncontained cutoff failure")
        }
        val scheduler = ManualDelayedEntryScheduler()
        scheduler.use {
            SessionHarness(
                bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
                encoderSessionOverride = encoder,
                delayedEntryScheduler = scheduler,
            ).use { first ->
                SessionHarness(bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics, delayedEntryScheduler = scheduler).use { second ->
                    backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { first.session.start(ScreenCaptureParameters()) }
                    val secondStart = async(start = CoroutineStart.UNDISPATCHED) {
                        runCatching { second.session.start(ScreenCaptureParameters()) }
                    }
                    assertTrue(first.enterNextWorkerSuccessfully())
                    assertTrue(second.enterNextWorkerSuccessfully())
                    first.clock.setDefaultNanos(10_000_000_000L)
                    second.clock.setDefaultNanos(10_000_000_000L)

                    checkNotNull(first.enterNextDelayedEntry()).awaitSuccessfulCompletion()
                    val firstCheck = checkNotNull(first.enterNextWorker())
                    try {
                        assertTrue(cutoffEntered.await(5L, TimeUnit.SECONDS), "First cutoff did not enter")
                        checkNotNull(second.enterNextDelayedEntry()).awaitSuccessfulCompletion()
                        assertTrue(second.enterNextWorkerSuccessfully())
                        val failure = assertIs<ScreenCaptureException>(secondStart.await().exceptionOrNull())
                        assertSame(ScreenCaptureProblem.CaptureUnavailable, failure.problem)
                        assertSame(ScreenCaptureState.Starting, first.session.state.value)
                    } finally {
                        cutoffMayThrow.countDown()
                    }
                    firstCheck.awaitSuccessfulCompletion()
                    assertSame(ScreenCaptureState.Starting, first.session.state.value)
                    second.drainWorkerTasks()
                }
            }
        }
    }

    // Verification: SES-07
    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun invalidRequestSuspendsWithDirtyStatsWithheldUntilActiveRecovery() = runTest {
        val platform = CapturePlatformFixture()
        val encoder = RecordingRgbaEncoderSession()
        val initialParameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        val invalidParameters = initialParameters.copy(
            crop = CropInsetsPx(left = 8, top = 0, right = 0, bottom = 0),
        )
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
                startActiveSessionWithAuthoritativeResize(harness, platform, initialParameters)
                val initialActive = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
                val publishedBeforeFrame = harness.session.stats.value
                val readbackNanos = 123L
                platform.runOnceDuringNextReadback { harness.clock.setDefaultNanos(readbackNanos) }
                platform.deliverSourceFrame(rgbaSeed = 31)
                harness.driveUntil { encoder.submissions.size == 1 }
                assertFixtureRgba(encoder.submissions.single().copyPixels(), widthPx = 8, heightPx = 6, seed = 31)
                assertEquals(publishedBeforeFrame, harness.session.stats.value)

                harness.session.updateParameters(invalidParameters)
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Suspended }
                assertSuspended(
                    state = harness.session.state.value,
                    expectedProblem = ScreenCaptureProblem.InvalidRequest,
                    expectedRequested = invalidParameters,
                    expectedLastOutputInfo = initialActive.outputInfo,
                )

                harness.clock.setDefaultNanos(1_000_000_000L)
                platform.deliverCapturedContentVisibilityChanged(isVisible = true)
                harness.driveUntil {
                    (harness.session.state.value as? ScreenCaptureState.Suspended)?.isCapturedContentVisible == true
                }
                assertEquals(publishedBeforeFrame, harness.session.stats.value)

                harness.session.updateParameters(initialParameters)
                harness.driveUntil {
                    val state = harness.session.state.value
                    state is ScreenCaptureState.Active &&
                            state.outputInfo.parameters == initialParameters &&
                            harness.session.stats.value.capturedFrameCount == 1L
                }

                val recovered = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
                assertEquals(initialParameters, recovered.requestedParameters)
                assertEquals(initialParameters, recovered.outputInfo.parameters)
                assertEquals(1L, harness.session.stats.value.capturedFrameCount)
                assertEquals(readbackNanos.nanoseconds, harness.session.stats.value.averageReadbackDuration)
                assertEquals(1, encoder.submissions.size)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: MET-03
    // Verification: SES-03
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun metricsLossSuspendsAndRecoversBeforeSourceFailureTerminates() = runTest {
        val platform = CapturePlatformFixture()
        val encoder = RecordingRgbaEncoderSession()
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
            encoderSessionOverride = encoder,
        ).use { harness ->
            try {
                startActiveSession(harness, parameters)
                val initialActive = assertIs<ScreenCaptureState.Active>(harness.session.state.value)

                harness.emitMetrics(null)
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Suspended }
                assertSuspended(
                    state = harness.session.state.value,
                    expectedProblem = ScreenCaptureProblem.CaptureUnavailable,
                    expectedRequested = parameters,
                    expectedLastOutputInfo = initialActive.outputInfo,
                )

                harness.emitMetrics(CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320))
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Active }
                val recovered = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
                assertEquals(parameters, recovered.requestedParameters)
                assertEquals(initialActive.outputInfo, recovered.outputInfo)

                assertTrue(encoder.submissions.isEmpty())
                platform.deliverSourceFrame(rgbaSeed = 53)
                harness.driveUntil { encoder.submissions.size == 1 }
                assertSame(recovered.outputInfo, encoder.submissions.single().revision.outputInfo)
                assertFixtureRgba(encoder.submissions.single().copyPixels(), widthPx = 8, heightPx = 6, seed = 53)

                harness.failMetrics(IllegalStateException("Injected metrics-source failure"))
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Failed }
                val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
                assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
                assertEquals(parameters, failed.requestedParameters)
                assertEquals(recovered.outputInfo, failed.lastOutputInfo)

                drainAcceptedSessionWork(harness)
                harness.session.requestStop()
                assertEquals(failed, harness.session.state.value)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: API-04
    // Verification: SES-03
    @Test
    @Config(sdk = [Build.VERSION_CODES.S_V2])
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun equalResubmissionReevaluatesRollbackSafeResourceExhaustionAndRecovers() = runTest {
        val platform = CapturePlatformFixture()
        val encoder = RecordingRgbaEncoderSession()
        val initialParameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        val downscaledParameters = initialParameters.copy(outputSize = OutputSize.ScaleFactor(0.5))
        SessionHarness(
            bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
            metrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320),
            platformSdkInt = Build.VERSION_CODES.S_V2,
            projection = platform.projection,
            projectionPlatform = platform.projectionPlatform,
            eglPlatform = platform.eglPlatform,
            glesPlatform = platform.glesPlatform,
            targetPlatform = platform.targetPlatform,
            encoderSessionOverride = encoder,
        ).use { harness ->
            try {
                startActiveSession(harness, initialParameters)
                val initialActive = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
                platform.failNextReplacementSurfaceTextureCreation(
                    Surface.OutOfResourcesException("Injected replacement SurfaceTexture allocation denial"),
                )

                harness.session.updateParameters(downscaledParameters)
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Suspended }
                drainAcceptedSessionWork(harness)
                val suspended = harness.session.state.value
                assertSuspended(
                    state = suspended,
                    expectedProblem = ScreenCaptureProblem.ResourceExhausted,
                    expectedRequested = downscaledParameters,
                    expectedLastOutputInfo = initialActive.outputInfo,
                )
                assertSame(downscaledParameters, assertIs<ScreenCaptureState.Suspended>(suspended).requestedParameters)
                verify(exactly = 2) { platform.targetPlatform.createSurfaceTexture(any()) }
                verify(exactly = 1) {
                    platform.targetPlatform.setDefaultBufferSize(any(), any(), any())
                    platform.targetPlatform.createSurface(any())
                    platform.targetPlatform.setFrameListener(any(), any(), any())
                }
                platform.verifyNoProjectionTopologyChanges()

                drainAcceptedSessionWork(harness)
                assertSame(suspended, harness.session.state.value)
                platform.deliverSourceFrame(rgbaSeed = 37)
                drainAcceptedSessionWork(harness)
                assertTrue(encoder.borrowed.isEmpty())
                assertTrue(encoder.submissions.isEmpty())

                platform.failNextReplacementSurfaceTextureCreation(
                    Surface.OutOfResourcesException("Injected repeated replacement SurfaceTexture allocation denial"),
                )
                harness.session.updateParameters(downscaledParameters.copy())
                harness.session.updateParameters(downscaledParameters.copy())
                drainAcceptedSessionWork(harness)
                val renewedSuspension = harness.session.state.value
                assertSuspended(
                    state = renewedSuspension,
                    expectedProblem = ScreenCaptureProblem.ResourceExhausted,
                    expectedRequested = downscaledParameters,
                    expectedLastOutputInfo = initialActive.outputInfo,
                )
                assertSame(
                    downscaledParameters,
                    assertIs<ScreenCaptureState.Suspended>(renewedSuspension).requestedParameters,
                )
                assertSame(initialActive.outputInfo, renewedSuspension.lastOutputInfo)
                verify(exactly = 3) { platform.targetPlatform.createSurfaceTexture(any()) }

                drainAcceptedSessionWork(harness)
                assertSame(renewedSuspension, harness.session.state.value)
                verify(exactly = 3) { platform.targetPlatform.createSurfaceTexture(any()) }

                harness.session.updateParameters(downscaledParameters.copy())
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Active }
                val recovered = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
                assertSame(downscaledParameters, recovered.requestedParameters)
                assertSame(downscaledParameters, recovered.outputInfo.parameters)
                assertEquals(4, recovered.outputInfo.finalImageSize.widthPx)
                assertEquals(3, recovered.outputInfo.finalImageSize.heightPx)
                verify(exactly = 4) { platform.targetPlatform.createSurfaceTexture(any()) }
                platform.verifySingleSurfaceReplacement()

                harness.session.updateParameters(downscaledParameters.copy())
                drainAcceptedSessionWork(harness)
                assertSame(recovered, harness.session.state.value)
                verify(exactly = 4) { platform.targetPlatform.createSurfaceTexture(any()) }

                platform.deliverSourceFrame(rgbaSeed = 61)
                harness.driveUntil { encoder.submissions.size == 1 }
                assertEquals(1, platform.sourceUpdateCount())
                val submitted = encoder.submissions.single()
                assertSame(downscaledParameters, submitted.revision.outputInfo.parameters)
                assertFixtureRgba(submitted.copyPixels(), widthPx = 4, heightPx = 3, seed = 61)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: API-03
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun recoverableProblemsBeforeFirstActiveFailWithoutSuspension() = runTest {
        assertStartupFailure(
            expectedProblem = ScreenCaptureProblem.InvalidRequest,
            parameters = ScreenCaptureParameters(crop = CropInsetsPx(left = 8, top = 0, right = 0, bottom = 0)),
            metrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320),
        )
        assertStartupFailure(
            expectedProblem = ScreenCaptureProblem.ResourceExhausted,
            parameters = ScreenCaptureParameters(
                outputSize = OutputSize.TargetSize(
                    widthPx = Int.MAX_VALUE,
                    heightPx = 1,
                    contentMode = OutputSize.ContentMode.Stretch,
                ),
            ),
            metrics = CaptureMetrics(widthPx = 1, heightPx = 1, densityDpi = 320),
        )
        assertStartupFailure(
            expectedProblem = ScreenCaptureProblem.CaptureUnavailable,
            parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0)),
            metrics = null,
            completeUnavailableMetrics = true,
        )
    }

    // Verification: SES-02
    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun currentProjectionStopBeatsRequestedContenderAndFreezesFinalState() = runTest {
        val platform = CapturePlatformFixture()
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
        ).use { harness ->
            try {
                startActiveSessionWithAuthoritativeResize(harness, platform, parameters)
                val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)

                platform.deliverProjectionStopped()
                assertEquals(active, harness.session.state.value)
                harness.session.requestStop()
                driveControlAndCaptureUntil(harness) { harness.session.state.value is ScreenCaptureState.Stopped }

                val stopped = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
                assertSame(ScreenCaptureStopReason.ProjectionStopped, stopped.reason)
                assertEquals(parameters, stopped.requestedParameters)
                assertEquals(active.outputInfo, stopped.lastOutputInfo)
                val frozen = harness.session.stats.value

                drainAcceptedSessionWork(harness)
                harness.session.requestStop()
                platform.deliverCapturedContentVisibilityChanged(isVisible = true)
                drainAcceptedSessionWork(harness)
                assertEquals(stopped, harness.session.state.value)
                assertEquals(frozen, harness.session.stats.value)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: SES-03
    // Verification: SES-07
    @Test
    @Config(sdk = [Build.VERSION_CODES.TIRAMISU])
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun staleOwnerInvalidatedReadFailsExactlyWhileOrdinaryAdmissionRemainsOpen() = runTest {
        val platform = CapturePlatformFixture()
        val encoder = RecordingRgbaEncoderSession()
        val initialParameters = ScreenCaptureParameters(
            outputSize = OutputSize.ScaleFactor(1.0),
            frameRate = FrameRate.Auto,
        )
        val staleRevisionParameters = initialParameters.copy(frameRate = FrameRate.MaxFps(15))
        val latestParameters = initialParameters.copy(frameRate = FrameRate.MaxFps(30))
        SessionHarness(
            bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
            metrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320),
            platformSdkInt = Build.VERSION_CODES.TIRAMISU,
            projection = platform.projection,
            projectionPlatform = platform.projectionPlatform,
            eglPlatform = platform.eglPlatform,
            glesPlatform = platform.glesPlatform,
            targetPlatform = platform.targetPlatform,
            encoderSessionOverride = encoder,
        ).use { harness ->
            try {
                startActiveSession(harness, initialParameters)
                val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
                drainAcceptedSessionWork(harness)
                platform.failNextSourceUpdate(IllegalStateException("Injected stale read owner invalidation"))
                platform.deliverSourceFrame(rgbaSeed = 43)
                val staleRead = claimNextCaptureTask(harness)
                val staleLoan = encoder.borrowed.single()

                harness.session.updateParameters(staleRevisionParameters)
                staleRead.run()
                assertEquals(active, harness.session.state.value)

                harness.session.updateParameters(latestParameters)
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Failed }

                val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
                assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
                assertEquals(latestParameters, failed.requestedParameters)
                assertEquals(active.outputInfo, failed.lastOutputInfo)
                assertEquals(1L, harness.session.stats.value.failedInputDropCount)
                assertEquals(0L, harness.session.stats.value.capturedFrameCount)

                drainAcceptedSessionWork(harness)
                assertSame(staleLoan, encoder.discarded.single())
                assertTrue(encoder.submissions.isEmpty())
                harness.session.requestStop()
                assertEquals(failed, harness.session.state.value)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun TestScope.assertStartupFailure(
        expectedProblem: ScreenCaptureProblem,
        parameters: ScreenCaptureParameters,
        metrics: CaptureMetrics?,
        completeUnavailableMetrics: Boolean = false,
    ) {
        val platform = CapturePlatformFixture()
        SessionHarness(
            bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
            metrics = metrics,
            platformSdkInt = Build.VERSION_CODES.N,
            projection = platform.projection,
            projectionPlatform = platform.projectionPlatform,
            eglPlatform = platform.eglPlatform,
            glesPlatform = platform.glesPlatform,
            targetPlatform = platform.targetPlatform,
        ).use { harness ->
            val initialStats = harness.session.stats.value
            // In this serialized arrangement the collector body does not suspend, so eager collection can observe
            // transient Suspended. It is not a general receipt for publication history or ordering.
            val transientStates = CopyOnWriteArrayList<ScreenCaptureState>()
            val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                harness.session.state.collect(transientStates::add)
            }
            val start = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { harness.session.start(parameters) }.exceptionOrNull()
            }
            try {
                if (completeUnavailableMetrics) {
                    harness.driveUntil { harness.metricsSubscriptionCount() == 1 }
                    harness.completeMetrics()
                }
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Failed }

                val startFailure = assertIs<ScreenCaptureException>(start.await())
                assertSame(expectedProblem, startFailure.problem)
                val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
                assertSame(expectedProblem, failed.problem)
                assertEquals(parameters, failed.requestedParameters)
                assertNull(failed.lastOutputInfo)
                assertTrue(transientStates.none { it is ScreenCaptureState.Suspended })
                assertEquals(initialStats, harness.session.stats.value)
            } finally {
                collector.cancelAndJoin()
            }
        }
    }

    private fun assertSuspended(
        state: ScreenCaptureState,
        expectedProblem: ScreenCaptureProblem,
        expectedRequested: ScreenCaptureParameters,
        expectedLastOutputInfo: CaptureOutputInfo,
    ) {
        val suspended = assertIs<ScreenCaptureState.Suspended>(state)
        assertSame(expectedProblem, suspended.problem)
        assertEquals(expectedRequested, suspended.requestedParameters)
        assertEquals(expectedLastOutputInfo, suspended.lastOutputInfo)
    }

    private fun assertZeroStats(stats: ScreenCaptureStats) {
        assertEquals(0L, stats.capturedFrameCount)
        assertEquals(0L, stats.inputDropReasonCount)
    }

    private suspend fun startActiveSessionWithAuthoritativeResize(
        harness: SessionHarness,
        platform: CapturePlatformFixture,
        parameters: ScreenCaptureParameters,
    ) = coroutineScope {
        val start = async(start = CoroutineStart.UNDISPATCHED) {
            harness.session.start(parameters)
        }
        harness.driveUntil(platform::initialVirtualDisplayReturned)
        platform.deliverCapturedContentResize(widthPx = 8, heightPx = 6)
        harness.driveUntil { harness.session.state.value is ScreenCaptureState.Active }
        start.await()
    }

    private fun claimNextCaptureTask(harness: SessionHarness): Runnable {
        repeat(32) {
            harness.claimNextCaptureTask()?.let { return it }
            harness.enterNextWorkerSuccessfully()
            harness.enterNextControlTask()
        }
        error("Controlled Session work did not expose the accepted Capture read")
    }
}
