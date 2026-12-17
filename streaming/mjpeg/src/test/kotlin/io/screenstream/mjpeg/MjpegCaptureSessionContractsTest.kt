package io.screenstream.mjpeg

import io.screenstream.capture.Rotation
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.jpeg.JpegStats
import io.screenstream.core.capture.ScreenCaptureAccess
import io.screenstream.core.module.StreamingModule
import io.screenstream.mjpeg.MjpegCaptureSession.State.Status
import io.screenstream.mjpeg.MjpegEngineState.Phase
import io.screenstream.mjpeg.http.HttpDelivery
import io.screenstream.mjpeg.http.media.JpegStore
import io.screenstream.mjpeg.settings.ImageSettings
import io.screenstream.mjpeg.settings.StreamBehaviorSettings.PostStopImage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], shadows = [InertMjpegProjectionShadow::class])
internal class MjpegCaptureSessionContractsTest {
    @get:Rule
    val koin = MjpegKoinTestRule()

    // Cases: MJPEG-CTL-16
    @Test
    fun captureOnlyStatsReceiptsKeepTheJpegFpsBaseline() = runTest {
        val engine = ControlledMjpegEngineSession()
        val session = MjpegCaptureSessionInputs().createSession(backgroundScope, { _, _, _ -> engine })
        try {
            session.start()
            runCurrent()
            ShadowSystemClock.advanceBy(Duration.ofSeconds(1L))
            engine.jpegStats = jpegStatsWithPublications(10L)
            advanceTimeBy(1.seconds)
            runCurrent()
            assertEquals(10.0, checkNotNull(session.sessionStatistics).currentFps)

            ShadowSystemClock.advanceBy(Duration.ofMillis(500L))
            val captureOnly = ScreenCaptureStats::class.java.declaredConstructors.single { it.parameterCount == 4 }.apply {
                isAccessible = true
            }.newInstance(1L, kotlin.time.Duration.ZERO, 0L, 0L) as ScreenCaptureStats
            engine.captureStats.value = captureOnly
            runCurrent()
            assertSame(captureOnly, checkNotNull(session.sessionStatistics).captureStats)
            assertEquals(10.0, checkNotNull(session.sessionStatistics).currentFps)

            ShadowSystemClock.advanceBy(Duration.ofMillis(500L))
            engine.jpegStats = jpegStatsWithPublications(14L)
            advanceTimeBy(1.seconds)
            runCurrent()
            assertEquals(4.0, checkNotNull(session.sessionStatistics).currentFps)
        } finally {
            session.requestStop(MjpegCaptureSession.StopReason.Shutdown)
            runCurrent()
            session.awaitCleanup()
        }
    }

    // Cases: MJPEG-CTL-16
    @Test
    fun cleanupReadsLatestPublishedJpegStatsAfterObservationStops() = runTest {
        val engine = ControlledMjpegEngineSession(holdStop = true)
        val session = MjpegCaptureSessionInputs().createSession(backgroundScope, { _, _, _ -> engine })
        try {
            session.start()
            runCurrent()
            val live = jpegStatsWithPublications(2L)
            val latest = jpegStatsWithPublications(5L)
            engine.jpegStats = live
            advanceTimeBy(1.seconds)
            runCurrent()
            assertSame(live, checkNotNull(session.sessionStatistics).jpegStats)

            session.requestStop(MjpegCaptureSession.StopReason.User)
            runCurrent()
            assertTrue(engine.stopEntered.isCompleted)
            engine.jpegStats = latest
            runCurrent()
            assertSame(live, checkNotNull(session.sessionStatistics).jpegStats)

            engine.allowStopToReturn.complete(Unit)
            runCurrent()
            assertTrue(session.awaitCleanup())
            val final = checkNotNull(session.sessionStatistics)
            assertSame(latest, final.jpegStats)
            assertNull(final.currentFps)
        } finally {
            engine.allowStopToReturn.complete(Unit)
            session.requestStop(MjpegCaptureSession.StopReason.Shutdown)
            runCurrent()
            session.awaitCleanup()
        }
    }

