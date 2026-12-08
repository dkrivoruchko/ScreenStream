package io.screenstream.capture.jpeg.internal.output

import io.mockk.every
import io.mockk.mockk
import io.screenstream.capture.CaptureGeometry
import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.FrameRate
import io.screenstream.capture.ImageRect
import io.screenstream.capture.ImageSize
import io.screenstream.capture.Rotation
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.encoder.CaptureInputChange
import io.screenstream.capture.encoder.CaptureRevision
import io.screenstream.capture.encoder.EncodingInputSettlement
import io.screenstream.capture.encoder.TransferredInputResult
import io.screenstream.capture.jpeg.EncodedJpegFrame
import io.screenstream.capture.jpeg.JpegEncoderStats
import io.screenstream.capture.jpeg.JpegFrameRegistration
import io.screenstream.capture.jpeg.JpegOptions
import io.screenstream.capture.jpeg.internal.encoding.EncodingResult
import io.screenstream.capture.jpeg.internal.storage.ImmutableEncodedPayload
import io.screenstream.capture.testutil.MutableElapsedRealtimeClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

internal class JpegOutputContractTest {
    // Verification: SES-07
    @Test
    fun cumulativeStatisticsUseSeparateEncodeSamplesAndCommitIntervals() {
        val stats = JpegStatsAccumulator()
        stats.recordEncodeSuccess(4.milliseconds.inWholeNanoseconds, 100)
        stats.recordEncodeSuccess(5.milliseconds.inWholeNanoseconds, 100)
        stats.recordEncodeSuccess(6.milliseconds.inWholeNanoseconds, 102)
        stats.recordCommit(200_000_000L)
        stats.recordCommit(1_200_000_000L)

        val snapshot = stats.snapshot()
        assertEquals(3L, snapshot.encodedFrameCount)
        assertEquals(102, snapshot.lastEncodedByteCount)
        assertEquals(101, snapshot.averageEncodedByteCount)
        assertEquals(5.milliseconds, snapshot.averageEncodingDuration)
        assertEquals(2L, snapshot.committedFrameCount)
        assertEquals(1.0, snapshot.averageCommittedFps, 0.0)

        val simultaneous = JpegStatsAccumulator()
        simultaneous.recordCommit(200_000_000L)
        simultaneous.recordCommit(200_000_000L)
        assertEquals(0.0, simultaneous.snapshot().averageCommittedFps, 0.0)
    }

    // Verification: STO-01
    // Verification: SES-06
    // Verification: SES-07
    @Test
    fun consumerlessCommitReplaysExactImmutableJpegWithoutAnotherCommit() = runBlocking {
        val fixture = Fixture()
        val original = fixture.revision()
        fixture.activate(original)
        fixture.clock.setNanos(100L)
        fixture.encode(original, 18)
        fixture.clock.setNanos(200L)
        fixture.encode(original, ImmutableEncodedPayload(arrayOf(byteArrayOf(19, 20), byteArrayOf(21)), byteCount = 3))

        original.status = CaptureRevision.Status.Obsolete
        fixture.pause(imageContinuityLost = false, frameRateChanged = true)
        fixture.clock.setNanos(1_000_000_000L)
        val seen = mutableListOf<FrameSnapshot>()
        var borrowed: EncodedJpegFrame? = null
        val registration = fixture.output.register { frame ->
            val destination = ByteArray(5) { 9 }
            assertEquals(3, frame.copyTo(destination, 1))
            assertContentEquals(byteArrayOf(9, 19, 20, 21, 9), destination)
            frame.toByteArray().fill(0)
            seen += frame.snapshot()
            borrowed = frame
        }
        fixture.drain()
        assertEquals(emptyList(), seen, "Replay must wait for active capture input")

        fixture.activate(fixture.revision(ScreenCaptureParameters(frameRate = FrameRate.MaxFps(3))))
        fixture.drain()

        assertEquals(listOf(FrameSnapshot(listOf(19, 20, 21), original.info, JpegOptions(), 2L, 200L)), seen)
        // The manual executor delivers on this thread, so this checks revocation independently of thread confinement.
        val expiredFrame = assertNotNull(borrowed, "Expected a borrowed frame before checking revocation")
        assertFailsWith<IllegalStateException> { expiredFrame.byteCount }
        registration.unregisterBounded()
        val final = fixture.freeze()
        assertEquals(2L, final.committedFrameCount)
        assertEquals(2L, final.encodedFrameCount)
        assertEquals(0L, final.droppedDeliveries.total)
    }

