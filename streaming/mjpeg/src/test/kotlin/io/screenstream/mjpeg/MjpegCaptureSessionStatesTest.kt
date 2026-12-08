package io.screenstream.mjpeg

import io.screenstream.capture.ColorMode
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.FrameRate
import io.screenstream.capture.Mirror
import io.screenstream.capture.OutputSize
import io.screenstream.capture.Rotation
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.SourceRegion
import io.screenstream.capture.jpeg.JpegBackendMode
import io.screenstream.capture.jpeg.JpegOptions
import io.screenstream.core.capture.ScreenCaptureAccess
import io.screenstream.mjpeg.MjpegCaptureSession.State.Status
import io.screenstream.mjpeg.MjpegCaptureSession.State.SuspensionProblem
import io.screenstream.mjpeg.MjpegEngineState.Phase
import io.screenstream.mjpeg.settings.ImageSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Adapter policy through lawful Engine observations, not graphics or physical projection evidence.
 * These decisions have no SDK branch; SDK 34 represents the supported 24–37 policy equivalence.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], shadows = [InertMjpegProjectionShadow::class])
internal class MjpegCaptureSessionStatesTest {
    @get:Rule
    val koin = MjpegKoinTestRule()

    // Cases: MJPEG-CAP-05
    @Test
    fun initialParametersMapBothSelectionModesAndPreserveInactiveSavedChoices() = runTest {
        val variants = listOf(
            ImageSettings(
                sourceRegion = SourceRegion.LeftHalf,
                cropEnabled = false,
                cropInsets = CropInsetsPx(2, 3, 5, 7),
                outputSelection = ImageSettings.OutputSelection.Scale,
                scalePercent = 37.5,
                targetSize = OutputSize.TargetSize(901, 607, OutputSize.ContentMode.Stretch),
                rotation = Rotation.Degrees90,
                mirror = Mirror.Horizontal,
                colorMode = ColorMode.Grayscale,
                frameRate = FrameRate.MaxFps(17),
                jpegQuality = 63,
                jpegBackendMode = JpegBackendMode.FrameworkOnly,
            ) to ScreenCaptureParameters(
                sourceRegion = SourceRegion.LeftHalf,
                crop = CropInsetsPx.ZERO,
                outputSize = OutputSize.ScaleFactor(0.375),
                rotation = Rotation.Degrees90,
                mirror = Mirror.Horizontal,
                colorMode = ColorMode.Grayscale,
                frameRate = FrameRate.MaxFps(17),
            ),
            ImageSettings(
                sourceRegion = SourceRegion.RightHalf,
                cropEnabled = true,
                cropInsets = CropInsetsPx(11, 13, 17, 19),
                outputSelection = ImageSettings.OutputSelection.TargetSize,
                scalePercent = 82.0,
                targetSize = OutputSize.TargetSize(733, 419, OutputSize.ContentMode.AspectFit),
                rotation = Rotation.Degrees270,
                mirror = Mirror.Vertical,
                colorMode = ColorMode.Color,
                frameRate = FrameRate.SamplingInterval(2.seconds),
                jpegQuality = 91,
                jpegBackendMode = JpegBackendMode.Auto,
            ) to ScreenCaptureParameters(
                sourceRegion = SourceRegion.RightHalf,
                crop = CropInsetsPx(11, 13, 17, 19),
                outputSize = OutputSize.TargetSize(733, 419, OutputSize.ContentMode.AspectFit),
                rotation = Rotation.Degrees270,
                mirror = Mirror.Vertical,
                colorMode = ColorMode.Color,
                frameRate = FrameRate.SamplingInterval(2.seconds),
            ),
        )

        for ((settings, expected) in variants) {
            val inputs = MjpegCaptureSessionInputs()
            val engine = StateEngineSession()
            val session = inputs.createSession(backgroundScope, engine.factory(inputs), initialImageSettings = settings)
            try {
                session.start()
                runCurrent()

                assertCaptureState(session, Status.Starting, streaming = false)
                assertTrue(engine.startEntered.isCompleted)
                assertEquals(expected, engine.initialParameters)
                assertEquals(expected, engine.acceptedParameters)
                assertEquals(JpegOptions(settings.jpegQuality), engine.jpegOptionsAtStart)
                assertEquals(settings.jpegBackendMode, engine.backendMode)
            } finally {
                releaseGatesAndAwaitCleanup(session, engine)
            }
        }
    }