    private fun jpegStatsWithPublications(count: Long): JpegStats {
        // Keep encode count and window FPS distinct from the publication count used by the chart.
        return JpegStats::class.java.declaredConstructors.single { it.parameterCount == 9 }.apply {
            isAccessible = true
        }.newInstance(count * 2, 0L, 0L, 0L, 0L, count, 99.0, null, null) as JpegStats
    }

    // Cases: MJPEG-CAP-07, MJPEG-CAP-08
    @Test
    fun captureGenerationSurvivesReconfigurationAndChangesAfterSuspension() = runTest {
        val engine = ControlledMjpegEngineSession()
        val delivery = JpegStoreDelivery()
        val inputs = MjpegCaptureSessionInputs()
        val session = inputs.createSession(backgroundScope, { _, _, _ -> engine }, http = delivery)
        val initialGeneration = session.state.value.captureGeneration!!
        delivery.registerCapture(session.id, initialGeneration)
        try {
            session.start()
            runCurrent()
            engine.deliver(jpeg(1))
            assertContentEquals(jpeg(1), delivery.readSelectedJpeg())
            assertSame(initialGeneration, delivery.store.snapshot().captureGeneration)

            engine.publish(MjpegEngineState(Phase.Reconfiguring))
            runCurrent()
            assertEquals(Status.Reconfiguring, session.state.value.status)
            assertSame(initialGeneration, delivery.store.snapshot().captureGeneration)
            assertContentEquals(jpeg(1), delivery.readSelectedJpeg())

            engine.publish(MjpegEngineState(Phase.Suspended, ScreenCaptureProblem.CaptureUnavailable))
            runCurrent()
            assertNull(delivery.store.snapshot().captureGeneration)
            assertEquals(JpegStore.ImageKind.Logo, delivery.store.snapshot().imageKind)
            engine.deliver(jpeg(2))
            assertContentEquals(byteArrayOf(99), delivery.readSelectedJpeg())

            engine.publish(MjpegEngineState(Phase.Reconfiguring))
            runCurrent()
            assertNull(delivery.store.snapshot().captureGeneration)
            engine.deliver(jpeg(3))
            assertContentEquals(byteArrayOf(99), delivery.readSelectedJpeg())

            engine.publish(MjpegEngineState(Phase.Active))
            runCurrent()
            val recoveredGeneration = session.state.value.captureGeneration!!
            assertNotSame(initialGeneration, recoveredGeneration)
            assertEquals(JpegStore.ImageKind.Logo, delivery.store.snapshot().imageKind)
            delivery.offerJpeg(initialGeneration, 6) { fail("Old generation entered copier") }
            engine.deliver(jpeg(4))
            assertContentEquals(jpeg(4), delivery.readSelectedJpeg())
            assertSame(recoveredGeneration, delivery.store.snapshot().captureGeneration)

            session.requestStop(MjpegCaptureSession.StopReason.User)
            assertNull(delivery.store.snapshot().captureGeneration)
            assertEquals(Status.Stopping, delivery.store.snapshot().captureStatus)
            delivery.offerJpeg(recoveredGeneration, 6) { fail("Stopped generation entered copier") }
            runCurrent()
            assertTrue(session.awaitCleanup())
        } finally {
            engine.releaseAllGates()
            session.requestStop(MjpegCaptureSession.StopReason.Shutdown)
            runCurrent()
            session.awaitCleanup()
            delivery.store.dispose()
        }
    }

