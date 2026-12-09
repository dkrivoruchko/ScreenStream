package io.screenstream.capture.internal.session

import android.os.Build
import io.screenstream.capture.FrameRate
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureSession
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.internal.capture.assertSyntheticRgba
import io.screenstream.capture.internal.runtime.DispatchOutcome
import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.sink.Handback
import io.screenstream.capture.sink.InputFailure
import io.screenstream.capture.sink.RecordingRgbaSession
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.R])
@LooperMode(LooperMode.Mode.PAUSED)
internal class SessionTerminalFrameAccountingTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    fun stopDiscardsTheReturnedFillWithoutCountingItAsStale() = runTest {
        checkReturnedFillAtStop(updateBeforeStop = false)
    }

    @Test
    fun updateBeforeStopMakesTheReturnedFillStale() = runTest {
        checkReturnedFillAtStop(updateBeforeStop = true)
    }

    private suspend fun checkReturnedFillAtStop(updateBeforeStop: Boolean) {
        val platform = CapturePlatformFixture()
        var discardedBytes: ByteArray? = null
        val sink = RecordingRgbaSession(discardInput = { loan ->
            discardedBytes = loan.copyDiscardedPixels()
            Handback.Done
        })
        withFrameSession(platform, sink) { harness ->
            val session = harness.session
            val active = assertIs<ScreenCaptureState.Active>(session.state.value)
            val updated = active.requestedParameters.copy(frameRate = FrameRate.MaxFps(10))
            offerFiveMillisecondRead(harness, platform)
            check(harness.enterNextControlTask())
            check(harness.enterNextCaptureTask())
            val loan = sink.borrowed.single()
            assertTrue(sink.discarded.isEmpty())
            assertTrue(sink.submissions.isEmpty())

            // Do not enter the Control turn woken by the return. Freeze must first select its evidence.
            if (updateBeforeStop) assertTrue(session.tryUpdate(updated))
            session.requestStop()
            val stopped = assertIs<ScreenCaptureState.Stopped>(harness.drainAndAwaitShutdown())
            assertEquals(ScreenCaptureStopReason.Requested, stopped.reason)
            assertEquals(if (updateBeforeStop) updated else active.requestedParameters, stopped.requestedParameters)
            assertEquals(active.outputInfo, stopped.lastOutputInfo)
            assertEquals(ScreenCaptureStats.create(1L, 5.milliseconds, if (updateBeforeStop) 1L else 0L, 0L), session.stats.value)
            assertSame(loan, sink.discarded.single())
            assertSyntheticRgba(checkNotNull(discardedBytes), 8, 6, 41)
            assertTrue(sink.submissions.isEmpty())
            assertEquals(1, sink.closeRequestCount)
        }
    }

    @Test
    fun stopAfterReadFailureCountsOneDropEvenWhenDiscardFails() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession(discardInput = { InputFailure(ScreenCaptureProblem.ResourceExhausted) })
        withFrameSession(platform, sink) { harness ->
            platform.failNextSourceUpdate(IllegalStateException("Source acquisition failed"))
            platform.deliverSourceFrame(27)
            check(harness.enterNextControlTask())
            check(harness.enterNextCaptureTask())
            harness.session.requestStop()
            val stopped = assertIs<ScreenCaptureState.Stopped>(harness.drainAndAwaitShutdown())
            assertEquals(ScreenCaptureStopReason.Requested, stopped.reason)
            assertSame(sink.borrowed.single(), sink.discarded.single())
            assertTrue(sink.submissions.isEmpty())
            assertEquals(ScreenCaptureStats.create(0L, null, 0L, 1L), harness.session.stats.value)
            assertEquals(1, sink.closeRequestCount)
        }
    }

    @Test
    fun stopBeforeReadinessInvalidationIsProcessedKeepsOnlyTheFill() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession(submitInput = { Handback.Deferred })
        withFrameSession(platform, sink) { harness ->
            val session = harness.session
            val active = assertIs<ScreenCaptureState.Active>(session.state.value)
            val layouts = sink.preparedLayouts
            val notifications = sink.inputChanges
            offerFiveMillisecondRead(harness, platform)
            harness.drainAcceptedWork()
            val submitted = sink.submissions.single()
            // Deliver without entering the Control turn it wakes.
            submitted.frame.completeAndInvalidateReadiness()
            assertEquals(active, session.state.value)
            session.requestStop()
            val stopped = assertIs<ScreenCaptureState.Stopped>(harness.drainAndAwaitShutdown())
            assertEquals(ScreenCaptureStopReason.Requested, stopped.reason)
            assertEquals(active.outputInfo, stopped.lastOutputInfo)
            assertEquals(ScreenCaptureStats.create(1L, 5.milliseconds, 0L, 0L), session.stats.value)
            assertEquals(layouts, sink.preparedLayouts)
            assertEquals(notifications, sink.inputChanges)
            assertSame(submitted.loan, sink.borrowed.single())
            assertSame(submitted.loan, sink.submissions.single().loan)
            assertTrue(sink.discarded.isEmpty())
            assertEquals(CaptureRevision.Status.Closed, submitted.revision.status)
        }
    }

    @Test
    fun projectionStopBeforeReadEntryCountsOnlyDiscardFailures() = runTest {
        val sentinel = 0x5A.toByte()
        val outcomes = listOf(Handback.Done to 0L, InputFailure(ScreenCaptureProblem.ResourceExhausted) to 1L)
        for ((discardResult, failedDrops) in outcomes) {
            val platform = CapturePlatformFixture()
            lateinit var session: ScreenCaptureSession
            val sink = RecordingRgbaSession(borrowedByte = sentinel, discardInput = { loan ->
                assertIs<ScreenCaptureState.Active>(session.state.value)
                assertEquals(0, loan.buffer.position())
                assertEquals(8 * 6 * 4, loan.buffer.capacity())
                assertEquals(loan.buffer.capacity(), loan.buffer.limit())
                assertContentEquals(ByteArray(8 * 6 * 4) { sentinel }, loan.copyDiscardedPixels())
                discardResult
            })
            withFrameSession(platform, sink) { harness ->
                session = harness.session
                val readAttempted = AtomicBoolean()
                val stopped = platform.probeReadCalls(readAttempted).use {
                    platform.deliverSourceFrame(73)
                    check(harness.enterNextControlTask())
                    assertEquals(1, sink.borrowed.size)
                    assertTrue(sink.discarded.isEmpty())
                    // Projection stop cuts off the queued read. Let Capture return it before Control freezes stats.
                    platform.deliverProjectionStopped()
                    check(harness.enterNextCaptureTask())
                    assertTrue(sink.discarded.isEmpty())
                    assertIs<ScreenCaptureState.Stopped>(harness.drainAndAwaitShutdown())
                }
                assertEquals(ScreenCaptureStopReason.ProjectionStopped, stopped.reason)
                assertFalse(readAttempted.get())
                assertSame(sink.borrowed.single(), sink.discarded.single())
                assertTrue(sink.submissions.isEmpty())
                assertEquals(ScreenCaptureStats.create(0L, null, 0L, failedDrops), session.stats.value)
                assertEquals(1, sink.closeRequestCount)
            }
        }
    }

    @Test
    fun rejectedReadReturnsTheUnmodifiedLoanWithoutAReadOrDrop() = runTest {
        val platform = CapturePlatformFixture()
        val sentinel = 0x5A.toByte()
        var discardedBytes: ByteArray? = null
        val sink = RecordingRgbaSession(borrowedByte = sentinel, discardInput = { loan ->
            assertEquals(0, loan.buffer.position())
            assertEquals(8 * 6 * 4, loan.buffer.capacity())
            assertEquals(loan.buffer.capacity(), loan.buffer.limit())
            discardedBytes = loan.copyDiscardedPixels()
            Handback.Done
        })
        withFrameSession(platform, sink) { harness ->
            val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            harness.setNextCapturePostOutcome(DispatchOutcome.Reject)
            val readAttempted = AtomicBoolean()
            platform.probeReadCalls(readAttempted).use {
                platform.deliverSourceFrame(73)
                harness.drainAcceptedWork()
            }
            assertFalse(readAttempted.get())
            val failed = assertIs<ScreenCaptureState.Failed>(harness.drainAndAwaitShutdown())
            assertEquals(ScreenCaptureProblem.InternalFailure, failed.problem)
            assertEquals(active.requestedParameters, failed.requestedParameters)
            assertEquals(active.outputInfo, failed.lastOutputInfo)
            val discarded = sink.discarded.single()
            assertSame(sink.borrowed.single(), discarded)
            assertContentEquals(ByteArray(8 * 6 * 4) { sentinel }, checkNotNull(discardedBytes))
            assertTrue(sink.submissions.isEmpty())
            assertEquals(ScreenCaptureStats.EMPTY, harness.session.stats.value)
        }
    }

    private fun offerFiveMillisecondRead(harness: SessionHarness, platform: CapturePlatformFixture) {
        harness.clock.setDefaultNanos(2_000_000_000L)
        platform.runOnceDuringNextReadback { harness.clock.setDefaultNanos(2_005_000_000L) }
        platform.deliverSourceFrame(41)
    }
}