    // Cases: MJPEG-CAP-05, MJPEG-CAP-06
    @Test
    fun latestDesireSurvivesConsentAndForegroundWhileBackendStaysFixed() = runTest {
        val grant = object : ScreenCaptureAccess.Grant {}
        val consent = CompletableDeferred<ScreenCaptureAccess.Grant?>()
        val promotionEntered = CompletableDeferred<Unit>()
        val latestSettings = ImageSettings(
            sourceRegion = SourceRegion.RightHalf,
            cropEnabled = true,
            cropInsets = CropInsetsPx(4, 6, 8, 10),
            outputSelection = ImageSettings.OutputSelection.TargetSize,
            scalePercent = 21.0,
            targetSize = OutputSize.TargetSize(811, 457, OutputSize.ContentMode.Stretch),
            rotation = Rotation.Degrees180,
            mirror = Mirror.Vertical,
            colorMode = ColorMode.Grayscale,
            frameRate = FrameRate.MaxFps(29),
            jpegQuality = 73,
            jpegBackendMode = JpegBackendMode.Auto,
        )
        val expectedParameters = ScreenCaptureParameters(
            sourceRegion = SourceRegion.RightHalf,
            crop = CropInsetsPx(4, 6, 8, 10),
            outputSize = OutputSize.TargetSize(811, 457, OutputSize.ContentMode.Stretch),
            rotation = Rotation.Degrees180,
            mirror = Mirror.Vertical,
            colorMode = ColorMode.Grayscale,
            frameRate = FrameRate.MaxFps(29),
        )
        val engine = StateEngineSession()
        lateinit var session: MjpegCaptureSession
        val inputs = MjpegCaptureSessionInputs(
            grant = grant,
            consent = { consent.await() },
            promotion = {
                assertFalse(engine.startEntered.isCompleted)
                session.updateImageSettings(latestSettings.copy(jpegQuality = 57))
                session.updateImageSettings(latestSettings)
                promotionEntered.complete(Unit)
            },
        )
        session = inputs.createSession(
            backgroundScope,
            engine.factory(inputs),
            initialImageSettings = ImageSettings(jpegBackendMode = JpegBackendMode.FrameworkOnly),
        )
        try {
            session.start()
            runCurrent()
            assertCaptureState(session, Status.WaitingForPermission, streaming = false)

            session.updateImageSettings(ImageSettings(jpegQuality = 21))
            session.updateImageSettings(ImageSettings(jpegQuality = 39))
            assertFalse(engine.startEntered.isCompleted)
            consent.complete(grant)
            runCurrent()
            assertTrue(promotionEntered.isCompleted)

            assertCaptureState(session, Status.Starting, streaming = false)
            assertEquals(expectedParameters, engine.initialParameters)
            assertEquals(JpegOptions(73), engine.jpegOptionsAtStart)
            assertEquals(JpegBackendMode.FrameworkOnly, engine.backendMode)
            engine.publish(MjpegEngineState(Phase.Active))
            engine.completeStart()
            runCurrent()
            assertCaptureState(session, Status.Active, streaming = true)

            session.updateImageSettings(latestSettings.copy(jpegQuality = 87))
            runCurrent()
            assertEquals(expectedParameters, engine.acceptedParameters)
            assertTrue(engine.submittedParameters.isEmpty())
            assertEquals(listOf(JpegOptions(73), JpegOptions(87)), engine.submittedJpegOptions)
            assertCaptureState(session, Status.Active, streaming = true)
            assertEquals(JpegBackendMode.FrameworkOnly, engine.backendMode)
        } finally {
            consent.complete(grant)
            releaseGatesAndAwaitCleanup(session, engine)
        }
    }