    // Verification: SES-07
    @Test
    fun liveCodecRejectionSettlesWithoutEncodeOrCommitAndNextFrameSucceeds() {
        val fixture = Fixture()
        val revision = fixture.revision()
        fixture.activate(revision)
        val seen = mutableListOf<FrameSnapshot>()
        fixture.output.register { seen += it.snapshot() }

        fixture.clock.setNanos(1_000_000_000L)
        val rejected = fixture.report(revision, EncodingResult.CompressionRejected)
        fixture.drain()
        val failed = fixture.output.stats.value
        assertEquals(listOf(EncodingInputSettlement.Settled), rejected)
        assertEquals(1L, failed.frameProductionDrops.byFailure)
        assertEquals(0L, failed.encodedFrameCount)
        assertEquals(0L, failed.committedFrameCount)
        assertTrue(seen.isEmpty())

        fixture.encode(revision, 2)
        fixture.drain()
        assertEquals(listOf(FrameSnapshot(listOf(2), revision.info, JpegOptions(), 1L, 1_000_000_000L)), seen)
        val final = fixture.freeze()
        assertEquals(1L, final.frameProductionDrops.byFailure)
        assertEquals(1L, final.encodedFrameCount)
        assertEquals(1L, final.committedFrameCount)
    }

    // Verification: SES-06
    // Verification: SES-07
    @Test
    fun obsoleteReadinessInvalidationSettlesAndClearsCompatibleCache() {
        val fixture = Fixture()
        val original = fixture.revision()
        fixture.activate(original)
        fixture.encode(original, 1)
        original.status = CaptureRevision.Status.Obsolete
        val current = fixture.revision()
        fixture.activate(current)

        val invalidated = fixture.report(original, EncodingResult.TargetReadinessInvalidated)
        assertEquals(listOf(TransferredInputResult.TargetReadinessInvalidated), invalidated)
        val seen = mutableListOf<FrameSnapshot>()
        fixture.output.register { seen += it.snapshot() }
        fixture.drain()
        assertTrue(seen.isEmpty())

        fixture.encode(current, 2)
        fixture.drain()
        assertEquals(listOf(FrameSnapshot(listOf(2), current.info, JpegOptions(), 2L, 0L)), seen)
        val final = fixture.freeze()
        assertEquals(1L, final.frameProductionDrops.byFailure)
        assertEquals(2L, final.encodedFrameCount)
        assertEquals(2L, final.committedFrameCount)
    }

    // Verification: SES-07
    @Test
    fun encodeReportedAfterItsRevisionIsObsoleteCountsWithoutCommitOrDelivery() {
        val fixture = Fixture()
        val original = fixture.revision()
        fixture.activate(original)
        original.status = CaptureRevision.Status.Obsolete
        val current = fixture.revision()
        fixture.activate(current)
        val seen = mutableListOf<FrameSnapshot>()
        fixture.output.register { seen += it.snapshot() }

        val obsolete = fixture.encode(original, 1)
        fixture.drain()
        assertEquals(listOf(EncodingInputSettlement.Settled), obsolete)
        assertTrue(seen.isEmpty())

        fixture.encode(current, 2)
        fixture.drain()
        assertEquals(listOf(FrameSnapshot(listOf(2), current.info, JpegOptions(), 1L, 0L)), seen)
        val final = fixture.freeze()
        assertEquals(2L, final.encodedFrameCount)
        assertEquals(4.nanoseconds, final.averageEncodingDuration)
        assertEquals(1L, final.frameProductionDrops.byStaleWork)
        assertEquals(1L, final.committedFrameCount)
    }

    // Verification: SES-05
    // Verification: SES-06
    @Test
    fun staleWakeCannotCommitSuccessorAndIntermediateAdoptedSettingsClearCache() = runBlocking {
        val fixture = Fixture()
        val capped = ScreenCaptureParameters(frameRate = FrameRate.MaxFps(3))
        val initial = fixture.revision(capped)
        fixture.activate(initial)
        fixture.encode(initial, 1)
        fixture.clock.setNanos(200_000_000L)
        val retired = fixture.encode(initial, 2)
        val oldWake = fixture.takeWake()
        assertTrue(retired.isEmpty())

        initial.status = CaptureRevision.Status.Obsolete
        fixture.pause(imageContinuityLost = true, frameRateChanged = true)
        fixture.pause(imageContinuityLost = true, frameRateChanged = true)
        assertTrue(oldWake.future.isCancelled)
        assertEquals(listOf(EncodingInputSettlement.Settled), retired)
        val successor = fixture.revision(capped)
        fixture.activate(successor)
        val seen = mutableListOf<FrameSnapshot>()
        val registration = fixture.output.register { seen += it.snapshot() }
        fixture.drain()
        assertTrue(seen.isEmpty())

        fixture.encode(successor, 3)
        fixture.clock.setNanos(400_000_000L)
        val pending = fixture.encode(successor, 4)
        val successorWake = fixture.takeWake()
        assertEquals(133_333_333L, successorWake.delayNanos)
        fixture.clock.setNanos(533_333_333L)
        // Simulate an old wake the scheduler already dequeued when cancellation happened.
        oldWake.runAlreadyDequeued()
        fixture.drain()
        val first = FrameSnapshot(listOf(3), successor.info, JpegOptions(), 2L, 200_000_000L)
        assertEquals(listOf(first), seen)
        assertTrue(pending.isEmpty())

        successorWake.run()
        fixture.drain()
        assertEquals(listOf(first, FrameSnapshot(listOf(4), successor.info, JpegOptions(), 3L, 533_333_333L)), seen)
        assertEquals(listOf(EncodingInputSettlement.Settled), retired)
        assertEquals(listOf(EncodingInputSettlement.Settled), pending)
        registration.unregisterBounded()
        val final = fixture.freeze()
        assertEquals(4L, final.encodedFrameCount)
        assertEquals(3L, final.committedFrameCount)
        assertEquals(1L, final.frameProductionDrops.byStaleWork)
    }