    // Cases: MJPEG-CAP-07, MJPEG-CAP-08
    @Test
    fun freshFrameRecoveryCannotBeReversedByAnOlderFlowPayload() = runTest {
        val engine = ControlledMjpegEngineSession()
        val delivery = JpegStoreDelivery()
        val session = MjpegCaptureSessionInputs().createSession(backgroundScope, { _, _, _ -> engine }, http = delivery)
        delivery.registerCapture(session.id, session.state.value.captureGeneration!!)
        try {
            session.start()
            runCurrent()
            val suspended = MjpegEngineState(Phase.Suspended, ScreenCaptureProblem.ResourceExhausted)
            engine.publish(suspended)
            runCurrent()
            assertNull(session.state.value.captureGeneration)
            engine.publish(MjpegEngineState(Phase.Active), announce = false)
            engine.deliver(jpeg(8))
            val recoveredGeneration = session.state.value.captureGeneration!!
            assertContentEquals(jpeg(8), delivery.readSelectedJpeg())
            engine.announce(suspended)
            runCurrent()
            assertEquals(Status.Active, session.state.value.status)
            assertSame(recoveredGeneration, session.state.value.captureGeneration)
            assertSame(recoveredGeneration, delivery.store.snapshot().captureGeneration)
        } finally {
            engine.releaseAllGates()
            session.requestStop(MjpegCaptureSession.StopReason.Shutdown)
            runCurrent()
            session.awaitCleanup()
            delivery.store.dispose()
        }
    }

    // Cases: MJPEG-CAP-08, MJPEG-CAP-10
    @Test
    fun stopDuringBorrowedCopyRevokesPublicationWithoutWaitingForTheCopier() = runTest {
        val engine = ControlledMjpegEngineSession()
        val delivery = JpegStoreDelivery()
        lateinit var session: MjpegCaptureSession
        delivery.beforeCopy = {
            session.requestStop(MjpegCaptureSession.StopReason.User)
            assertEquals(Status.Stopping, session.state.value.status)
            assertNull(delivery.store.snapshot().captureGeneration)
        }
        session = MjpegCaptureSessionInputs().createSession(backgroundScope, { _, _, _ -> engine }, http = delivery)
        delivery.registerCapture(session.id, session.state.value.captureGeneration!!)
        try {
            session.start()
            runCurrent()
            engine.deliver(jpeg(9))
            assertEquals(JpegStore.ImageKind.Logo, delivery.store.snapshot().imageKind)
            assertContentEquals(byteArrayOf(99), delivery.readSelectedJpeg())
            runCurrent()
            assertTrue(session.awaitCleanup())
            assertNull(session.state.value.captureFailure)
        } finally {
            engine.releaseAllGates()
            session.requestStop(MjpegCaptureSession.StopReason.Shutdown)
            runCurrent()
            session.awaitCleanup()
            delivery.store.dispose()
        }
    }