    // Cases: MJPEG-CAP-07
    @Test
    fun availabilityCanChangeBeforeStartupSettlesAndSuccessNeedsNoJpeg() = runTest {
        val inputs = MjpegCaptureSessionInputs()
        val engine = StateEngineSession()
        val session = inputs.createSession(backgroundScope, engine.factory(inputs))
        try {
            session.start()
            runCurrent()
            assertTrue(engine.startEntered.isCompleted)
            assertCaptureState(session, Status.Starting, streaming = false)

            engine.publish(MjpegEngineState(Phase.Starting))
            runCurrent()
            assertCaptureState(session, Status.Starting, streaming = false)
            engine.publish(MjpegEngineState(Phase.Active))
            runCurrent()
            assertCaptureState(session, Status.Active, streaming = false)

            engine.publish(MjpegEngineState(Phase.Reconfiguring))
            runCurrent()
            assertCaptureState(session, Status.Reconfiguring, streaming = false)
            engine.publish(MjpegEngineState(Phase.Suspended, problem = ScreenCaptureProblem.CaptureUnavailable))
            runCurrent()
            assertCaptureState(session, Status.Suspended, streaming = false, suspension = SuspensionProblem.CaptureUnavailable)

            engine.publish(MjpegEngineState(Phase.Active))
            runCurrent()
            assertCaptureState(session, Status.Active, streaming = false)
            engine.completeStart()
            runCurrent()
            assertCaptureState(session, Status.Active, streaming = true)
            assertNull(session.state.value.captureFailure)
            // The shared input callback rejects any JPEG; this success history delivers none.
        } finally {
            releaseGatesAndAwaitCleanup(session, engine)
        }
    }

    // Cases: MJPEG-CAP-07
    @Test
    fun confirmedCaptureStaysStreamingThroughReconfigurationAndEachRecoverableProblem() = runTest {
        val inputs = MjpegCaptureSessionInputs()
        val engine = StateEngineSession()
        val session = inputs.createSession(backgroundScope, engine.factory(inputs))
        val problems = listOf(
            ScreenCaptureProblem.InvalidRequest to SuspensionProblem.InvalidRequest,
            ScreenCaptureProblem.CaptureUnavailable to SuspensionProblem.CaptureUnavailable,
            ScreenCaptureProblem.ResourceExhausted to SuspensionProblem.ResourceExhausted,
        )
        try {
            session.start()
            runCurrent()
            engine.publish(MjpegEngineState(Phase.Active))
            engine.completeStart()
            runCurrent()
            assertCaptureState(session, Status.Active, streaming = true)

            for ((engineProblem, adapterProblem) in problems) {
                engine.publish(MjpegEngineState(Phase.Reconfiguring))
                runCurrent()
                assertCaptureState(session, Status.Reconfiguring, streaming = true)
                engine.publish(MjpegEngineState(Phase.Suspended, problem = engineProblem))
                runCurrent()
                assertCaptureState(session, Status.Suspended, streaming = true, suspension = adapterProblem)
                assertNull(session.state.value.captureFailure)

                engine.publish(MjpegEngineState(Phase.Active))
                runCurrent()
                assertCaptureState(session, Status.Active, streaming = true)
            }
        } finally {
            releaseGatesAndAwaitCleanup(session, engine)
        }
    }