    // Verification: SES-05
    // Verification: SES-06
    @Test
    fun rateOnlyRoundTripKeepsCacheAndResetsCommitCadence() = runBlocking {
        val fixture = Fixture()
        val capped = ScreenCaptureParameters(frameRate = FrameRate.MaxFps(3))
        val initial = fixture.revision(capped)
        fixture.activate(initial)
        fixture.encode(initial, 1)
        fixture.clock.setNanos(200_000_000L)

        initial.status = CaptureRevision.Status.Obsolete
        // Control adopts a different rate, then restores the original rate before any new Active.
        fixture.pause(imageContinuityLost = false, frameRateChanged = true)
        fixture.pause(imageContinuityLost = false, frameRateChanged = true)
        val seen = mutableListOf<FrameSnapshot>()
        val registration = fixture.output.register { seen += it.snapshot() }
        val current = fixture.revision(capped)
        fixture.activate(current)
        fixture.drain()
        val replay = FrameSnapshot(listOf(1), initial.info, JpegOptions(), 1L, 0L)
        assertEquals(listOf(replay), seen)

        assertEquals(listOf(EncodingInputSettlement.Settled), fixture.encode(current, 2))
        fixture.drain()
        val fresh = FrameSnapshot(listOf(2), current.info, JpegOptions(), 2L, 200_000_000L)
        assertEquals(listOf(replay, fresh), seen)
        registration.unregisterBounded()
    }

    // Verification: SES-05
    // Verification: SES-06
    @Test
    fun imageOnlyRoundTripClearsCacheAndKeepsCommitCadence() = runBlocking {
        val fixture = Fixture()
        val capped = ScreenCaptureParameters(frameRate = FrameRate.MaxFps(3))
        val initial = fixture.revision(capped)
        fixture.activate(initial)
        fixture.encode(initial, 1)
        fixture.clock.setNanos(333_333_332L)

        initial.status = CaptureRevision.Status.Obsolete
        // The image-setting change and its reversal are adopted without an intervening Active.
        fixture.pause(imageContinuityLost = true, frameRateChanged = false)
        fixture.pause(imageContinuityLost = true, frameRateChanged = false)
        val current = fixture.revision(capped)
        fixture.activate(current)
        val seen = mutableListOf<FrameSnapshot>()
        val registration = fixture.output.register { seen += it.snapshot() }
        fixture.drain()
        assertTrue(seen.isEmpty())

        val pending = fixture.encode(current, 2)
        val early = fixture.takeWake()
        assertEquals(1L, early.delayNanos)
        early.run()
        fixture.drain()
        assertTrue(pending.isEmpty())
        assertTrue(seen.isEmpty())

        val due = fixture.takeWake()
        assertEquals(1L, due.delayNanos)
        fixture.clock.setNanos(333_333_333L)
        due.run()
        fixture.drain()
        assertEquals(listOf(EncodingInputSettlement.Settled), pending)
        assertEquals(listOf(FrameSnapshot(listOf(2), current.info, JpegOptions(), 2L, 333_333_333L)), seen)
        registration.unregisterBounded()
        assertEquals(4.nanoseconds, fixture.freeze().averageEncodingDuration)
    }

