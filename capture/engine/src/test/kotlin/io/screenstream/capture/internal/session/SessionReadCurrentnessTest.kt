package io.screenstream.capture.internal.session

import android.os.Build
import io.mockk.every
import io.screenstream.capture.CaptureGeometry
import io.screenstream.capture.FrameRate
import io.screenstream.capture.ImageSize
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureDiagnosticEvent
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.internal.capture.assertSyntheticRgba
import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.sink.Handback
import io.screenstream.capture.sink.InputFailure
import io.screenstream.capture.sink.RecordingRgbaSession
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.nanoseconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
@LooperMode(LooperMode.Mode.PAUSED)
internal class SessionReadCurrentnessTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    fun outputUpdateDuringReadDiscardsTheFillAndPreservesCadence() = runTest {
        val platform = CapturePlatformFixture()
        val initial = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0), frameRate = FrameRate.MaxFps(10))
        val smaller = initial.copy(outputSize = OutputSize.ScaleFactor(0.5))
        var discardedBytes: ByteArray? = null
        val sink = RecordingRgbaSession(discardInput = { loan ->
            discardedBytes = loan.copyDiscardedPixels()
            Handback.Done
        })
        withFrameSession(platform, sink, initial, SessionHarness.DelayedControlOutcome.Accept) { harness ->
            val session = harness.session
            val first = assertIs<ScreenCaptureState.Active>(session.state.value)
            val revision = sink.announcedRevision()
            harness.clock.setDefaultNanos(1_000_000_000L)
            platform.deliverSourceFrame(31)
            check(harness.enterNextControlTask())
            val oldLoan = sink.borrowed.single()
            harness.clock.setDefaultNanos(1_010_000_000L)
            platform.runOnceDuringNextReadback {
                assertTrue(session.tryUpdate(smaller))
                assertEquals(first, session.state.value)
                assertEquals(CaptureRevision.Status.Obsolete, revision.status)
                assertTrue(sink.discarded.isEmpty())
                harness.clock.setDefaultNanos(1_010_000_123L)
            }
            check(harness.enterNextCaptureTask())
            assertTrue(sink.submissions.isEmpty())
            assertTrue(sink.discarded.isEmpty())
            harness.drainAcceptedWork()
            assertSame(oldLoan, sink.discarded.single())
            assertSyntheticRgba(checkNotNull(discardedBytes), 8, 6, 31)
            assertTrue(sink.submissions.isEmpty())
            val active = assertIs<ScreenCaptureState.Active>(session.state.value)
            assertSame(smaller, active.requestedParameters)
            assertEquals(CaptureGeometry.create(8, 6, 320), active.outputInfo.captureGeometry)
            assertEquals(ImageSize.create(4, 3), active.outputInfo.finalImageSize)
            assertEquals(ScreenCaptureStats.create(1L, 123.nanoseconds, 1L, 0L), session.stats.value)

            harness.clock.setDefaultNanos(1_099_999_999L)
            platform.deliverSourceFrame(89)
            harness.drainAcceptedWork()
            assertEquals(listOf(oldLoan), sink.borrowed)
            harness.clock.setDefaultNanos(1_100_000_000L)
            check(harness.enterNextDelayedControlTask())
            harness.drainAcceptedWork()
            val successor = sink.submissions.single()
            assertSame(sink.announcedRevision(), successor.revision)
            assertEquals(CaptureRevision.Status.Active, successor.statusAtSubmit)
            assertEquals(active.outputInfo, successor.revision.outputInfo)
            assertEquals(1_100_000_000L, successor.readGrantTimeNs)
            assertSyntheticRgba(successor.copyPixels(), 4, 3, 89)
            assertEquals(listOf(oldLoan, successor.loan), sink.borrowed)
            assertSame(oldLoan, sink.discarded.single())
            session.requestStop()
            assertIs<ScreenCaptureState.Stopped>(harness.drainAndAwaitShutdown())
            assertEquals(ScreenCaptureStats.create(2L, 62.nanoseconds, 1L, 0L), session.stats.value)
        }
    }

    @Test
    fun rateChangeDuringReadDiscardsTheFillAndWaitsForAnotherSourceSignal() = runTest {
        val platform = CapturePlatformFixture()
        val updated = FULL_SIZE_PARAMETERS.copy(frameRate = FrameRate.MaxFps(10))
        val sink = RecordingRgbaSession(discardInput = { loan ->
            assertSyntheticRgba(loan.copyDiscardedPixels(), 8, 6, seed = 31)
            Handback.Done
        })
        withFrameSession(platform, sink, FULL_SIZE_PARAMETERS) { harness ->
            val session = harness.session
            val original = sink.announcedRevision()
            harness.clock.setDefaultNanos(1_000_000_000L)
            platform.runOnceDuringNextReadback {
                assertTrue(session.tryUpdate(updated))
                assertEquals(CaptureRevision.Status.Obsolete, original.status)
            }
            platform.deliverSourceFrame(31)
            harness.drainAcceptedWork()
            val discarded = sink.borrowed.single()
            assertSame(discarded, sink.discarded.single())
            val active = assertIs<ScreenCaptureState.Active>(session.state.value)
            assertEquals(updated, active.requestedParameters)
            val current = sink.announcedRevision()
            assertEquals(CaptureRevision.Status.Active, current.status)

            // The new rate allows a grant and the lender is ready, but the stale fill consumed the only signal.
            harness.clock.setDefaultNanos(1_200_000_000L)
            sink.preparations.last().inputAvailable()
            harness.drainAcceptedWork()
            assertSame(discarded, sink.borrowed.single())
            assertTrue(sink.submissions.isEmpty())

            platform.deliverSourceFrame(89)
            harness.drainAcceptedWork()
            val fresh = sink.submissions.single()
            assertSame(current, fresh.revision)
            assertSubmittedRgba(fresh, active.outputInfo, seed = 89)
            assertEquals(listOf(discarded, fresh.loan), sink.borrowed)
            assertSame(discarded, sink.discarded.single())
            session.requestStop()
            assertIs<ScreenCaptureState.Stopped>(harness.drainAndAwaitShutdown())
            assertEquals(ScreenCaptureStats.create(2L, 0.nanoseconds, 1L, 0L), session.stats.value)
        }
    }

    @Test
    fun resizeReportedDuringReadAllowsSubmissionBeforeAdoption() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        withFrameSession(platform, sink) { harness ->
            val original = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            val revision = sink.announcedRevision()
            harness.clock.setDefaultNanos(1_000_000_000L)
            platform.runOnceDuringNextReadback {
                platform.deliverCapturedContentResize(6, 4)
                assertEquals(CaptureRevision.Status.Active, revision.status)
                harness.clock.setDefaultNanos(1_000_000_123L)
            }
            platform.deliverSourceFrame(31)
            check(harness.enterNextControlTask())
            check(harness.enterNextCaptureTask())
            // Both the resize and read result now await the same Control turn.
            assertEquals(CaptureRevision.Status.Active, revision.status)
            assertTrue(sink.submissions.isEmpty())
            harness.drainAcceptedWork()
            val first = sink.submissions.single()
            assertSame(sink.borrowed.single(), first.loan)
            assertSame(revision, first.revision)
            assertEquals(CaptureRevision.Status.Active, first.statusAtSubmit)
            assertEquals(original.outputInfo, first.revision.outputInfo)
            assertSyntheticRgba(first.copyPixels(), 8, 6, 31)
            assertEquals(CaptureRevision.Status.Obsolete, revision.status)
            assertTrue(sink.discarded.isEmpty())
            assertEquals(ScreenCaptureStats.create(1L, 123.nanoseconds, 0L, 0L), harness.session.stats.value)
            assertResizedSuccessor(harness, platform, sink)
            assertTrue(sink.discarded.isEmpty())
            assertEquals(ScreenCaptureStats.create(2L, 62.nanoseconds, 0L, 0L), harness.session.stats.value)
        }
    }

    @Test
    fun resizeAdoptedDuringReadDiscardsTheStaleFillBeforeReplacement() = runTest {
        exerciseAdoptedResize(failHandbacks = false)
    }

    @Test
    fun failedStaleDiscardAllowsRecoveryButThrowingSubmitPreventsClose() = runTest {
        exerciseAdoptedResize(failHandbacks = true)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun TestScope.exerciseAdoptedResize(failHandbacks: Boolean) {
        val platform = CapturePlatformFixture()
        val submitFailure = IllegalStateException("Sink failed during handback")
        var failNextSubmit = false
        var discardedBytes: ByteArray? = null
        val sink = RecordingRgbaSession(
            discardInput = { loan ->
                discardedBytes = loan.copyDiscardedPixels()
                if (failHandbacks) InputFailure(ScreenCaptureProblem.ResourceExhausted, IllegalStateException("Discard failed"))
                else Handback.Done
            },
            submitInput = {
                if (failNextSubmit) throw submitFailure
                Handback.Done
            },
        )
        withFrameSession(platform, sink) { harness ->
            val session = harness.session
            val revision = sink.announcedRevision()
            val originalTarget = platform.attachedTarget()
            harness.clock.setDefaultNanos(1_000_000_000L)
            platform.deliverSourceFrame(31)
            check(harness.enterNextControlTask())
            val oldLoan = sink.borrowed.single()
            val resized = AtomicBoolean()
            val offered = AtomicBoolean()
            every { platform.projectionPlatform.resize(refEq(platform.virtualDisplay), any(), any(), any()) } answers {
                resized.set(true)
            }
            harness.clock.setDefaultNanos(1_100_000_000L)
            platform.runOnceDuringNextReadback { view ->
                assertEquals(8 * 6 * 4, view.capacity())
                platform.deliverCapturedContentResize(6, 4)
                assertEquals(CaptureRevision.Status.Active, revision.status)
                check(harness.enterNextControlTask())
                assertEquals(CaptureRevision.Status.Obsolete, revision.status)
                assertIs<ScreenCaptureState.Reconfiguring>(session.state.value)
                assertEquals(listOf(oldLoan), sink.borrowed)
                assertTrue(sink.discarded.isEmpty())
                assertTrue(sink.submissions.isEmpty())
                assertEquals(1, sink.preparedLayouts.size)
                harness.clock.setDefaultNanos(1_100_000_123L)
            }
            platform.probeSurfaceOffers(offered).use { check(harness.enterNextCaptureTask()) }
            assertFalse(resized.get())
            assertFalse(offered.get())
            assertSame(originalTarget.first, platform.attachedTarget().first)
            assertSame(originalTarget.second, platform.attachedTarget().second)
            harness.drainAcceptedWork()
            val discardFailures = if (failHandbacks) 1L else 0L
            assertEquals(ScreenCaptureStats.create(1L, 123.nanoseconds, 1L, discardFailures), session.stats.value)
            assertSame(oldLoan, sink.discarded.single())
            assertSyntheticRgba(checkNotNull(discardedBytes), 8, 6, 31)
            assertEquals(listOf(oldLoan), sink.borrowed)
            assertTrue(sink.submissions.isEmpty())
            assertResizedSuccessor(harness, platform, sink)
            val successor = sink.submissions.single()
            assertSame(oldLoan, sink.discarded.single())
            assertEquals(listOf(oldLoan, successor.loan), sink.borrowed)
            assertEquals(ScreenCaptureStats.create(2L, 62.nanoseconds, 1L, discardFailures), session.stats.value)

            if (failHandbacks) {
                val diagnostics = CopyOnWriteArrayList<ScreenCaptureDiagnosticEvent>()
                val observer = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    session.diagnosticEvents.collect { diagnostics += it }
                }
                try {
                    harness.clock.setDefaultNanos(3_100_000_123L)
                    failNextSubmit = true
                    platform.deliverSourceFrame(97)
                    val failed = assertIs<ScreenCaptureState.Failed>(harness.drainAndAwaitShutdown())
                    val unresolved = sink.submissions.drop(1).single()
                    assertSame(oldLoan, sink.discarded.single())
                    assertEquals(listOf(oldLoan, successor.loan, unresolved.loan), sink.borrowed)
                    assertSyntheticRgba(unresolved.copyPixels(), 6, 4, 97)
                    assertEquals(ScreenCaptureProblem.InternalFailure, failed.problem)
                    assertEquals(successor.revision.outputInfo, failed.lastOutputInfo)
                    assertEquals(ScreenCaptureStats.create(3L, 41.nanoseconds, 1L, 2L), session.stats.value)
                    assertEquals(0, sink.closeRequestCount)
                    assertTrue(diagnostics.any { it.cause === submitFailure })
                } finally {
                    observer.cancel()
                }
            }
        }
    }

    private fun assertResizedSuccessor(harness: SessionHarness, platform: CapturePlatformFixture, sink: RecordingRgbaSession) {
        platform.verifyAuthoritativeResizeBoundaries(widthPx = 6, heightPx = 4, densityDpi = 320)
        val current = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
        assertEquals(CaptureGeometry.create(6, 4, 320), current.outputInfo.captureGeometry)
        assertEquals(ImageSize.create(6, 4), current.outputInfo.finalImageSize)
        assertEquals(6, sink.preparedLayouts.last().widthPx)
        assertEquals(4, sink.preparedLayouts.last().heightPx)
        val oldFrames = sink.submissions.size
        harness.clock.setDefaultNanos(2_100_000_123L)
        platform.deliverSourceFrame(89)
        harness.drainAcceptedWork()
        val fresh = sink.submissions.drop(oldFrames).single()
        assertSame(sink.announcedRevision(), fresh.revision)
        assertEquals(current.outputInfo, fresh.revision.outputInfo)
        assertEquals(CaptureRevision.Status.Active, fresh.statusAtSubmit)
        assertSame(sink.borrowed.last(), fresh.loan)
        assertSyntheticRgba(fresh.copyPixels(), 6, 4, 89)
    }
}