    // Cases: MJPEG-CAP-05, MJPEG-CAP-06, MJPEG-CAP-07
    @Test
    fun captureSettingsWaitForRunningWhileJpegSettingsAlsoApplyDuringStartup() = runTest {
        val inputs = MjpegCaptureSessionInputs()
        val engine = StateEngineSession()
        val session = inputs.createSession(backgroundScope, engine.factory(inputs))
        try {
            session.start()
            runCurrent()
            assertCaptureState(session, Status.Starting, streaming = false)
            assertEquals(ScreenCaptureParameters.DEFAULT, engine.acceptedParameters)

            session.updateImageSettings(ImageSettings(jpegQuality = 11))
            session.updateImageSettings(ImageSettings(jpegQuality = 27))
            runCurrent()
            assertEquals(ScreenCaptureParameters.DEFAULT, engine.acceptedParameters)
            assertEquals(listOf(JpegOptions(), JpegOptions(27)), engine.submittedJpegOptions)
            engine.publish(MjpegEngineState(Phase.Starting))
            runCurrent()
            session.updateImageSettings(ImageSettings(rotation = Rotation.Degrees90, jpegQuality = 43))
            runCurrent()
            assertEquals(ScreenCaptureParameters.DEFAULT, engine.acceptedParameters)

            assertEquals(listOf(JpegOptions(), JpegOptions(27), JpegOptions(43)), engine.submittedJpegOptions)
            assertTrue(engine.submittedParameters.isEmpty())
            engine.publish(MjpegEngineState(Phase.Active))
            runCurrent()
            assertEquals(ScreenCaptureParameters(rotation = Rotation.Degrees90), engine.acceptedParameters)
            engine.completeStart()
            runCurrent()

            engine.publish(MjpegEngineState(Phase.Reconfiguring))
            runCurrent()
            session.updateImageSettings(
                ImageSettings(
                    sourceRegion = SourceRegion.LeftHalf,
                    cropEnabled = true,
                    cropInsets = CropInsetsPx(3, 5, 7, 9),
                    scalePercent = 62.5,
                    rotation = Rotation.Degrees90,
                    mirror = Mirror.Horizontal,
                    colorMode = ColorMode.Grayscale,
                    frameRate = FrameRate.MaxFps(23),
                    jpegQuality = 59,
                ),
            )
            runCurrent()
            val reconfiguredParameters = ScreenCaptureParameters(
                sourceRegion = SourceRegion.LeftHalf,
                crop = CropInsetsPx(3, 5, 7, 9),
                outputSize = OutputSize.ScaleFactor(0.625),
                rotation = Rotation.Degrees90,
                mirror = Mirror.Horizontal,
                colorMode = ColorMode.Grayscale,
                frameRate = FrameRate.MaxFps(23),
            )
            assertEquals(reconfiguredParameters, engine.acceptedParameters)
            assertCaptureState(session, Status.Reconfiguring, streaming = true)

            engine.publish(MjpegEngineState(Phase.Suspended, problem = ScreenCaptureProblem.InvalidRequest))
            runCurrent()
            val suspendedSettings = ImageSettings(
                sourceRegion = SourceRegion.RightHalf,
                cropEnabled = false,
                cropInsets = CropInsetsPx(10, 20, 30, 40),
                outputSelection = ImageSettings.OutputSelection.TargetSize,
                targetSize = OutputSize.TargetSize(641, 359, OutputSize.ContentMode.Stretch),
                rotation = Rotation.Degrees270,
                mirror = Mirror.Vertical,
                colorMode = ColorMode.Color,
                frameRate = FrameRate.SamplingInterval(3.seconds),
                jpegQuality = 97,
            )
            session.updateImageSettings(suspendedSettings)
            runCurrent()
            val suspendedParameters = ScreenCaptureParameters(
                sourceRegion = SourceRegion.RightHalf,
                crop = CropInsetsPx.ZERO,
                outputSize = OutputSize.TargetSize(641, 359, OutputSize.ContentMode.Stretch),
                rotation = Rotation.Degrees270,
                mirror = Mirror.Vertical,
                colorMode = ColorMode.Color,
                frameRate = FrameRate.SamplingInterval(3.seconds),
            )
            assertEquals(suspendedParameters, engine.acceptedParameters)
            val expectedSubmissions = listOf(
                ScreenCaptureParameters(rotation = Rotation.Degrees90),
                reconfiguredParameters,
                suspendedParameters,
            )
            assertEquals(expectedSubmissions, engine.submittedParameters)
            assertCaptureState(session, Status.Suspended, streaming = true, suspension = SuspensionProblem.InvalidRequest)

            // Equal desires are not an Engine reevaluation request, even while capture is suspended.
            session.updateImageSettings(suspendedSettings)
            runCurrent()
            assertEquals(expectedSubmissions, engine.submittedParameters)
            session.updateImageSettings(suspendedSettings.copy(jpegBackendMode = JpegBackendMode.FrameworkOnly))
            runCurrent()
            assertEquals(expectedSubmissions, engine.submittedParameters)
            assertEquals(listOf(80, 27, 43, 59, 97), engine.submittedJpegOptions.map { it.quality })
            assertEquals(JpegBackendMode.Auto, engine.backendMode)
            assertCaptureState(session, Status.Suspended, streaming = true, suspension = SuspensionProblem.InvalidRequest)
        } finally {
            releaseGatesAndAwaitCleanup(session, engine)
        }
    }