    // Verification: SES-05
    // Verification: SES-06
    // Verification: SES-07
    // Verification: DEL-01
    @Test
    fun changedOptionsFenceOldDeferredAndReturnedWorkWithoutResettingCadence() = runBlocking {
        val a = JpegOptions(80)
        val b = JpegOptions(65)
        val fixture = Fixture(a)
        val capture = fixture.revision(ScreenCaptureParameters(frameRate = FrameRate.MaxFps(3)))
        fixture.activate(capture)
        val firstOptions = fixture.output.readOptionsRevision()
        val firstHandoff = mutableListOf<FrameSnapshot>()
        val firstRegistration = fixture.output.register { firstHandoff += it.snapshot() }
        fixture.encode(capture, 1)

        fixture.clock.setNanos(200_000_000L)
        val original = fixture.encode(capture, 2, firstOptions)
        val originalWake = fixture.takeWake()
        assertTrue(original.isEmpty())
        fixture.output.updateOptions(JpegOptions(80))
        assertFalse(originalWake.future.isCancelled)
        assertTrue(original.isEmpty())

        fixture.output.updateOptions(b)
        assertTrue(originalWake.future.isCancelled)
        assertEquals(listOf(EncodingInputSettlement.Settled), original)
        fixture.drain()
        assertEquals(listOf(FrameSnapshot(listOf(1), capture.info, a, 1L, 0L)), firstHandoff)
        firstRegistration.unregisterBounded()
        fixture.output.updateOptions(a)

        val delivered = mutableListOf<FrameSnapshot>()
        val registration = fixture.output.register { delivered += it.snapshot() }
        fixture.drain()
        assertTrue(delivered.isEmpty())
        val late = fixture.encode(capture, 3, firstOptions)
        assertEquals(listOf(EncodingInputSettlement.Settled), late)
        assertFalse(fixture.hasWake)
        fixture.clock.setNanos(250_000_000L)
        val current = fixture.encode(capture, 4)
        val nextWake = fixture.takeWake()
        assertEquals(83_333_333L, nextWake.delayNanos)

        fixture.clock.setNanos(333_333_333L)
        originalWake.runAlreadyDequeued()
        fixture.drain()
        assertTrue(delivered.isEmpty())
        assertTrue(current.isEmpty())
        nextWake.run()
        fixture.drain()
        assertEquals(listOf(FrameSnapshot(listOf(4), capture.info, a, 2L, 333_333_333L)), delivered)
        for (receipts in listOf(original, late, current)) {
            assertEquals(listOf(EncodingInputSettlement.Settled), receipts)
        }
        registration.unregisterBounded()
        val lastOptions = fixture.output.readOptionsRevision()
        fixture.output.cutoff()
        fixture.output.updateOptions(b)
        fixture.drain()
        assertSame(lastOptions, fixture.output.readOptionsRevision())
        assertEquals(4L, fixture.output.stats.value.encodedFrameCount)
        assertEquals(2L, fixture.output.stats.value.committedFrameCount)
        assertEquals(2L, fixture.output.stats.value.frameProductionDrops.byStaleWork)
    }

    // Verification: SES-06
    @Test
    fun optionsChangeDoesNotSuppressPhysicalReadinessInvalidation() {
        val fixture = Fixture()
        val revision = fixture.revision()
        fixture.activate(revision)
        val oldSettings = fixture.output.readOptionsRevision()
        fixture.output.updateOptions(JpegOptions(65))
        val invalidated = fixture.report(revision, EncodingResult.TargetReadinessInvalidated, oldSettings)
        assertEquals(listOf(TransferredInputResult.TargetReadinessInvalidated), invalidated)

        val seen = mutableListOf<FrameSnapshot>()
        fixture.output.register { seen += it.snapshot() }
        fixture.encode(revision, 2)
        fixture.drain()
        assertEquals(listOf(FrameSnapshot(listOf(2), revision.info, JpegOptions(65), 1L, 0L)), seen)
        assertEquals(1L, fixture.freeze().frameProductionDrops.byFailure)
    }

    // Verification: DEL-01
    // Verification: DEL-02
    @Test
    fun admittedOldCallbackMayEnterAfterUpdateButTerminalCutoffFencesQueuedEntry() = runBlocking {
        val fixture = Fixture()
        val old = fixture.revision()
        fixture.activate(old)
        val seen = mutableListOf<FrameSnapshot>()
        val registration = fixture.output.register { seen += it.snapshot() }
        fixture.encode(old, 17)

        old.status = CaptureRevision.Status.Obsolete
        val current = fixture.revision(ScreenCaptureParameters(rotation = Rotation.Degrees90))
        fixture.activate(current)
        fixture.output.updateOptions(JpegOptions(65))
        fixture.drain()
        val admitted = FrameSnapshot(listOf(17), old.info, JpegOptions(), 1L, 0L)
        assertEquals(listOf(admitted), seen)

        fixture.encode(current, 18)
        current.status = CaptureRevision.Status.Closed
        assertEquals(2L, fixture.freeze().committedFrameCount)
        registration.unregisterBounded()
        assertEquals(listOf(admitted), seen)
    }

