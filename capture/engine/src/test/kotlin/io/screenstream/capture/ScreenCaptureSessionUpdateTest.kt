package io.screenstream.capture

import android.os.Build
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.internal.capture.assertSyntheticRgba
import io.screenstream.capture.internal.session.PauseFlags
import io.screenstream.capture.internal.session.activeState
import io.screenstream.capture.internal.session.announcedRevision
import io.screenstream.capture.internal.session.croppedRightHalf
import io.screenstream.capture.internal.session.pauseFlags
import io.screenstream.capture.internal.session.startReadySession
import io.screenstream.capture.internal.session.withConfiguredSession
import io.screenstream.capture.sink.CaptureInputChange
import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.sink.RecordingRgbaSession
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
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
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.N])
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalCoroutinesApi::class)
internal class ScreenCaptureSessionUpdateTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    private val full = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
    private val half = full.copy(outputSize = OutputSize.ScaleFactor(0.5))

    @Test
    fun equivalentSourceRectChangesTheRevisionWithoutReplayingPixels() = runTest {
        val initial = croppedRightHalf()
        val updated = initial.copy(sourceRegion = SourceRegion.RightHalf, crop = CropInsetsPx.ZERO)
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        withConfiguredSession(platform, sink) {
            startReadySession(this, initial)
            platform.deliverSourceFrame(23)
            drainAcceptedWork()
            val original = sink.submissions.single()
            assertSame(initial, original.revision.outputInfo.parameters)
            assertSyntheticRgba(original.copyPixels(), 4, 6, 23)

            assertTrue(session.tryUpdate(updated))
            drainAcceptedWork()
            val current = activeState().outputInfo
            assertSame(updated, current.parameters)
            assertEquals(ImageRect.create(4, 0, 8, 6), current.appliedSourceRect)
            assertEquals(original.revision.outputInfo.appliedSourceRect, current.appliedSourceRect)
            assertEquals(ImageSize.create(4, 6), current.finalImageSize)
            assertFalse(original.revision.outputInfo.hasSameImageConfigurationAs(current))
            assertEquals(CaptureRevision.Status.Obsolete, original.revision.status)
            assertEquals(listOf(PauseFlags(imageContinuityLost = true, frameRateChanged = false)), sink.pauseFlags())
            // Full reconciliation alone must not replay the consumed source image.
            assertEquals(1, sink.borrowAttempts)
            assertEquals(1, sink.borrowed.size)
            assertEquals(listOf(original), sink.submissions)

            platform.deliverSourceFrame(91)
            drainAcceptedWork()
            assertEquals(2, sink.submissions.size)
            val fresh = sink.submissions.last()
            assertEquals(current, fresh.revision.outputInfo)
            assertSame(sink.announcedRevision(), fresh.revision)
            assertEquals(CaptureRevision.Status.Active, fresh.statusAtSubmit)
            assertSyntheticRgba(fresh.copyPixels(), 4, 6, 91)
            assertSyntheticRgba(original.copyPixels(), 4, 6, 23)
            assertSame(initial, original.revision.outputInfo.parameters)
        }
    }

    @Test
    fun onlyOneMatchingRetryIsAdmittedPerSuspensionAndAnUpdateCanSupersedeIt() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        val invalid = full.copy(crop = CropInsetsPx(8, 0, 0, 0))
        withConfiguredSession(platform, sink) {
            startReadySession(this, full)
            drainAcceptedWork()
            val history = activeState().outputInfo
            assertFalse(session.tryRetrySuspended(full))
            assertTrue(session.tryUpdate(invalid))
            drainAcceptedWork()
            val suspended = assertIs<ScreenCaptureState.Suspended>(session.state.value)
            assertEquals(ScreenCaptureProblem.InvalidRequest, suspended.problem)
            assertEquals(history, suspended.lastOutputInfo)
            assertSame(invalid, suspended.requestedParameters)
            val changes = sink.inputChanges
            assertTrue(session.tryUpdate(invalid.copy()))
            assertFalse(session.tryRetrySuspended(full))
            assertFalse(session.tryRetrySuspended(invalid.copy(frameRate = FrameRate.MaxFps(20))))
            drainAcceptedWork()
            assertEquals(changes, sink.inputChanges)
            assertEquals(suspended, session.state.value)

            val publications = mutableListOf<ScreenCaptureState>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { session.state.collect { publications += it } }
            val guard = invalid.copy()
            assertTrue(session.tryRetrySuspended(guard))
            assertFalse(session.tryRetrySuspended(guard))
            assertTrue(session.tryUpdate(guard))
            drainAcceptedWork()
            val retrying = ScreenCaptureState.Reconfiguring.create(invalid, history, null)
            assertEquals(listOf<ScreenCaptureState>(suspended, retrying, suspended), publications)
            assertSame(invalid, assertIs<ScreenCaptureState.Suspended>(session.state.value).requestedParameters)
            val pause = assertIs<CaptureInputChange.Paused>(sink.inputChanges[changes.size])
            assertFalse(pause.imageContinuityLost)
            assertFalse(pause.frameRateChanged)

            publications.clear()
            // The same guard is valid again, but a later update may supersede the retry before adoption.
            assertTrue(session.tryRetrySuspended(guard))
            assertTrue(session.tryUpdate(half))
            assertFalse(session.tryRetrySuspended(guard))
            drainAcceptedWork()
            assertSame(half, activeState().requestedParameters)
            assertEquals(listOf(half), publications.filterIsInstance<ScreenCaptureState.Reconfiguring>().map { it.requestedParameters })
            platform.deliverSourceFrame(73)
            drainAcceptedWork()
            val recovered = sink.submissions.single()
            assertSame(sink.announcedRevision(), recovered.revision)
            assertSame(half, recovered.revision.outputInfo.parameters)
            assertSyntheticRgba(recovered.copyPixels(), 4, 3, 73)
            session.requestStop()
            assertFalse(session.tryRetrySuspended(half))
            assertFalse(session.tryUpdate(full))
        }
    }
}