    // Cases: MJPEG-CAP-06, MJPEG-CAP-07
    @Test
    fun updateAdmissionCanCloseBeforeTheRunningObservationChanges() = runTest {
        val inputs = MjpegCaptureSessionInputs()
        val engine = StateEngineSession(holdStop = true)
        val session = inputs.createSession(backgroundScope, engine.factory(inputs))
        try {
            session.start()
            runCurrent()
            engine.publish(MjpegEngineState(Phase.Active))
            engine.completeStart()
            runCurrent()

            engine.closeAdmission()
            session.updateImageSettings(ImageSettings(rotation = Rotation.Degrees90, jpegQuality = 31))
            runCurrent()
            assertTrue(engine.rejectedUpdate.isCompleted)
            assertEquals(ScreenCaptureParameters(rotation = Rotation.Degrees90), engine.rejectedUpdate.await())
            assertEquals(listOf(JpegOptions()), engine.submittedJpegOptions)
            assertEquals(ScreenCaptureParameters.DEFAULT, engine.acceptedParameters)
            assertCaptureState(session, Status.Active, streaming = true)
            assertNull(session.state.value.captureFailure)

            engine.publish(MjpegEngineState(Phase.Stopped, stopReason = ScreenCaptureStopReason.Requested))
            runCurrent()
            assertCaptureState(session, Status.Stopping, streaming = false)
            assertTrue(engine.stopEntered.isCompleted)
            engine.releaseStop()
            runCurrent()
            assertTrue(withTimeout(5.seconds) { session.awaitCleanup() })
            assertCaptureState(session, Status.Stopped, streaming = false)
            assertNull(session.state.value.captureFailure)
            assertNull(session.state.value.cleanupFailure)
        } finally {
            releaseGatesAndAwaitCleanup(session, engine)
        }
    }

    // Cases: MJPEG-CAP-02, MJPEG-CAP-06, MJPEG-CAP-07
    @Test
    fun acceptedStopCancelsPendingOrConfirmedStartupAndIgnoresLaterDesires() = runTest {
        for (confirmStartup in listOf(false, true)) {
            val inputs = MjpegCaptureSessionInputs()
            val engine = StateEngineSession(holdStop = true)
            val session = inputs.createSession(backgroundScope, engine.factory(inputs))
            try {
                session.start()
                runCurrent()
                engine.publish(MjpegEngineState(Phase.Active))
                if (confirmStartup) engine.completeStart()
                runCurrent()
                assertCaptureState(session, Status.Active, streaming = confirmStartup)

                session.requestStop(MjpegCaptureSession.StopReason.User)
                session.updateImageSettings(ImageSettings(jpegQuality = 19))
                runCurrent()
                assertTrue(engine.stopEntered.isCompleted)
                assertEquals(ScreenCaptureParameters.DEFAULT, engine.acceptedParameters)
                assertCaptureState(session, Status.Stopping, streaming = false)
                assertNull(session.state.value.captureFailure)
                assertNull(session.state.value.cleanupSucceeded)

                engine.releaseStop()
                runCurrent()
                assertTrue(withTimeout(5.seconds) { session.awaitCleanup() })
                assertCaptureState(session, Status.Stopped, streaming = false)
                session.updateImageSettings(ImageSettings(jpegQuality = 7))
                runCurrent()
                assertEquals(ScreenCaptureParameters.DEFAULT, engine.acceptedParameters)
                assertEquals(listOf(JpegOptions()), engine.submittedJpegOptions)
                assertCaptureState(session, Status.Stopped, streaming = false)
            } finally {
                releaseGatesAndAwaitCleanup(session, engine)
            }
        }
    }