    // Verification: DEL-02
    // Verification: SES-06
    // Verification: SES-07
    // Verification: UNR-03
    @Test
    fun exitedRetiredCallbackDetachesBeforeWaiterAndNewRegistration() = runBlocking {
        val fixture = Fixture()
        val revision = fixture.revision()
        fixture.activate(revision)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val oldSnapshot = FrameSnapshot(listOf(7), revision.info, JpegOptions(), 1L, 0L)
        val registration = fixture.output.register { frame ->
            assertEquals(oldSnapshot, frame.snapshot())
            entered.countDown()
            assertTrue(release.await(WAIT_SECONDS, TimeUnit.SECONDS), "Held callback was not released")
            assertEquals(oldSnapshot, frame.snapshot())
        }
        fixture.encode(revision, 7)
        val callback = CallbackWorker(fixture.takeWorkerTask())
        try {
            assertTrue(entered.await(WAIT_SECONDS, TimeUnit.SECONDS), "Expected old callback to enter")
            val next = fixture.revision(ScreenCaptureParameters(rotation = Rotation.Degrees90))
            revision.status = CaptureRevision.Status.Obsolete
            fixture.activate(next)
            fixture.output.updateOptions(JpegOptions(65))
            fixture.clock.setNanos(10L)
            assertEquals(listOf(EncodingInputSettlement.Settled), fixture.encode(next, 8))

            val unregistered = async(start = CoroutineStart.UNDISPATCHED) { registration.unregister() }
            assertFalse(unregistered.isCompleted)
            release.countDown()
            callback.awaitCompletion()
            withTimeout(TIMEOUT) { unregistered.await() }

            val replay = mutableListOf<FrameSnapshot>()
            val replacement = fixture.output.register { replay += it.snapshot() }
            fixture.drain()
            assertEquals(listOf(FrameSnapshot(listOf(8), next.info, JpegOptions(65), 2L, 10L)), replay)
            replacement.unregisterBounded()
            assertEquals(2L, fixture.freeze().committedFrameCount)
        } finally {
            release.countDown()
            callback.awaitCompletion()
        }
    }

    // Verification: DEL-01
    // Verification: SES-07
    // Verification: SES-08
    @Test
    fun cutoffQueuesFrozenStatsAndIgnoresLateSuccess() {
        val attachedAt = 100L
        val firstSampleAt = attachedAt + 1_000_000_000L
        var admissionOpen = true
        val fixture = Fixture(initialNanos = attachedAt) { admissionOpen }
        val revision = fixture.revision()
        fixture.activate(revision)
        val empty = fixture.output.stats.value

        fixture.clock.setNanos(firstSampleAt - 1L)
        fixture.encode(revision, 20)
        fixture.drain()
        assertEquals(empty, fixture.output.stats.value)
        fixture.clock.setNanos(firstSampleAt)
        fixture.drain()
        assertEquals(empty, fixture.output.stats.value)
        fixture.activate(revision)
        assertEquals(empty, fixture.output.stats.value)
        fixture.drain()
        val previous = fixture.output.stats.value
        assertEquals(1L, previous.encodedFrameCount)
        assertEquals(1L, previous.committedFrameCount)

        fixture.clock.setNanos(firstSampleAt + 1_000_000_000L)
        fixture.encode(revision, 21)
        fixture.encode(revision, 22)
        admissionOpen = false
        revision.status = CaptureRevision.Status.Closed
        assertFailsWith<IllegalStateException> { fixture.output.register {} }
        fixture.output.cutoff()
        assertEquals(previous, fixture.output.stats.value)

        val beforePublication = fixture.encode(revision, 23)
        fixture.drain()
        val final = fixture.output.stats.value
        assertEquals(3L, final.encodedFrameCount)
        assertEquals(3L, final.committedFrameCount)
        assertEquals(listOf(EncodingInputSettlement.Settled), beforePublication)

        val afterPublication = fixture.encode(revision, 24)
        fixture.drain()
        assertEquals(listOf(EncodingInputSettlement.Settled), afterPublication)
        assertEquals(final, fixture.output.stats.value)
    }