    // Cases: MJPEG-CAP-08, MJPEG-CAP-10
    @Test
    fun stopReturnsWhileAnotherThreadHoldsTheCopierAndCleanupWaitsForThatExactCallback() = runBlocking {
        val engine = ControlledMjpegEngineSession(holdConsumer = true)
        val mediaStopped = CompletableDeferred<Unit>()
        val sessionEngine = object : MjpegEngineSession by engine {
            override suspend fun awaitStopped() {
                engine.awaitStopped()
                mediaStopped.complete(Unit)
            }
        }
        val delivery = JpegStoreDelivery()
        val copyEntered = CompletableDeferred<Unit>()
        val releaseCopy = java.util.concurrent.CountDownLatch(1)
        val ownerJob = SupervisorJob()
        val session = MjpegCaptureSessionInputs().createSession(CoroutineScope(ownerJob + Dispatchers.Default), { _, _, _ -> sessionEngine }, http = delivery)
        val executor = java.util.concurrent.Executors.newFixedThreadPool(2)
        var callbackTask: java.util.concurrent.Future<*>? = null
        var stopTask: java.util.concurrent.Future<*>? = null
        delivery.beforeCopy = {
            copyEntered.complete(Unit)
            check(releaseCopy.await(20, java.util.concurrent.TimeUnit.SECONDS))
        }
        delivery.registerCapture(session.id, session.state.value.captureGeneration!!)
        try {
            session.start()
            withTimeout(5.seconds) { session.state.first { it.isStreaming && it.status == Status.Active } }
            val submittedCallbackTask = executor.submit {
                try {
                    engine.deliver(jpeg(42))
                } finally {
                    engine.allowConsumerUnregisterToReturn.complete(Unit)
                }
            }
            callbackTask = submittedCallbackTask
            withTimeout(5.seconds) { copyEntered.await() }
            val stopReturned = CompletableDeferred<Unit>()
            val submittedStopTask = executor.submit {
                session.requestStop(MjpegCaptureSession.StopReason.User)
                stopReturned.complete(Unit)
            }
            stopTask = submittedStopTask
            withTimeout(5.seconds) { stopReturned.await(); mediaStopped.await(); engine.consumerUnregisterEntered.await() }
            submittedStopTask.get(5, java.util.concurrent.TimeUnit.SECONDS)
            assertFalse(submittedCallbackTask.isDone)
            assertEquals(Status.Stopping, session.state.value.status)
            assertNull(delivery.store.snapshot().captureGeneration)
            assertEquals(JpegStore.ImageKind.Logo, delivery.store.snapshot().imageKind)
            assertNull(session.state.value.cleanupSucceeded)
            val cleanupResult = async(start = CoroutineStart.UNDISPATCHED) { session.awaitCleanup() }
            assertFalse(cleanupResult.isCompleted)
            releaseCopy.countDown()
            submittedCallbackTask.get(5, java.util.concurrent.TimeUnit.SECONDS)
            assertTrue(withTimeout(5.seconds) { cleanupResult.await() })
            assertEquals(JpegStore.ImageKind.Logo, delivery.store.snapshot().imageKind)
            assertContentEquals(byteArrayOf(99), delivery.readSelectedJpeg())
            assertNull(session.state.value.captureFailure)
            assertNull(session.state.value.cleanupFailure)
        } finally {
            releaseCopy.countDown()
            try {
                callbackTask?.get(5, java.util.concurrent.TimeUnit.SECONDS)
            } finally {
                try {
                    stopTask?.get(5, java.util.concurrent.TimeUnit.SECONDS)
                } finally {
                    engine.releaseAllGates()
                    session.requestStop(MjpegCaptureSession.StopReason.Shutdown)
                    try {
                        withTimeout(5.seconds) { session.awaitCleanup(); ownerJob.cancelAndJoin() }
                    } finally {
                        executor.shutdownNow()
                        delivery.store.dispose()
                    }
                }
            }
        }
    }

    // Cases: MJPEG-CAP-04, MJPEG-CAP-07
    @Test
    fun stoppedStartupSettlesWithoutWaitingForAStateNotification() = runTest {
        val base = ControlledMjpegEngineSession()
        val engine = object : MjpegEngineSession by base {
            override suspend fun start(parameters: ScreenCaptureParameters): ScreenCaptureStart {
                val terminal = MjpegEngineState(Phase.Stopped, stopReason = io.screenstream.capture.ScreenCaptureStopReason.ProjectionStopped)
                base.publish(terminal, announce = false)
                return ScreenCaptureStart.Stopped
            }
        }
        val inputs = MjpegCaptureSessionInputs()
        val session = inputs.createSession(backgroundScope, { _, _, _ -> engine })
        session.start()
        runCurrent()
        assertTrue(base.stopEntered.isCompleted)
        assertTrue(session.awaitCleanup())
        assertFalse(session.state.value.startSucceeded)
        assertNull(session.state.value.captureFailure)
        assertTrue(inputs.savedConsents.isEmpty())
    }

    // Cases: MJPEG-CAP-04
    @Test
    fun subscriptionStartupFailureStopsTheOwnedSessionBeforeCaptureStarts() = runTest {
        val base = ControlledMjpegEngineSession()
        val failure = IllegalStateException("Delivery thread failed to start")
        val engine = object : MjpegEngineSession by base {
            override suspend fun consumeFrames(consumer: (MjpegBorrowedJpeg) -> Unit): Unit = throw failure
        }
        val session = MjpegCaptureSessionInputs().createSession(backgroundScope, { _, _, _ -> engine })
        session.start()
        runCurrent()
        assertTrue(session.awaitCleanup())
        assertFalse(base.startEntered.isCompleted)
        assertTrue(base.stopEntered.isCompleted)
        assertEquals("Engine.registration", session.state.value.captureFailure?.stage)
        assertSame(failure, session.state.value.captureFailure?.cause)
    }