    // Cases: MJPEG-CAP-04
    @Test
    fun terminalAdmissionBeforeRegistrationRetainsFailureAndSettlesOwnedCleanupWithoutStarting() = runTest {
        val engine = StateEngineSession()
        val terminal = MjpegEngineState(Phase.Stopped, stopReason = ScreenCaptureStopReason.Requested)
        var handoffFinished = false
        val inputs = MjpegCaptureSessionInputs(guardRelease = {
            if (!handoffFinished) {
                handoffFinished = true
                // A public owner Stop may close registration after creation transfers projection ownership.
                engine.publish(terminal)
            }
        })
        val session = inputs.createSession(backgroundScope, engine.factory(inputs))
        try {
            session.start()
            runCurrent()

            assertTrue(withTimeout(5.seconds) { session.awaitCleanup() })
            assertCaptureState(session, Status.Failed, streaming = false)
            assertEquals("Engine.registration", session.state.value.captureFailure?.stage)
            assertIs<IllegalStateException>(session.state.value.captureFailure?.cause)
            assertFalse(engine.startEntered.isCompleted)
            assertNull(engine.initialParameters)
            assertTrue(engine.stopEntered.isCompleted)
            assertEquals(terminal, engine.currentState)
            assertNull(session.state.value.cleanupFailure)
            assertEquals(listOf(inputs.grant), inputs.projectionGrants)
            assertEquals(listOf("enterForeground", "leaveForeground"), inputs.foregroundEvents)
            assertEquals(listOf(session.id, session.id), inputs.projectionCreationFinishes)
            assertTrue(inputs.savedConsents.isEmpty())
        } finally {
            releaseGatesAndAwaitCleanup(session, engine)
        }
    }

    // Cases: MJPEG-CAP-04, MJPEG-CAP-09
    @Test
    fun startupThrowableRemainsCaptureFailureAfterSuccessfulCleanup() = runTest {
        val startFailure = IllegalArgumentException("Startup boundary failed")
        val inputs = MjpegCaptureSessionInputs()
        val engine = StateEngineSession(holdStop = true, startFailure = startFailure)
        val session = inputs.createSession(backgroundScope, engine.factory(inputs))
        try {
            session.start()
            runCurrent()
            assertTrue(engine.startEntered.isCompleted)
            assertTrue(engine.stopEntered.isCompleted)
            assertCaptureState(session, Status.Failed, streaming = false)
            val retainedFailure = checkNotNull(session.state.value.captureFailure)
            assertEquals("Engine.start", retainedFailure.stage)
            // Coroutine stack recovery may copy the throwable while preserving its original cause.
            assertTrue(
                generateSequence(retainedFailure.cause) { it.cause }.any { it === startFailure },
                "Original startup failure must remain in the cause chain",
            )
            assertNull(session.state.value.cleanupSucceeded)

            engine.releaseStop()
            runCurrent()
            assertTrue(withTimeout(5.seconds) { session.awaitCleanup() })
            assertSame(retainedFailure, session.state.value.captureFailure)
            assertNull(session.state.value.cleanupFailure)
            assertCaptureState(session, Status.Failed, streaming = false)
        } finally {
            releaseGatesAndAwaitCleanup(session, engine)
        }
    }

