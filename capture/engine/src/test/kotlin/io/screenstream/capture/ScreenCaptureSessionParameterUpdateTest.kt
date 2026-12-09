package io.screenstream.capture

import android.os.Build
import io.mockk.every
import io.mockk.mockk
import io.screenstream.capture.encoder.CaptureInputChange
import io.screenstream.capture.encoder.CaptureRevision
import io.screenstream.capture.encoder.EncoderInputEvents
import io.screenstream.capture.encoder.EncoderSession
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.testutil.RecordingRgbaEncoderSession
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.CapturePlatformFixture
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.assertFixtureRgba
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.drainAcceptedSessionWork
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.driveControlAndCaptureUntil
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.requestStopAndDrainSession
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.startActiveSession
import io.screenstream.capture.testutil.SessionHarness
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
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
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
internal class ScreenCaptureSessionParameterUpdateTest {
    // Verification: API-01
    // Verification: API-04
    // Verification: UPD-01
    @Test
    @Config(sdk = [Build.VERSION_CODES.S_V2])
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun stopAtUpdatePostRetainsAcceptedDesireAndRejectsALaterRequest() = runTest {
        val platform = CapturePlatformFixture()
        val initialParameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        val firstUpdate = initialParameters.copy(outputSize = OutputSize.ScaleFactor(0.75))
        val latestUpdate = initialParameters.copy(outputSize = OutputSize.ScaleFactor(0.5))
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

            val initialChanges = encoder.inputChanges
            val initialPreparations = encoder.preparations
            var stopRequestedAtControlPost = false
            try {
                // Both requests are accepted before the outward post can deliver the adopting turn.
                harness.runBeforeNextControlPost {
                    harness.session.updateParameters(latestUpdate)
                    harness.session.requestStop()
                    stopRequestedAtControlPost = true
                }

                harness.session.updateParameters(firstUpdate)

                check(stopRequestedAtControlPost) { "Stop was not requested at the outward Control post" }
                assertEquals(initialActive, harness.session.state.value)
                assertFailsWith<IllegalStateException> {
                    harness.session.updateParameters(latestUpdate.copy(outputSize = OutputSize.ScaleFactor(0.25)))
                }
                driveControlAndCaptureUntil(harness) { harness.session.state.value is ScreenCaptureState.Stopped }
                val stopped = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
                drainAcceptedSessionWork(harness)

                assertEquals(ScreenCaptureStopReason.Requested, stopped.reason)
                assertEquals(latestUpdate, stopped.requestedParameters)
                assertEquals(initialActive.outputInfo, stopped.lastOutputInfo)
                assertEquals(stopped, harness.session.state.value)
                assertEquals(initialChanges, encoder.inputChanges)
                assertEquals(initialPreparations, encoder.preparations)
                assertTrue(encoder.submissions.isEmpty())
                assertEquals(1, platform.projectionStopCount())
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
        val pausedPublications = CopyOnWriteArrayList<Pair<ScreenCaptureParameters, Int>>()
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
                        pausedPublications += state.requestedParameters to changes.count { it is CaptureInputChange.Paused }
                        when (state.requestedParameters) {
                            rotated -> harness.session.updateParameters(rotatedAndCapped)
                            rotatedAndCapped -> harness.session.updateParameters(initial)
                        }
                    }
                }

                harness.session.updateParameters(rotated)
                harness.driveUntil { changes.count { it is CaptureInputChange.Active } == 2 }
                drainAcceptedSessionWork(harness)