    // Cases: MJPEG-CAP-14, MJPEG-CAP-09
    @Test
    fun defensiveStateObservationFailureEndsCaptureWhileStatisticsObservationFailureDoesNot() = runTest {
        for (failStateObservation in listOf(true, false)) {
            val baseEngine = ControlledMjpegEngineSession()
            val cause = IllegalStateException("Defensive observation failure")
            val engine = object : MjpegEngineSession by baseEngine {
                override val states: Flow<MjpegEngineState> = if (failStateObservation) flow { throw cause } else baseEngine.states
                override val captureStats: StateFlow<ScreenCaptureStats> =
                    if (!failStateObservation) baseEngine.captureStats.onSubscription { throw cause } else baseEngine.captureStats
            }
            val session = MjpegCaptureSessionInputs().createSession(backgroundScope, { _, _, _ -> engine })
            try {
                session.start()
                runCurrent()
                if (failStateObservation) {
                    assertTrue(session.awaitCleanup())
                    assertEquals("Engine.stateObservation", session.state.value.captureFailure?.stage)
                    assertSame(cause, session.state.value.captureFailure?.cause)
                    assertEquals(MjpegCaptureSession.StopReason.Error, session.state.value.stopReason)
                } else {
                    assertTrue(session.state.value.isStreaming)
                    assertNull(session.state.value.captureFailure)
                    assertNull(session.sessionStatistics)
                    session.requestStop(MjpegCaptureSession.StopReason.User)
                    runCurrent()
                    assertTrue(session.awaitCleanup())
                    assertNull(session.state.value.captureFailure)
                    assertEquals(baseEngine.captureStats.value, session.sessionStatistics!!.captureStats)
                    assertNull(session.sessionStatistics!!.currentFps)
                }
            } finally {
                baseEngine.releaseAllGates()
                session.requestStop(MjpegCaptureSession.StopReason.Shutdown)
                runCurrent()
                session.awaitCleanup()
            }
        }
    }

    // Cases: MJPEG-CAP-14
    @Test
    fun unexpectedSuspensionProblemIsRejectedByStateProjection() {
        for (problem in listOf(null, ScreenCaptureProblem.InternalFailure, ScreenCaptureProblem.UnsupportedColorSpace)) {
            val state = MjpegCaptureSession.State(Any(), engineState = MjpegEngineState(Phase.Suspended, problem))
            assertFailsWith<IllegalStateException> { state.suspensionProblem }
        }
    }

    // Cases: MJPEG-CAP-02, MJPEG-CAP-03
    @Test
    fun cancellationAfterForegroundPreparationStillRollsBackBeforeGrantDelivery() = runTest {
        val prepared = CompletableDeferred<Unit>()
        val neverDeliver = CompletableDeferred<ScreenCaptureAccess.ConsentResult>()
        val finished = mutableListOf<StreamingModule.CaptureAttemptId>()
        val events = mutableListOf<String>()
        val access = object : ScreenCaptureAccess {
            override suspend fun requestConsent(
                attempt: StreamingModule.CaptureAttemptId,
                attemptJob: Job,
                prepareForeground: () -> Boolean
            ): ScreenCaptureAccess.ConsentResult {
                assertSame(currentCoroutineContext()[Job], attemptJob)
                assertTrue(prepareForeground())
                prepared.complete(Unit)
                return neverDeliver.await()
            }

            override fun createProjection(
                grant: ScreenCaptureAccess.Grant,
                retryAfterRecentForegroundStart: Boolean
            ): android.media.projection.MediaProjection = error("No grant delivered")

            override fun finishProjectionCreation(attempt: StreamingModule.CaptureAttemptId) {
                finished += attempt
            }

            override fun saveConsentForReuse(grant: ScreenCaptureAccess.Grant) = error("No grant delivered")
        }
        val session = MjpegCaptureSession(
            StreamingModule.CaptureAttemptId(StreamingModule.InstanceId(StreamingModule.Id("MJPEG"))), ImageSettings(), Any(),
            org.robolectric.RuntimeEnvironment.getApplication(), backgroundScope, access, ControlledHttpDelivery(),
            enterForeground = { events += "promoted"; true }, leaveForeground = { events += "rolled back" },
        )
        session.start()
        runCurrent()
        assertTrue(prepared.isCompleted)
        session.requestStop(MjpegCaptureSession.StopReason.User)
        runCurrent()
        assertTrue(session.awaitCleanup())
        assertEquals(listOf("promoted", "rolled back"), events)
        assertEquals(listOf(session.id), finished)
        assertNull(session.state.value.captureFailure)
    }