    // Cases: MJPEG-CAP-02, MJPEG-CAP-07
    @Test
    fun normalEngineStopEndsPendingOrConfirmedStartupWithoutCaptureFailure() = runTest {
        for (confirmStartup in listOf(false, true)) {
            for (reason in ScreenCaptureStopReason.entries) {
                val inputs = MjpegCaptureSessionInputs()
                val engine = StateEngineSession(holdStop = true)
                val session = inputs.createSession(backgroundScope, engine.factory(inputs))
                try {
                    session.start()
                    runCurrent()
                    engine.publish(MjpegEngineState(Phase.Active))
                    if (confirmStartup) engine.completeStart()
                    runCurrent()
                    assertCaptureState(session, Status.Active, streaming = confirmStartup)

                    engine.publish(MjpegEngineState(Phase.Stopped, stopReason = reason))
                    runCurrent()
                    assertTrue(engine.stopEntered.isCompleted)
                    assertCaptureState(session, Status.Stopping, streaming = false)
                    assertNull(session.state.value.captureFailure)
                    assertNull(session.state.value.cleanupSucceeded)

                    engine.releaseStop()
                    runCurrent()
                    assertTrue(withTimeout(5.seconds) { session.awaitCleanup() })
                    assertCaptureState(session, Status.Stopped, streaming = false)
                    assertNull(session.state.value.captureFailure)
                    assertNull(session.state.value.cleanupFailure)
                } finally {
                    releaseGatesAndAwaitCleanup(session, engine)
                }
            }
        }
    }

    // Cases: MJPEG-CAP-07, MJPEG-CAP-09
    @Test
    fun engineFailureEndsPendingOrConfirmedStartupAndOutranksSuccessfulCleanup() = runTest {
        for (confirmStartup in listOf(false, true)) {
            val inputs = MjpegCaptureSessionInputs()
            val engine = StateEngineSession(holdStop = true)
            val session = inputs.createSession(backgroundScope, engine.factory(inputs))
            try {
                session.start()
                runCurrent()
                engine.publish(MjpegEngineState(Phase.Active))
                if (confirmStartup) engine.completeStart()
                runCurrent()

                engine.publish(MjpegEngineState(Phase.Failed, problem = ScreenCaptureProblem.InternalFailure))
                runCurrent()
                assertTrue(engine.stopEntered.isCompleted)
                assertCaptureState(session, Status.Failed, streaming = false)
                val retainedFailure = checkNotNull(session.state.value.captureFailure)
                assertEquals("Engine.state", retainedFailure.stage)
                assertIs<IllegalStateException>(retainedFailure.cause)
                assertNull(session.state.value.cleanupSucceeded)

                engine.releaseStop()
                runCurrent()
                assertTrue(withTimeout(5.seconds) { session.awaitCleanup() })
                assertSame(retainedFailure, session.state.value.captureFailure)
                assertNull(session.state.value.cleanupFailure)
                assertCaptureState(session, Status.Failed, streaming = false)
            } finally {
                releaseGatesAndAwaitCleanup(session, engine)
            }
        }
    }

    private fun assertCaptureState(
        session: MjpegCaptureSession,
        status: Status,
        streaming: Boolean,
        suspension: SuspensionProblem? = null,
    ) {
        val snapshot = session.state.value
        if (status != Status.Failed) {
            assertNull(snapshot.captureFailure, "Capture failed while expecting $status: ${snapshot.captureFailure}")
            assertNull(snapshot.cleanupFailure, "Cleanup failed while expecting $status: ${snapshot.cleanupFailure}")
        }
        assertEquals(status, snapshot.status)
        assertEquals(streaming, snapshot.isStreaming)
        assertEquals(suspension, snapshot.suspensionProblem)
    }

    private suspend fun TestScope.releaseGatesAndAwaitCleanup(session: MjpegCaptureSession, engine: StateEngineSession) {
        // Release all test gates before waiting for NonCancellable adapter cleanup or leaving the scope.
        session.requestStop(MjpegCaptureSession.StopReason.Shutdown)
        engine.releaseAll()
        runCurrent()
        withTimeout(5.seconds) { session.awaitCleanup() }
    }

