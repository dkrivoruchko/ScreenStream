package io.screenstream.capture

import android.os.Build
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.screenstream.capture.encoder.CaptureInputChange
import io.screenstream.capture.encoder.CaptureRevision
import io.screenstream.capture.encoder.EncoderInputEvents
import io.screenstream.capture.encoder.EncoderSession
import io.screenstream.capture.testutil.RecordingRgbaEncoderSession
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.CapturePlatformFixture
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.drainAcceptedSessionWork
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.driveControlAndCaptureUntil
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.requestStopAndDrainSession
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.startActiveSession
import io.screenstream.capture.testutil.SessionHarness
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
internal class ScreenCaptureSessionParameterUpdateTest {
    // Verification: API-04
    // Verification: UPD-01
    @Test
    @Config(sdk = [Build.VERSION_CODES.S_V2])
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun stopAtUpdatePostRetainsAcceptedDesireAndRejectsALaterRequest() = runTest {
        val platform = CapturePlatformFixture()
        val initialParameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        val updatedParameters = initialParameters.copy(outputSize = OutputSize.ScaleFactor(0.5))
        val encoder = RecordingRgbaEncoderSession()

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
            startActiveSession(harness, initialParameters)
            val initialActive = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            drainAcceptedSessionWork(harness)

            val stopRequestedAtControlPost = AtomicBoolean(false)
            try {
                // The request is durable by the outward post. Stop wins before the next Control turn can adopt it.
                harness.runBeforeNextControlPost {
                    check(stopRequestedAtControlPost.compareAndSet(false, true))
                    harness.session.requestStop()
                }

                harness.session.updateParameters(updatedParameters)

                assertTrue(stopRequestedAtControlPost.get(), "The terminal contender was not inserted at the outward Control post")
                assertEquals(initialActive, harness.session.state.value)
                assertFailsWith<IllegalStateException> {
                    harness.session.updateParameters(updatedParameters.copy(outputSize = OutputSize.ScaleFactor(0.25)))
                }
                driveControlAndCaptureUntil(harness) { harness.session.state.value is ScreenCaptureState.Stopped }
                val stopped = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
                drainAcceptedSessionWork(harness)

                assertSame(ScreenCaptureStopReason.Requested, stopped.reason)
                assertEquals(updatedParameters, stopped.requestedParameters)
                assertEquals(initialActive.outputInfo, stopped.lastOutputInfo)
                assertEquals(stopped, harness.session.state.value)
                assertEquals(1, encoder.inputChanges.filterIsInstance<CaptureInputChange.Active>().size)
                assertTrue(encoder.submissions.isEmpty())
                platform.verifyInitialProjectionBoundaries(widthPx = 8, heightPx = 6, densityDpi = 320)
                verify(exactly = 0) { platform.projectionPlatform.resize(any(), any(), any(), any()) }
                verify(exactly = 0) { platform.projectionPlatform.setSurface(any(), isNull(inverse = true)) }
                verify(exactly = 1) { platform.projectionPlatform.setSurface(any(), isNull()) }
                platform.verifyNoReplacementTargetWasCreated()
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: SES-06
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun inputPausesCompareAdoptedParametersEvenWhenPublicationAdmitsAnotherRequest() = runTest {
        val platform = CapturePlatformFixture()
        val initial = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        val rotated = initial.copy(rotation = Rotation.Degrees90)
        val rotatedAndCapped = rotated.copy(frameRate = FrameRate.MaxFps(35))
        val changes = CopyOnWriteArrayList<CaptureInputChange>()
        val encoder = mockk<EncoderSession>(relaxUnitFun = true)
        every { encoder.prepare(any(), any()) } answers {
            secondArg<EncoderInputEvents>().prepared()
        }
        every { encoder.onCaptureInputChanged(any()) } answers {
            changes += firstArg<CaptureInputChange>()
        }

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
                startActiveSession(harness, initial)
                harness.driveUntil { changes.singleOrNull() is CaptureInputChange.Active }
                drainAcceptedSessionWork(harness)

                // The non-suspending collector admits the next request while Control is publishing the
                // paused state, before the encoder notification for the adoption that produced it.
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    harness.session.state.collect { state ->
                        if (state !is ScreenCaptureState.Reconfiguring) return@collect
                        when (state.requestedParameters) {
                            rotated -> {
                                assertTrue(changes.none { it is CaptureInputChange.Paused })
                                harness.session.updateParameters(rotatedAndCapped)
                            }

                            rotatedAndCapped -> {
                                assertEquals(1, changes.count { it is CaptureInputChange.Paused })
                                harness.session.updateParameters(initial)
                            }
                        }
                    }
                }

                harness.session.updateParameters(rotated)
                harness.driveUntil { changes.count { it is CaptureInputChange.Active } == 2 }
                drainAcceptedSessionWork(harness)

                val pauses = changes.filterIsInstance<CaptureInputChange.Paused>()
                assertEquals(
                    listOf(true to false, false to true, true to true),
                    pauses.map { it.imageContinuityLost to it.frameRateChanged },
                )
                val revisions = changes.filterIsInstance<CaptureInputChange.Active>().map { it.revision }
                assertEquals(2, revisions.size)
                assertNotSame(revisions.first(), revisions.last())
                assertSame(initial, revisions.first().outputInfo.parameters)
                assertSame(initial, revisions.last().outputInfo.parameters)
                assertSame(revisions.last().outputInfo, assertIs<ScreenCaptureState.Active>(harness.session.state.value).outputInfo)
                assertEquals(CaptureRevision.Status.Obsolete, revisions.first().status)
                assertEquals(CaptureRevision.Status.Active, revisions.last().status)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: UPD-01
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun pacingUpdatePublishesReconfiguringBeforeWorkerDispatch() = runTest {
        val platform = CapturePlatformFixture()
        val initialParameters = ScreenCaptureParameters(
            outputSize = OutputSize.ScaleFactor(1.0),
        )
        val updatedParameters = initialParameters.copy(frameRate = FrameRate.MaxFps(35))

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
            try {
                startActiveSession(harness, initialParameters)
                val initialActive = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
                drainAcceptedSessionWork(harness)
                val priorSubmissions = harness.workerSubmissionStates().size

                harness.session.updateParameters(updatedParameters)
                check(harness.enterNextControlTask()) { "The admitted update did not schedule its Control turn" }

                val reconfiguring = ScreenCaptureState.Reconfiguring.create(
                    requestedParameters = updatedParameters,
                    lastOutputInfo = initialActive.outputInfo,
                    isCapturedContentVisible = initialActive.isCapturedContentVisible,
                )
                assertEquals(reconfiguring, harness.session.state.value)
                val firstOutgoingEffect = harness.workerSubmissionStates().drop(priorSubmissions).first()
                assertEquals(reconfiguring, firstOutgoingEffect)

                harness.driveUntil {
                    val state = harness.session.state.value
                    (state is ScreenCaptureState.Active) &&
                            (state.outputInfo.parameters === updatedParameters)
                }
                val appliedParameters = AtomicReference<ScreenCaptureParameters>()
                harness.observeDeliveredFrame { frame ->
                    appliedParameters.set(frame.outputInfo.parameters)
                }
                platform.deliverSourceFrame(rgbaSeed = 35)
                harness.driveUntil { appliedParameters.get() != null }
                assertSame(updatedParameters, appliedParameters.get())
                platform.verifyNoProjectionTopologyChanges()
                platform.verifyNoReplacementTargetWasCreated()
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: SES-03
    // Verification: SES-06
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun equivalentSourceRectUpdateRequiresFreshRgbaWithCurrentMetadata() = runTest {
        val initial = ScreenCaptureParameters(
            crop = CropInsetsPx(left = 4, top = 0, right = 0, bottom = 0),
            outputSize = OutputSize.TargetSize(4, 6, OutputSize.ContentMode.Stretch),
        )
        val updated = initial.copy(sourceRegion = SourceRegion.RightHalf, crop = CropInsetsPx.ZERO)
        val platform = CapturePlatformFixture()
        val encoder = RecordingRgbaEncoderSession()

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
                startActiveSession(harness, initial)
                platform.deliverSourceFrame(rgbaSeed = 23)
                harness.driveUntil { encoder.submissions.size == 1 }
                val original = encoder.submissions.single()
                assertSame(initial, original.revision.outputInfo.parameters)
                assertEquals(23.toByte(), original.copyPixels()[0])

                harness.session.updateParameters(updated)
                harness.driveUntil {
                    (harness.session.state.value as? ScreenCaptureState.Active)?.outputInfo?.parameters == updated
                }
                drainAcceptedSessionWork(harness)
                val current = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
                assertSame(updated, current.requestedParameters)
                assertEquals(listOf(original), encoder.submissions)
                assertEquals(1, encoder.borrowed.size)
                assertEquals(1, platform.sourceUpdateCount())

                platform.deliverSourceFrame(rgbaSeed = 91)
                harness.driveUntil { encoder.submissions.size == 2 }

                val fresh = encoder.submissions.last()
                assertSame(current.outputInfo, fresh.revision.outputInfo)
                assertEquals(CaptureRevision.Status.Active, fresh.statusAtSubmit)
                assertEquals(CaptureRevision.Status.Obsolete, original.revision.status)
                assertEquals(ImageRect.create(4, 0, 8, 6), fresh.revision.outputInfo.appliedSourceRect)
                assertEquals(original.revision.outputInfo.appliedSourceRect, fresh.revision.outputInfo.appliedSourceRect)
                assertEquals(ImageSize.create(4, 6), fresh.revision.outputInfo.finalImageSize)
                assertEquals(91.toByte(), fresh.copyPixels()[0])
                assertEquals(23.toByte(), original.copyPixels()[0])
                assertSame(initial, original.revision.outputInfo.parameters)
                assertEquals(2, platform.sourceUpdateCount())
                platform.verifyNoProjectionTopologyChanges()
                platform.verifyNoReplacementTargetWasCreated()
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }
}
