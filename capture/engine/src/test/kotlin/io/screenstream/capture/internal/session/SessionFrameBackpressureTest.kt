package io.screenstream.capture.internal.session

import android.os.Build
import io.screenstream.capture.FrameRate
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.internal.capture.assertSyntheticRgba
import io.screenstream.capture.sink.BorrowResult
import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.sink.Handback
import io.screenstream.capture.sink.RecordingRgbaSession
import io.screenstream.capture.sink.RgbaPreparation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.TIRAMISU])
@LooperMode(LooperMode.Mode.PAUSED)
internal class SessionFrameBackpressureTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    private val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))

    @Test
    fun deferredFrameBlocksNewLoansUntilCompletionReleasesTheLatestSource() = runTest {
        val platform = CapturePlatformFixture()
        var firstSubmission = true
        val sink = RecordingRgbaSession(submitInput = { submission ->
            // Subsequent frames report synchronously, before returning Deferred.
            if (firstSubmission) firstSubmission = false else submission.frame.complete()
            Handback.Deferred
        })
        withFrameSession(platform, sink, parameters) { harness ->
            val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            harness.clock.setDefaultNanos(1_000_000_000L)
            platform.deliverSourceFrame(17)
            check(harness.enterNextControlTask())
            harness.clock.setDefaultNanos(1_200_000_000L)
            check(harness.enterNextCaptureTask())
            // Run the next listener turn on Capture before Control selects the returned read.
            platform.deliverSourceFrame(31)
            harness.clock.setDefaultNanos(1_400_000_000L)
            // Only the first submission needs completion, even if the drain produces an unexpected second one.
            val firstRevision = AutoCloseable { sink.submissions.firstOrNull()?.frame?.complete() }.use {
                harness.drainAcceptedWork()
                val first = sink.submissions.single()
                assertSame(sink.borrowed.single(), first.loan)
                assertEquals(active.outputInfo, first.revision.outputInfo)
                assertEquals(1_000_000_000L, first.readGrantTimeNs)
                assertSyntheticRgba(first.copyPixels(), 8, 6, 17)
                platform.deliverSourceFrame(41)
                // Later source signals coalesce with 31. Wake Control while the frame is still deferred.
                sink.preparations.single().inputAvailable()
                harness.drainAcceptedWork()
                platform.deliverSourceFrame(67)
                harness.drainAcceptedWork()
                assertEquals(listOf(first.loan), sink.borrowed)
                assertSame(first.loan, sink.submissions.single().loan)
                first.revision
            }
            harness.drainAcceptedWork()
            val second = sink.submissions.drop(1).single()
            assertEquals(1_400_000_000L, second.readGrantTimeNs)
            assertSame(firstRevision, second.revision)
            assertSame(sink.borrowed.last(), second.loan)
            assertSyntheticRgba(second.copyPixels(), 8, 6, 67)

            platform.deliverSourceFrame(93)
            harness.drainAcceptedWork()
            assertSyntheticRgba(sink.submissions.drop(2).single().copyPixels(), 8, 6, 93)
            assertEquals(sink.borrowed, sink.submissions.map { it.loan })
            assertTrue(sink.discarded.isEmpty())
            assertEquals(active, harness.session.state.value)
        }
    }

    @Test
    fun busyRetainsTheGrantOpportunityUntilTheCurrentPreparationSignals() = runTest {
        val platform = CapturePlatformFixture()
        var available = false
        lateinit var clock: SessionHarness.ScriptedClock
        val attempts = mutableListOf<RgbaPreparation>()
        val sink = RecordingRgbaSession(borrowInput = { input, lend ->
            attempts += input
            if (available) {
                clock.setDefaultNanos(30_000_000L)
                lend()
            } else BorrowResult.Busy
        })
        withFrameSession(platform, sink, parameters) { harness ->
            val displaced = sink.preparations.single()
            val updated = parameters.copy(
                outputSize = OutputSize.TargetSize(4, 4, OutputSize.ContentMode.Stretch),
                frameRate = FrameRate.MaxFps(10),
            )
            assertTrue(harness.session.tryUpdate(updated))
            harness.drainAcceptedWork()
            val current = sink.preparations.drop(1).single()
            assertNotSame(displaced, current)
            val revision = sink.announcedRevision()
            clock = harness.clock
            clock.setDefaultNanos(10_000_000L)
            platform.deliverSourceFrame(59)
            harness.drainAcceptedWork()
            assertSame(current, attempts.single())
            assertTrue(sink.borrowed.isEmpty())

            available = true
            displaced.inputAvailable()
            harness.drainAcceptedWork()
            assertSame(current, attempts.single())
            assertTrue(sink.borrowed.isEmpty())
            assertTrue(sink.submissions.isEmpty())

            // Busy charged no interval. The clock advances again inside the successful lender.
            clock.setDefaultNanos(20_000_000L)
            current.inputAvailable()
            harness.drainAcceptedWork()
            val submitted = sink.submissions.single()
            assertSame(current, attempts.drop(1).single())
            assertEquals(20_000_000L, submitted.readGrantTimeNs)
            assertSame(sink.borrowed.single(), submitted.loan)
            assertSame(revision, submitted.revision)
            assertSyntheticRgba(submitted.copyPixels(), 4, 4, 59)
            harness.session.requestStop()
            assertIs<ScreenCaptureState.Stopped>(harness.drainAndAwaitShutdown())
            assertEquals(ScreenCaptureStats.create(1L, Duration.ZERO, 0L, 0L), harness.session.stats.value)
        }
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun supersededApplyAndPreparationCannotActivateOrBorrow() = runTest {
        val platform = CapturePlatformFixture()
        fun request(width: Int, height: Int) =
            parameters.copy(outputSize = OutputSize.TargetSize(width, height, OutputSize.ContentMode.Stretch))

        val first = request(6, 5)
        val second = request(4, 3)
        val newest = request(3, 2)
        val pending = HeldPreparation()
        val sink = RecordingRgbaSession(prepareInput = { input, lend ->
            when (input.layout.widthPx) {
                4, 3 -> pending.hold(input, lend)
                else -> input.ready(lend)
            }
        })
        withFrameSession(platform, sink, parameters) { harness ->
            val session = harness.session
            val states = mutableListOf<ScreenCaptureState.Active>()
            val observer = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                session.state.collect { if (it is ScreenCaptureState.Active) states += it }
            }
            try {
                assertTrue(session.tryUpdate(first))
                check(harness.enterNextControlTask())
                val firstApply = checkNotNull(harness.claimNextCaptureTask())
                try {
                    platform.deliverSourceFrame(41)
                    assertTrue(session.tryUpdate(second))
                    harness.drainAcceptedWork()
                    assertTrue(sink.borrowed.isEmpty())
                } finally {
                    firstApply.run()
                }
                harness.drainAcceptedWork()
                assertEquals(4, sink.preparedLayouts.last().widthPx)
                assertIs<ScreenCaptureState.Reconfiguring>(session.state.value)
                platform.deliverSourceFrame(59)
                harness.drainAcceptedWork()
                val preparationsBeforeUpdate = sink.preparations.size
                assertTrue(session.tryUpdate(newest))
                harness.drainAcceptedWork()
                assertEquals(newest, assertIs<ScreenCaptureState.Reconfiguring>(session.state.value).requestedParameters)
                assertEquals(preparationsBeforeUpdate, sink.preparations.size)

                pending.ready()
                harness.drainAcceptedWork()
                val replacement = sink.preparedLayouts.drop(preparationsBeforeUpdate).single()
                assertEquals(3, replacement.widthPx)
                assertEquals(2, replacement.heightPx)
                assertIs<ScreenCaptureState.Reconfiguring>(session.state.value)
                platform.deliverSourceFrame(73)
                harness.drainAcceptedWork()
                assertEquals(listOf(parameters), states.map { it.requestedParameters })
                assertTrue(sink.borrowed.isEmpty())
                pending.ready()
                harness.drainAcceptedWork()
                assertEquals(listOf(parameters, newest), states.map { it.requestedParameters })
                val frame = sink.submissions.single()
                assertSame(newest, frame.revision.outputInfo.parameters)
                assertEquals(states.last().outputInfo, frame.revision.outputInfo)
                assertSame(sink.borrowed.single(), frame.loan)
                assertSyntheticRgba(frame.copyPixels(), 3, 2, 73)
            } finally {
                observer.cancel()
                pending.releaseIfHeld()
            }
        }
    }

    @Test
    fun deferredFrameBlocksTargetReplacementUntilCompletion() = runTest {
        val platform = CapturePlatformFixture()
        val smaller = parameters.copy(outputSize = OutputSize.ScaleFactor(0.5))
        val sink = RecordingRgbaSession(submitInput = { frame ->
            if (frame.revision.outputInfo.parameters == parameters) Handback.Deferred else Handback.Done
        })
        withFrameSession(platform, sink, parameters) { harness ->
            val session = harness.session
            val first = assertIs<ScreenCaptureState.Active>(session.state.value)
            platform.deliverSourceFrame(23)
            harness.drainAcceptedWork()
            val submitted = sink.submissions.single()
            val initialLayout = sink.preparedLayouts.single()
            val prematureSurfaceOffer = AtomicBoolean()
            try {
                platform.probeSurfaceOffers(prematureSurfaceOffer).use {
                    assertTrue(session.tryUpdate(smaller))
                    platform.deliverSourceFrame(37)
                    harness.drainAcceptedWork()
                }
                val paused = assertIs<ScreenCaptureState.Reconfiguring>(session.state.value)
                assertSame(smaller, paused.requestedParameters)
                assertEquals(first.outputInfo, paused.lastOutputInfo)
                assertFalse(prematureSurfaceOffer.get())
                assertSame(initialLayout, sink.preparedLayouts.single())
                assertEquals(listOf(submitted.loan), sink.borrowed)
                assertEquals(CaptureRevision.Status.Obsolete, submitted.revision.status)
            } finally {
                submitted.frame.complete()
            }
            harness.drainAcceptedWork()
            val active = assertIs<ScreenCaptureState.Active>(session.state.value)
            assertSame(smaller, active.requestedParameters)
            assertSame(platform.replacementSurface, platform.attachedTarget().first)
            val layout = sink.preparedLayouts.drop(1).single()
            assertEquals(4, layout.widthPx)
            assertEquals(3, layout.heightPx)
            assertSame(submitted.loan, sink.borrowed.single())

            platform.deliverSourceFrame(83)
            harness.drainAcceptedWork()
            val fresh = sink.submissions.drop(1).single()
            assertSame(sink.announcedRevision(), fresh.revision)
            assertEquals(active.outputInfo, fresh.revision.outputInfo)
            assertSyntheticRgba(fresh.copyPixels(), 4, 3, 83)
        }
    }
}