    private class StateEngineSession(
        holdStop: Boolean = false,
        private val startFailure: Throwable? = null,
    ) : MjpegEngineSession {
        private val observedState = MutableStateFlow(MjpegEngineState(Phase.NotStarted))
        private val allowStartToReturn = CompletableDeferred<Unit>()
        private val allowStopToReturn = CompletableDeferred<Unit>().apply { if (!holdStop) complete(Unit) }
        private var updateAdmissionOpen = false
        private var admissionClosed = false

        val startEntered: CompletableDeferred<Unit> = CompletableDeferred()
        val stopEntered: CompletableDeferred<Unit> = CompletableDeferred()
        val rejectedUpdate: CompletableDeferred<ScreenCaptureParameters> = CompletableDeferred()
        var initialParameters: ScreenCaptureParameters? = null
            private set
        var acceptedParameters: ScreenCaptureParameters? = null
            private set
        val submittedParameters: MutableList<ScreenCaptureParameters> = mutableListOf()
        val submittedJpegOptions: MutableList<JpegOptions> = mutableListOf()
        var jpegOptionsAtStart: JpegOptions? = null
            private set
        var backendMode: JpegBackendMode? = null
            private set

        override val currentState: MjpegEngineState
            get() = observedState.value
        override val states: Flow<MjpegEngineState> = observedState

        // A real Engine's initial zero snapshot; these state histories make no statistics assertions.
        override val captureStats: kotlinx.coroutines.flow.StateFlow<ScreenCaptureStats> = MutableStateFlow(initialEngineStatistics())
        override val jpegStats = MutableStateFlow(io.screenstream.capture.jpeg.JpegEncoder().stats.value)

        fun factory(inputs: MjpegCaptureSessionInputs): MjpegEngineFactory = MjpegEngineFactory { context, projection, backendMode ->
            assertSame(inputs.context, context)
            assertSame(inputs.projection, projection)
            this.backendMode = backendMode
            this
        }

        override suspend fun start(parameters: ScreenCaptureParameters) {
            initialParameters = parameters
            acceptedParameters = parameters
            jpegOptionsAtStart = submittedJpegOptions.lastOrNull()
            startEntered.complete(Unit)
            startFailure?.let { throw it }
            try {
                allowStartToReturn.await()
            } catch (cause: CancellationException) {
                closeAdmission()
                throw cause
            }
            check(observedState.value.phase == Phase.Active) { "Successful startup requires a usable Active observation" }
        }

        override fun updateParameters(parameters: ScreenCaptureParameters) {
            if (!updateAdmissionOpen) {
                rejectedUpdate.complete(parameters)
                throw IllegalStateException("Parameter admission is closed")
            }
            submittedParameters += parameters
            acceptedParameters = parameters
        }

        override fun updateJpegOptions(options: JpegOptions) {
            if (!admissionClosed) submittedJpegOptions += options
        }

        override fun registerFrameConsumer(consumer: (MjpegBorrowedJpeg) -> Unit): MjpegFrameRegistration {
            check(observedState.value.phase != Phase.Stopped && observedState.value.phase != Phase.Failed) {
                "Terminal capture cannot register a frame consumer"
            }
            return MjpegFrameRegistration {}
        }

        override suspend fun stop() {
            closeAdmission()
            stopEntered.complete(Unit)
            allowStopToReturn.await()
            if (observedState.value.phase != Phase.Stopped && observedState.value.phase != Phase.Failed) {
                observedState.value = MjpegEngineState(Phase.Stopped, stopReason = ScreenCaptureStopReason.Requested)
            }
        }

        fun publish(snapshot: MjpegEngineState) {
            check(observedState.value.phase != Phase.Stopped && observedState.value.phase != Phase.Failed) { "Terminal observations are frozen" }
            when (snapshot.phase) {
                Phase.Active -> if (!admissionClosed) updateAdmissionOpen = true
                Phase.Stopped, Phase.Failed -> closeAdmission()
                else -> Unit
            }
            observedState.value = snapshot
        }

        fun closeAdmission() {
            admissionClosed = true
            updateAdmissionOpen = false
        }

        fun completeStart() {
            allowStartToReturn.complete(Unit)
        }

        fun releaseStop() {
            allowStopToReturn.complete(Unit)
        }

        fun releaseAll() {
            allowStartToReturn.complete(Unit)
            allowStopToReturn.complete(Unit)
        }
    }
}