    // Verification: DEL-01
    // Verification: SES-07
    @Test
    fun busyAndExceptionAccountOnceAndDispatchRejectionFailsWithoutCallback() {
        val fixture = Fixture()
        val revision = fixture.revision()
        fixture.activate(revision)
        val callbackFailure = IllegalStateException("consumer failed")
        val dispatchFailure = RejectedExecutionException("worker rejected the offer")
        val seen = mutableListOf<FrameSnapshot>()
        fixture.output.register {
            seen += it.snapshot()
            if (it.sequence == 1L) throw callbackFailure
        }

        fixture.encode(revision, 1)
        fixture.encode(revision, 2)
        fixture.drain()
        val first = FrameSnapshot(listOf(1), revision.info, JpegOptions(), 1L, 0L)
        assertEquals(listOf(first), seen)
        assertEquals(listOf(Diagnostic("Delivery", "CallbackFailure", callbackFailure)), revision.diagnostics)

        fixture.dispatchFailure = dispatchFailure
        fixture.encode(revision, 3)
        fixture.drain()
        assertEquals(listOf(first), seen)
        assertEquals(listOf<Pair<ScreenCaptureProblem, Throwable?>>(ScreenCaptureProblem.InternalFailure to dispatchFailure), revision.failures)

        fixture.encode(revision, 4)
        fixture.drain()
        assertEquals(listOf(first, FrameSnapshot(listOf(4), revision.info, JpegOptions(), 4L, 0L)), seen)
        val final = fixture.freeze()
        assertEquals(1L, final.droppedDeliveries.byHandoffBusy)
        assertEquals(1L, final.droppedDeliveries.byCallbackFailure)
        assertEquals(4L, final.committedFrameCount)
    }

    // Verification: DEL-01
    // Verification: DEL-02
    // Verification: UNR-04
    // Verification: UNR-05
    @Test
    fun borrowIsThreadBoundAndCancelledUnregisterCanRetryTheSameReceipt() = runBlocking {
        val fixture = Fixture()
        val revision = fixture.revision()
        fixture.activate(revision)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val borrowed = AtomicReference<EncodedJpegFrame>()
        lateinit var registration: JpegFrameRegistration
        registration = fixture.output.register { frame ->
            if (frame.sequence == 1L) {
                val rejected = assertFailsWith<IllegalStateException> { runBlocking { registration.unregisterBounded() } }
                assertSame(IllegalStateException::class.java, rejected.javaClass)
                assertContentEquals(byteArrayOf(8), frame.toByteArray())
            } else {
                borrowed.set(frame)
                val untouched = byteArrayOf(3)
                assertFailsWith<IndexOutOfBoundsException> { frame.copyTo(untouched, 1) }
                assertContentEquals(byteArrayOf(3), untouched)
                entered.countDown()
                assertTrue(release.await(WAIT_SECONDS, TimeUnit.SECONDS), "Held borrow was not released")
                assertContentEquals(byteArrayOf(9), frame.toByteArray())
            }
        }
        fixture.encode(revision, 8)
        fixture.drain()
        // A second callback can enter the same registration after self-unregister rejects.
        fixture.encode(revision, 9)
        val task = fixture.takeWorkerTask()
        val callback = CallbackWorker {
            task.run()
            val expiredFrame = assertNotNull(borrowed.get(), "Expected a borrowed frame before checking revocation")
            assertFailsWith<IllegalStateException> { expiredFrame.toByteArray() }
        }
        try {
            assertTrue(entered.await(WAIT_SECONDS, TimeUnit.SECONDS), "Expected borrowed callback to enter")
            val heldFrame = assertNotNull(borrowed.get(), "Expected a borrowed frame before checking thread confinement")
            assertFailsWith<IllegalStateException> { heldFrame.byteCount }
            val original = async(start = CoroutineStart.UNDISPATCHED) { registration.unregister() }
            assertFalse(original.isCompleted)
            val cancelled = CancellationException("caller cancelled unregister")
            original.cancel(cancelled)
            val cancellation = withTimeout(TIMEOUT) {
                assertFailsWith<CancellationException> { original.await() }
            }
            assertEquals(cancelled.message, cancellation.message)
            assertFailsWith<IllegalStateException> { fixture.output.register {} }
            val retry = async(start = CoroutineStart.UNDISPATCHED) { registration.unregister() }
            assertFalse(retry.isCompleted)
            release.countDown()
            callback.awaitCompletion()
            withTimeout(TIMEOUT) { retry.await() }

            val received = mutableListOf<FrameSnapshot>()
            val replacement = fixture.output.register { received += it.snapshot() }
            fixture.drain()
            assertEquals(listOf(FrameSnapshot(listOf(9), revision.info, JpegOptions(), 2L, 0L)), received)
            replacement.unregisterBounded()
        } finally {
            release.countDown()
            callback.awaitCompletion()
        }
    }