                assertEquals(listOf(rotated to 0, rotatedAndCapped to 1, initial to 2), pausedPublications.toList())
                val pauses = changes.filterIsInstance<CaptureInputChange.Paused>()
                assertEquals(
                    listOf(true to false, false to true, true to true),
                    pauses.map { it.imageContinuityLost to it.frameRateChanged },
                )
                val revisions = changes.filterIsInstance<CaptureInputChange.Active>().map { it.revision }
                assertEquals(2, revisions.size)
                assertEquals(initial, revisions.first().outputInfo.parameters)
                assertEquals(initial, revisions.last().outputInfo.parameters)
                assertEquals(revisions.last().outputInfo, assertIs<ScreenCaptureState.Active>(harness.session.state.value).outputInfo)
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
    fun dimensionChangePublishesPauseBeforeNotificationAndReconciliation() = runTest {
        val platform = CapturePlatformFixture()
        val initialParameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        val updatedParameters = initialParameters.copy(outputSize = OutputSize.ScaleFactor(0.5))
        val recorder = RecordingRgbaEncoderSession()
        val statesAtPause = CopyOnWriteArrayList<ScreenCaptureState>()
        val statesAtPreparation = CopyOnWriteArrayList<ScreenCaptureState>()
        lateinit var session: ScreenCaptureSession
        val encoder = object : EncoderSession by recorder {
            override fun onCaptureInputChanged(change: CaptureInputChange) {
                if (change is CaptureInputChange.Paused) statesAtPause += session.state.value
                recorder.onCaptureInputChanged(change)
            }

            override fun prepare(layout: Rgba8888Layout, events: EncoderInputEvents) {
                statesAtPreparation += session.state.value
                recorder.prepare(layout, events)
            }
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
            session = harness.session
            try {
                startActiveSession(harness, initialParameters)
                val initialActive = assertIs<ScreenCaptureState.Active>(session.state.value)
                drainAcceptedSessionWork(harness)
                statesAtPreparation.clear()

                val reconfiguring = ScreenCaptureState.Reconfiguring.create(
                    requestedParameters = updatedParameters,
                    lastOutputInfo = initialActive.outputInfo,
                    isCapturedContentVisible = initialActive.isCapturedContentVisible,
                )
                session.updateParameters(updatedParameters)
                harness.driveUntil {
                    (session.state.value as? ScreenCaptureState.Active)?.outputInfo?.parameters == updatedParameters
                }
                assertEquals(reconfiguring, statesAtPause.first())
                assertEquals(reconfiguring, statesAtPreparation.first())

                val current = assertIs<ScreenCaptureState.Active>(session.state.value)
                platform.deliverSourceFrame(rgbaSeed = 35)
                harness.driveUntil { recorder.submissions.isNotEmpty() }
                val fresh = recorder.submissions.single()
                assertEquals(current.outputInfo, fresh.revision.outputInfo)
                assertEquals(ImageSize.create(4, 3), fresh.revision.outputInfo.finalImageSize)
                assertFixtureRgba(fresh.copyPixels(), widthPx = 4, heightPx = 3, seed = 35)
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
                assertEquals(initial, original.revision.outputInfo.parameters)
                assertEquals(23.toByte(), original.copyPixels()[0])

                harness.session.updateParameters(updated)
                harness.driveUntil {
                    (harness.session.state.value as? ScreenCaptureState.Active)?.outputInfo?.parameters == updated
                }
                drainAcceptedSessionWork(harness)
                val current = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
                assertEquals(updated, current.requestedParameters)
                assertEquals(listOf(original), encoder.submissions)
                assertEquals(1, encoder.borrowed.size)

                platform.deliverSourceFrame(rgbaSeed = 91)
                harness.driveUntil { encoder.submissions.size == 2 }

                val fresh = encoder.submissions.last()
                assertEquals(current.outputInfo, fresh.revision.outputInfo)
                assertEquals(CaptureRevision.Status.Active, fresh.statusAtSubmit)
                assertEquals(CaptureRevision.Status.Obsolete, original.revision.status)
                assertEquals(ImageRect.create(4, 0, 8, 6), fresh.revision.outputInfo.appliedSourceRect)
                assertEquals(original.revision.outputInfo.appliedSourceRect, fresh.revision.outputInfo.appliedSourceRect)
                assertEquals(ImageSize.create(4, 6), fresh.revision.outputInfo.finalImageSize)
                assertEquals(91.toByte(), fresh.copyPixels()[0])
                assertEquals(23.toByte(), original.copyPixels()[0])
                assertEquals(initial, original.revision.outputInfo.parameters)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: SES-06
    // Verification: UPD-01
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun stopDuringReconfiguringPublicationSkipsSuccessorInputWork() = runTest {
        val platform = CapturePlatformFixture()
        val initial = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        val updated = initial.copy(outputSize = OutputSize.ScaleFactor(0.5))
        val encoder = RecordingRgbaEncoderSession()

        SessionHarness(
            bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
            metrics = CaptureMetrics(8, 6, 320),
            platformSdkInt = Build.VERSION_CODES.N,
            projection = platform.projection,
            projectionPlatform = platform.projectionPlatform,
            eglPlatform = platform.eglPlatform,
            glesPlatform = platform.glesPlatform,
            targetPlatform = platform.targetPlatform,
            encoderSessionOverride = encoder,
        ).use { harness ->
            val session = harness.session
            try {
                startActiveSession(harness, initial)
                drainAcceptedSessionWork(harness)
                val active = assertIs<ScreenCaptureState.Active>(session.state.value)
                val changes = encoder.inputChanges
                val preparations = encoder.preparations
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    session.state.collect { state ->
                        if (state is ScreenCaptureState.Reconfiguring) session.requestStop()
                    }
                }

                session.updateParameters(updated)
                platform.deliverSourceFrame(rgbaSeed = 45)
                harness.driveUntil { session.state.value is ScreenCaptureState.Stopped }
                drainAcceptedSessionWork(harness)

                val stopped = assertIs<ScreenCaptureState.Stopped>(session.state.value)
                assertEquals(ScreenCaptureStopReason.Requested, stopped.reason)
                assertEquals(updated, stopped.requestedParameters)
                assertEquals(active.outputInfo, stopped.lastOutputInfo)
                assertEquals(changes, encoder.inputChanges)
                assertEquals(preparations, encoder.preparations)
                assertTrue(encoder.borrowed.isEmpty())
                assertTrue(encoder.submissions.isEmpty())
                withTimeout(1.seconds) { session.stop() }
                assertEquals(1, platform.projectionStopCount())
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: API-03
    // Verification: SES-03
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun updateDuringFirstActivePublicationSettlesStartWithSuccessorOutput() = runTest {
        val platform = CapturePlatformFixture()
        val initial = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        val updated = initial.copy(outputSize = OutputSize.ScaleFactor(0.5))
        val initialPreparation = AtomicReference<EncoderInputEvents>()
        val encoder = RecordingRgbaEncoderSession(prepareInput = { _, events ->
            if (!initialPreparation.compareAndSet(null, events)) events.prepared()
        })

        SessionHarness(
            bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
            metrics = CaptureMetrics(8, 6, 320),
            platformSdkInt = Build.VERSION_CODES.N,
            projection = platform.projection,
            projectionPlatform = platform.projectionPlatform,
            eglPlatform = platform.eglPlatform,
            glesPlatform = platform.glesPlatform,
            targetPlatform = platform.targetPlatform,
            encoderSessionOverride = encoder,
        ).use { harness ->
            val session = harness.session
            val updateAdmitted = AtomicBoolean(false)
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                session.state.collect { state ->
                    if (state is ScreenCaptureState.Active && state.outputInfo.parameters == initial) {
                        session.updateParameters(updated)
                        updateAdmitted.set(true)
                    }
                }
            }
            val start = async(UnconfinedTestDispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
                session.start(initial)
            }
            try {
                // Give the initial configuration a source opportunity before its readiness is reported.
                harness.driveUntil { initialPreparation.get() != null }
                platform.deliverSourceFrame(rgbaSeed = 31)
                drainAcceptedSessionWork(harness)
                checkNotNull(initialPreparation.get()).prepared()
                harness.driveUntil { updateAdmitted.get() }
                assertEquals(initial, assertIs<ScreenCaptureState.Active>(session.state.value).outputInfo.parameters)
                assertFalse(start.isCompleted)
                assertEquals(0, encoder.borrowAttempts)

                // No new ingress drives convergence after the update admitted by the collector.
                harness.driveUntil { start.isCompleted }
                withTimeout(1.seconds) { start.await() }
                val current = assertIs<ScreenCaptureState.Active>(session.state.value)
                assertEquals(updated, current.outputInfo.parameters)

                platform.deliverSourceFrame(rgbaSeed = 67)
                harness.driveUntil { encoder.submissions.isNotEmpty() }
                val fresh = encoder.submissions.single()
                assertEquals(current.outputInfo, fresh.revision.outputInfo)
                assertFixtureRgba(fresh.copyPixels(), widthPx = 4, heightPx = 3, seed = 67)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }
}