    // Cases: MJPEG-CAP-02, MJPEG-CAP-04, MJPEG-CAP-11
    @Test
    fun projectionReturnedAfterStopStillTransfersToAnEngineAndItsCleanupIsAwaited() = runBlocking {
        val projectionCreationEntered = CompletableDeferred<Unit>()
        val allowProjectionCreationToReturn = java.util.concurrent.CountDownLatch(1)
        val engine = ControlledMjpegEngineSession(holdStop = true)
        val ownerJob = SupervisorJob()
        val scope = CoroutineScope(ownerJob + Dispatchers.Default)
        val projection = org.robolectric.shadow.api.Shadow.newInstanceOf(android.media.projection.MediaProjection::class.java)
        val inputs = MjpegCaptureSessionInputs(projection = projection, projectionCreation = {
            projectionCreationEntered.complete(Unit)
            check(allowProjectionCreationToReturn.await(20, java.util.concurrent.TimeUnit.SECONDS))
            projection
        })
        val transferredProjection = java.util.concurrent.atomic.AtomicReference<android.media.projection.MediaProjection>()
        val session = inputs.createSession(scope, { _, projection, _ -> transferredProjection.set(projection); engine })
        try {
            session.start()
            withTimeout(5.seconds) { projectionCreationEntered.await() }
            session.requestStop(MjpegCaptureSession.StopReason.User)
            allowProjectionCreationToReturn.countDown()
            withTimeout(5.seconds) { engine.stopEntered.await() }
            assertSame(projection, transferredProjection.get())
            assertEquals(listOf(session.id), inputs.projectionCreationFinishes)
            assertEquals(MjpegCaptureSession.StopReason.User, session.state.value.stopReason)
            assertNull(session.state.value.cleanupSucceeded)
            assertTrue(inputs.savedConsents.isEmpty())
            engine.allowStopToReturn.complete(Unit)
            assertTrue(withTimeout(5.seconds) { session.awaitCleanup() })
            assertEquals(listOf(session.id, session.id), inputs.projectionCreationFinishes)
            assertNull(session.state.value.captureFailure)
        } finally {
            allowProjectionCreationToReturn.countDown()
            engine.releaseAllGates()
            session.requestStop(MjpegCaptureSession.StopReason.Shutdown)
            withTimeout(5.seconds) { session.awaitCleanup(); ownerJob.cancelAndJoin() }
        }
    }