    // Verification: DEL-01
    // Verification: DEL-02
    @Test
    fun escapingErrorRevokesBorrowWithoutUnregisterProof() = runBlocking {
        val fixture = Fixture()
        val revision = fixture.revision()
        fixture.activate(revision)
        var borrowed: EncodedJpegFrame? = null
        val fatal = AssertionError("consumer did not return normally")
        val registration = fixture.output.register {
            borrowed = it
            throw fatal
        }
        fixture.encode(revision, 11)
        val task = fixture.takeWorkerTask()
        val callback = CallbackWorker {
            assertSame(fatal, assertFailsWith<AssertionError> { task.run() })
            // Reading on the callback thread isolates revocation from the thread check.
            val expiredFrame = assertNotNull(borrowed, "Expected a borrowed frame before checking revocation after callback error")
            assertFailsWith<IllegalStateException> { expiredFrame.byteCount }
        }
        callback.awaitCompletion()
        fixture.encode(revision, 12)
        fixture.drain()

        val final = fixture.freeze()
        assertEquals(2L, final.committedFrameCount)
        assertEquals(1L, final.droppedDeliveries.byHandoffBusy)
        assertEquals(0L, final.droppedDeliveries.byCallbackFailure)
        assertTrue(revision.diagnostics.isEmpty())
        val waiter = async(start = CoroutineStart.UNDISPATCHED) { registration.unregister() }
        try {
            assertFalse(waiter.isCompleted)
        } finally {
            waiter.cancelAndJoin()
        }
    }

    // Verification: DEL-02
    // Verification: SES-08
    // Verification: UNR-06
    @Test
    fun terminalFreezeLeavesEnteredCallbackAndUnregisterIndependent() = runBlocking {
        val fixture = Fixture()
        val revision = fixture.revision()
        fixture.activate(revision)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failure = IllegalStateException("callback failed after terminal cutoff")
        val registration = fixture.output.register {
            entered.countDown()
            assertTrue(release.await(WAIT_SECONDS, TimeUnit.SECONDS), "Terminal callback was not released")
            assertContentEquals(byteArrayOf(6), it.toByteArray())
            throw failure
        }
        fixture.encode(revision, 6)
        val task = fixture.takeWorkerTask()
        val callback = CallbackWorker(task)
        try {
            assertTrue(entered.await(WAIT_SECONDS, TimeUnit.SECONDS), "Expected callback to enter before cutoff")
            val unregister = async(start = CoroutineStart.UNDISPATCHED) { registration.unregister() }
            revision.status = CaptureRevision.Status.Closed
            val final = fixture.freeze()
            yield()
            assertFalse(unregister.isCompleted)
            assertEquals(1L, final.committedFrameCount)
            release.countDown()
            callback.awaitCompletion()
            withTimeout(TIMEOUT) { unregister.await() }
            fixture.drain()
            assertEquals(final, fixture.output.stats.value)
            assertEquals(0L, final.droppedDeliveries.byCallbackFailure)
            assertTrue(revision.diagnostics.isEmpty())
        } finally {
            release.countDown()
            callback.awaitCompletion()
        }
    }

    // Verification: UNR-01
    // Verification: UNR-02
    // Verification: DEL-02
    @Test
    fun idleAndQueuedUnregisterProveSafetyBeforeThePhysicalWorkerRuns() = runBlocking {
        val fixture = Fixture()
        val oldEntries = mutableListOf<Long>()
        val idle = fixture.output.register { oldEntries += it.sequence }
        idle.unregisterBounded()
        idle.unregisterBounded()

        val revision = fixture.revision()
        fixture.activate(revision)
        val queued = fixture.output.register { oldEntries += it.sequence }
        fixture.encode(revision, 12)
        val oldTask = fixture.takeWorkerTask()
        queued.unregisterBounded()
        val received = mutableListOf<FrameSnapshot>()
        val successor = fixture.output.register { received += it.snapshot() }
        queued.unregisterBounded()
        oldTask.run()
        fixture.drain()
        assertTrue(oldEntries.isEmpty())
        assertTrue(received.isEmpty())

        fixture.encode(revision, 13)
        fixture.drain()
        assertEquals(listOf(FrameSnapshot(listOf(13), revision.info, JpegOptions(), 2L, 0L)), received)
        successor.unregisterBounded()
        assertEquals(1L, fixture.freeze().droppedDeliveries.byHandoffBusy)
    }


