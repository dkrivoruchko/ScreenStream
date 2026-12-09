package io.screenstream.capture.internal.session

import android.hardware.DataSpace
import android.os.Build
import io.screenstream.capture.FrameRate
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureDiagnosticEvent
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureSession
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
import kotlin.test.assertContentEquals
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
internal class SessionFrameFailureTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    private val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
    private val updated = parameters.copy(frameRate = FrameRate.MaxFps(15))

    @Test
    fun borrowCapacityFailureEndsCaptureWithoutAReadOrDrop() = runTest {
        val platform = CapturePlatformFixture()
        val failure = InputFailure(ScreenCaptureProblem.ResourceExhausted, IllegalStateException("Loan exceeds capacity"))
        val sink = RecordingRgbaSession(borrowInput = { _, _ -> failure })
        withFrameSession(platform, sink, parameters) { harness ->
            val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            val readAttempted = AtomicBoolean()
            platform.probeReadCalls(readAttempted).use {
                platform.deliverSourceFrame(19)
                harness.drainAcceptedWork()
            }
            assertFalse(readAttempted.get())
            val failed = assertIs<ScreenCaptureState.Failed>(harness.drainAndAwaitShutdown())
            assertEquals(failure.problem, failed.problem)
            assertEquals(active.outputInfo, failed.lastOutputInfo)
            assertTrue(sink.submissions.isEmpty())
            assertEquals(ScreenCaptureStats.EMPTY, harness.session.stats.value)
            assertEquals(1, sink.closeRequestCount)
        }
    }

    @Test
    fun updateWhileBorrowingDiscardsTheUnusedLoanAndKeepsTheSourceForTheSuccessor() = runTest {
        val platform = CapturePlatformFixture()
        lateinit var session: ScreenCaptureSession
        var updateDue = true
        var discardedBytes: ByteArray? = null
        val sink = RecordingRgbaSession(
            borrowedByte = 0x5A,
            discardInput = { loan ->
                discardedBytes = loan.copyDiscardedPixels()
                Handback.Done
            },
            borrowInput = { _, lend ->
                val loan = lend()
                if (updateDue) {
                    updateDue = false
                    assertTrue(session.tryUpdate(updated))
                }
                loan
            },
        )
        withFrameSession(platform, sink, parameters) { harness ->
            session = harness.session
            platform.deliverSourceFrame(47)
            check(harness.enterNextControlTask())
            val unused = sink.borrowed.single()
            assertSame(unused, sink.discarded.single())
            assertContentEquals(ByteArray(8 * 6 * 4) { 0x5A }, checkNotNull(discardedBytes))
            assertTrue(sink.submissions.isEmpty())
            assertEquals(ScreenCaptureStats.EMPTY, session.stats.value)
            harness.drainAcceptedWork()
            val fresh = sink.submissions.single()
            assertSame(updated, fresh.revision.outputInfo.parameters)
            assertEquals(listOf(unused, fresh.loan), sink.borrowed)
            assertSyntheticRgba(fresh.copyPixels(), 8, 6, 47)
            session.requestStop()
            assertIs<ScreenCaptureState.Stopped>(harness.drainAndAwaitShutdown())
            assertEquals(ScreenCaptureStats.create(1L, Duration.ZERO, 0L, 0L), session.stats.value)
        }
    }

    @Test
    fun immediateSubmitFailureEndsCaptureAndAddsADrop() = runTest {
        checkCurrentFailure(deferred = false)
    }

    @Test
    fun deferredFailureEndsCaptureWithoutAddingADrop() = runTest {
        checkCurrentFailure(deferred = true)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun TestScope.checkCurrentFailure(deferred: Boolean) {
        val platform = CapturePlatformFixture()
        val cause = IllegalStateException("Input failed")
        val failure = InputFailure(ScreenCaptureProblem.ResourceExhausted, cause)
        val sink = RecordingRgbaSession(submitInput = { if (deferred) Handback.Deferred else failure })
        withFrameSession(platform, sink, parameters) { harness ->
            val session = harness.session
            val active = assertIs<ScreenCaptureState.Active>(session.state.value)
            val diagnostics = CopyOnWriteArrayList<ScreenCaptureDiagnosticEvent>()
            val observer = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                session.diagnosticEvents.collect { diagnostics += it }
            }
            try {
                platform.deliverSourceFrame(31)
                harness.drainAcceptedWork()
                val submitted = sink.submissions.single()
                if (deferred) {
                    try {
                        assertEquals(active, session.state.value)
                    } finally {
                        submitted.frame.complete(failure)
                    }
                }
                val failed = assertIs<ScreenCaptureState.Failed>(harness.drainAndAwaitShutdown())
                assertEquals(failure.problem, failed.problem)
                assertEquals(parameters, failed.requestedParameters)
                assertEquals(active.outputInfo, failed.lastOutputInfo)
                assertSame(sink.borrowed.single(), submitted.loan)
                assertEquals(CaptureRevision.Status.Active, submitted.statusAtSubmit)
                assertEquals(active.outputInfo, submitted.revision.outputInfo)
                assertSyntheticRgba(submitted.copyPixels(), 8, 6, 31)
                assertTrue(sink.discarded.isEmpty())
                assertEquals(ScreenCaptureStats.create(1L, Duration.ZERO, 0L, if (deferred) 0L else 1L), session.stats.value)
                assertEquals(1, sink.closeRequestCount)
                assertSame(cause, diagnostics.first { it.eventName == "TerminalFailure" }.cause)
            } finally {
                observer.cancel()
            }
        }
    }

    @Test
    fun obsoleteSubmitFailureAddsADropButOnlyTheSessionFailureStopsCapture() = runTest {
        checkObsoleteFailure(deferred = false)
    }

    @Test
    fun obsoleteDeferredFailureAllowsRecoveryUntilTheRevisionReportsSessionFailure() = runTest {
        checkObsoleteFailure(deferred = true)
    }

    private suspend fun checkObsoleteFailure(deferred: Boolean) {
        val platform = CapturePlatformFixture()
        val failure = InputFailure(ScreenCaptureProblem.ResourceExhausted)
        lateinit var session: ScreenCaptureSession
        val sink = RecordingRgbaSession(submitInput = { submitted ->
            when {
                submitted.revision.outputInfo.parameters == updated -> Handback.Done
                deferred -> Handback.Deferred
                else -> {
                    assertTrue(session.tryUpdate(updated))
                    failure
                }
            }
        })
        withFrameSession(platform, sink, parameters) { harness ->
            session = harness.session
            platform.deliverSourceFrame(43)
            harness.drainAcceptedWork()
            val first = sink.submissions.single()
            if (deferred) {
                try {
                    assertTrue(session.tryUpdate(updated))
                    harness.drainAcceptedWork()
                    assertEquals(CaptureRevision.Status.Obsolete, first.revision.status)
                } finally {
                    first.frame.complete(failure)
                }
                harness.drainAcceptedWork()
            }
            assertSame(sink.borrowed.single(), first.loan)
            assertEquals(CaptureRevision.Status.Active, first.statusAtSubmit)
            val active = assertIs<ScreenCaptureState.Active>(session.state.value)
            assertEquals(updated, active.requestedParameters)
            harness.clock.setDefaultNanos(1_000_000_000L)
            platform.deliverSourceFrame(79)
            harness.drainAcceptedWork()
            val successor = sink.submissions.drop(1).single()
            assertSame(sink.borrowed.drop(1).single(), successor.loan)
            assertEquals(active.outputInfo, successor.revision.outputInfo)
            assertEquals(CaptureRevision.Status.Active, successor.statusAtSubmit)
            assertSyntheticRgba(successor.copyPixels(), 8, 6, 79)
            assertTrue(sink.discarded.isEmpty())

            assertEquals(CaptureRevision.Status.Obsolete, first.revision.status)
            first.revision.reportSessionFailure(ScreenCaptureProblem.CaptureUnavailable, IllegalStateException("Sink lost"))
            val failed = assertIs<ScreenCaptureState.Failed>(harness.drainAndAwaitShutdown())
            assertEquals(ScreenCaptureProblem.CaptureUnavailable, failed.problem)
            assertEquals(updated, failed.requestedParameters)
            assertEquals(active.outputInfo, failed.lastOutputInfo)
            assertEquals(ScreenCaptureStats.create(2L, Duration.ZERO, 0L, if (deferred) 0L else 1L), session.stats.value)
            assertEquals(1, sink.closeRequestCount)
        }
    }

    @Test
    fun displayP3FailureTakesPriorityOverFailedDiscardAndCountsOnce() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession(discardInput = {
            InputFailure(ScreenCaptureProblem.ResourceExhausted, IllegalStateException("Discard failed"))
        })
        withFrameSession(platform, sink, parameters) { harness ->
            val session = harness.session
            val active = assertIs<ScreenCaptureState.Active>(session.state.value)
            platform.deliverSourceFrame(29, dataSpace = DataSpace.DATASPACE_DISPLAY_P3)
            harness.driveUntil { session.state.value is ScreenCaptureState.Failed }
            val failed = assertIs<ScreenCaptureState.Failed>(session.state.value)
            assertEquals(ScreenCaptureProblem.UnsupportedColorSpace, failed.problem)
            assertEquals(parameters, failed.requestedParameters)
            assertEquals(active.outputInfo, failed.lastOutputInfo)
            val finalStats = session.stats.value
            assertEquals(ScreenCaptureStats.create(0L, null, 0L, 1L), finalStats)
            assertEquals(1L, finalStats.inputDropReasonCount)
            assertEquals(failed, harness.drainAndAwaitShutdown())
            assertSame(sink.borrowed.single(), sink.discarded.single())
            assertTrue(sink.submissions.isEmpty())
            assertEquals(finalStats, session.stats.value)
        }
    }

    @Test
    fun staleDisplayP3DiscardsItsLoanAndAllowsFreshSrgbSubmission() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        withFrameSession(platform, sink, parameters) { harness ->
            val session = harness.session
            platform.deliverSourceFrame(41, dataSpace = DataSpace.DATASPACE_DISPLAY_P3)
            check(harness.enterNextControlTask())
            val staleLoan = sink.borrowed.single()
            assertTrue(session.tryUpdate(updated))
            check(harness.enterNextCaptureTask())
            harness.drainAcceptedWork()
            val active = assertIs<ScreenCaptureState.Active>(session.state.value)
            assertEquals(updated, active.requestedParameters)
            assertSame(staleLoan, sink.discarded.single())
            assertTrue(sink.submissions.isEmpty())

            platform.deliverSourceFrame(97, dataSpace = DataSpace.DATASPACE_SRGB)
            harness.drainAcceptedWork()
            val submitted = sink.submissions.single()
            assertSame(sink.announcedRevision(), submitted.revision)
            assertEquals(active.outputInfo, submitted.revision.outputInfo)
            assertSame(sink.borrowed.last(), submitted.loan)
            assertNotSame(staleLoan, submitted.loan)
            assertSyntheticRgba(submitted.copyPixels(), 8, 6, 97)
            session.requestStop()
            assertIs<ScreenCaptureState.Stopped>(harness.drainAndAwaitShutdown())
            assertEquals(ScreenCaptureStats.create(1L, Duration.ZERO, 0L, 1L), session.stats.value)
        }
    }
}