    // Cases: MJPEG-CAP-06, MJPEG-CAP-07
    @Test
    fun blockedParameterUpdateDoesNotDelayTerminalStateHandling() = runBlocking {
        val baseEngine = ControlledMjpegEngineSession()
        val parameterUpdateEntered = CompletableDeferred<Unit>()
        val allowParameterUpdateToReturn = java.util.concurrent.CountDownLatch(1)
        val ownerJob = SupervisorJob()
        val engine = object : MjpegEngineSession by baseEngine {
            override fun tryUpdate(parameters: ScreenCaptureParameters): Boolean {
                parameterUpdateEntered.complete(Unit)
                check(allowParameterUpdateToReturn.await(20, java.util.concurrent.TimeUnit.SECONDS))
                return false
            }
        }
        val session = MjpegCaptureSessionInputs().createSession(CoroutineScope(ownerJob + Dispatchers.Default), { _, _, _ -> engine })
        try {
            session.start()
            withTimeout(5.seconds) { session.state.first { it.isStreaming } }
            session.updateImageSettings(ImageSettings(rotation = Rotation.Degrees90))
            withTimeout(5.seconds) { parameterUpdateEntered.await() }
            baseEngine.publish(MjpegEngineState(Phase.Stopped, stopReason = io.screenstream.capture.ScreenCaptureStopReason.Requested))
            withTimeout(5.seconds) { session.state.first { it.isStopRequested } }
            assertEquals(MjpegCaptureSession.StopReason.System, session.state.value.stopReason)
            assertFalse(session.state.value.isStreaming)
            assertNull(session.state.value.captureGeneration)
            assertNull(session.state.value.captureFailure)
            allowParameterUpdateToReturn.countDown()
            assertTrue(withTimeout(5.seconds) { session.awaitCleanup() })
        } finally {
            allowParameterUpdateToReturn.countDown()
            baseEngine.releaseAllGates()
            session.requestStop(MjpegCaptureSession.StopReason.Shutdown)
            withTimeout(5.seconds) { session.awaitCleanup(); ownerJob.cancelAndJoin() }
        }
    }

    // Cases: MJPEG-CAP-06, MJPEG-CAP-09
    @Test
    fun unexpectedParameterSubmissionFailureEndsCaptureAndPreservesItsCauseAfterCleanup() = runTest {
        val engine = ControlledMjpegEngineSession()
        val cause = IllegalArgumentException("Unexpected image update failure")
        val session = MjpegCaptureSessionInputs().createSession(backgroundScope, { _, _, _ -> engine })
        try {
            session.start()
            runCurrent()
            engine.updateFailure = cause
            session.updateImageSettings(ImageSettings(rotation = Rotation.Degrees90))
            runCurrent()
            assertTrue(session.awaitCleanup())
            assertEquals("Engine.start", session.state.value.captureFailure?.stage)
            assertTrue(generateSequence(session.state.value.captureFailure?.cause) { it.cause }.any { it === cause })
            assertEquals(MjpegCaptureSession.StopReason.Error, session.state.value.stopReason)
            assertNull(session.state.value.cleanupFailure)
        } finally {
            engine.releaseAllGates()
            session.requestStop(MjpegCaptureSession.StopReason.Shutdown)
            runCurrent()
            session.awaitCleanup()
        }
    }

    private class JpegStoreDelivery : HttpDelivery by ControlledHttpDelivery() {
        val store = JpegStore().also { it.installLogo(byteArrayOf(99)); it.updateFallbackPolicy(PostStopImage.Placeholder) }
        var beforeCopy: () -> Unit = {}
        override fun registerCapture(id: StreamingModule.CaptureAttemptId, initialCaptureGeneration: Any): Boolean =
            store.registerCapture(id, initialCaptureGeneration)

        override fun updateCaptureStatus(id: StreamingModule.CaptureAttemptId, state: Status, captureGeneration: Any?) =
            store.updateCaptureStatus(id, state, captureGeneration)

        override fun offerJpeg(expectedCaptureGeneration: Any, byteCount: Int, copyTo: (ByteArray) -> Unit) {
            store.offerJpeg(expectedCaptureGeneration, byteCount) { beforeCopy(); copyTo(it) }
        }

        fun readSelectedJpeg(): ByteArray {
            val reader = checkNotNull(store.openReader())
            try {
                val frame = checkNotNull(reader.acquireFrame())
                try {
                    return frame.bytes.copyOf(frame.byteCount)
                } finally {
                    reader.releaseFrame(frame)
                }
            } finally {
                reader.close()
            }
        }
    }

    private fun jpeg(payload: Byte): ByteArray = byteArrayOf(-1, -40, payload, 0x22, -1, -39)
}