    private class Fixture(
        initialOptions: JpegOptions = JpegOptions(),
        initialNanos: Long = 0L,
        isAdmissionOpen: () -> Boolean = { true },
    ) {
        private val tasks = ArrayDeque<Runnable>()
        private val delayed = ArrayDeque<Wake>()
        private val geometry = mockk<CaptureGeometry>()
        private val rect = mockk<ImageRect>()
        private val size = mockk<ImageSize>()
        val clock = MutableElapsedRealtimeClock(initialNanos)
        var dispatchFailure: RejectedExecutionException? = null
        val hasWake: Boolean get() = delayed.isNotEmpty()
        val output = JpegOutput(
            initialOptions = initialOptions,
            worker = {
                val rejection = dispatchFailure
                dispatchFailure = null
                rejection?.let { failure -> throw failure }
                tasks.addLast(it)
            },
            schedule = { task, delayNanos ->
                val wake = Wake(task, delayNanos)
                delayed.addLast(wake)
                wake.future
            },
        ).also { it.attach(clock, isAdmissionOpen) }

        fun revision(parameters: ScreenCaptureParameters = ScreenCaptureParameters()): Revision {
            val info = mockk<CaptureOutputInfo>()
            every { info.parameters } returns parameters
            every { info.captureGeometry } returns geometry
            every { info.appliedSourceRect } returns rect
            every { info.finalImageSize } returns size
            return Revision(info)
        }

        fun activate(revision: Revision) {
            output.captureInputChanged(CaptureInputChange.Active(revision.token))
        }

        fun pause(imageContinuityLost: Boolean, frameRateChanged: Boolean) {
            output.captureInputChanged(
                CaptureInputChange.Paused(imageContinuityLost = imageContinuityLost, frameRateChanged = frameRateChanged),
            )
        }

        fun encode(
            revision: Revision,
            value: Int,
            options: JpegOutput.OptionsRevision = output.readOptionsRevision(),
        ): List<TransferredInputResult> =
            encode(revision, ImmutableEncodedPayload(arrayOf(byteArrayOf(value.toByte())), byteCount = 1), options)

        fun encode(
            revision: Revision,
            payload: ImmutableEncodedPayload,
            options: JpegOutput.OptionsRevision = output.readOptionsRevision(),
        ): List<TransferredInputResult> =
            report(revision, EncodingResult.Encoded(payload, encodeDurationNanos = 4L), options).also { receipts ->
                for (receipt in receipts) assertSame(EncodingInputSettlement.Settled, receipt)
            }

        fun report(
            revision: Revision,
            result: EncodingResult,
            options: JpegOutput.OptionsRevision = output.readOptionsRevision(),
        ): List<TransferredInputResult> {
            val receipts = mutableListOf<TransferredInputResult>()
            output.handleEncodingResult(revision.token, options, result) { receipts += it }
            return receipts
        }

        fun takeWake(): Wake = delayed.removeFirst().also {
            assertEquals(0, delayed.size, "Duplicate pending wake")
        }

        fun takeWorkerTask(): Runnable = tasks.removeFirst()

        fun drain() {
            while (tasks.isNotEmpty()) tasks.removeFirst().run()
        }

        fun freeze(): JpegEncoderStats {
            output.cutoff()
            drain()
            return output.stats.value
        }
    }

    private class Revision(val info: CaptureOutputInfo) {
        var status = CaptureRevision.Status.Active
        val diagnostics = mutableListOf<Diagnostic>()
        val failures = mutableListOf<Pair<ScreenCaptureProblem, Throwable?>>()
        val token = mockk<CaptureRevision>().also { token ->
            every { token.outputInfo } returns info
            every { token.status } answers { status }
            every { token.reportDiagnostic(any(), any(), any(), any()) } answers {
                diagnostics += Diagnostic(firstArg(), secondArg(), arg(3))
            }
            every { token.reportFailure(any(), any()) } answers {
                failures += firstArg<ScreenCaptureProblem>() to secondArg<Throwable?>()
            }
        }
    }

    private data class Diagnostic(val source: String, val event: String, val cause: Throwable?)

    private class Wake(private val task: Runnable, val delayNanos: Long) {
        val future = FutureTask(task, Unit)

        fun run() {
            future.run()
            future.get(WAIT_SECONDS, TimeUnit.SECONDS)
        }

        fun runAlreadyDequeued() = task.run()
    }

    private class CallbackWorker(task: Runnable) {
        private val result = FutureTask(task, Unit)
        private val thread = Thread(result, "JpegOutputContractTest-Callback").apply {
            isDaemon = true
            start()
        }

        fun awaitCompletion() {
            try {
                result.get(WAIT_SECONDS, TimeUnit.SECONDS)
            } catch (failure: ExecutionException) {
                throw checkNotNull(failure.cause)
            } finally {
                thread.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))
            }
            assertFalse(thread.isAlive, "Callback worker did not terminate")
        }
    }

    private suspend fun JpegFrameRegistration.unregisterBounded() = withTimeout(TIMEOUT) { unregister() }

    private fun EncodedJpegFrame.snapshot() =
        FrameSnapshot(toByteArray().toList(), outputInfo, encoderOptions, sequence, outputTimestampElapsedRealtimeNanos)

    private data class FrameSnapshot(
        val bytes: List<Byte>,
        val outputInfo: CaptureOutputInfo,
        val options: JpegOptions,
        val sequence: Long,
        val timestampNanos: Long,
    )

    private companion object {
        const val WAIT_SECONDS = 5L
        val TIMEOUT = WAIT_SECONDS.seconds
    }
}
