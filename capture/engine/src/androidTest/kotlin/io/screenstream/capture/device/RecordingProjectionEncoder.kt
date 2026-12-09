package io.screenstream.capture.device

import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.encoder.CaptureEncoder
import io.screenstream.capture.encoder.CaptureRevision
import io.screenstream.capture.encoder.EncoderInputEvents
import io.screenstream.capture.encoder.EncoderInputFailure
import io.screenstream.capture.encoder.EncoderInputResult
import io.screenstream.capture.encoder.EncoderSession
import io.screenstream.capture.encoder.EncodingInputSettlement
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.encoder.TransferredInputResult
import kotlinx.coroutines.CompletableDeferred
import java.nio.ByteBuffer

internal data class OwnedProjectionFrame(
    val rgba: ByteArray,
    val sequence: Long,
    val presentationTimeNs: Long,
    val outputInfo: CaptureOutputInfo,
)

/** Keeps one recent pixel copy and checks handback ordering across the entire run, even after log entries roll off. */
internal class RecordingProjectionEncoder(private val onFrame: () -> Unit) : CaptureEncoder, EncoderSession {
    private enum class Event { Prepare, BorrowAttempt, Loan, Submit, Discard, Cutoff, Close }

    private val gate = Any()
    private val pixelsGate = Any()
    private val recentEvents = ArrayDeque<String>()
    private val totals = LongArray(Event.entries.size)
    private val closed = CompletableDeferred<Unit>()
    private var firstViolation: String? = null
    private var attached = false
    private var carrierStorage: ByteBuffer? = null
    private var carrier: ByteBuffer? = null
    private var preparationEvents: EncoderInputEvents? = null
    private var borrowWaiting = false
    private var outstanding: Loan? = null
    private var returning: Loan? = null
    private var latest: OwnedProjectionFrame? = null
    private var frameObserver: ((OwnedProjectionFrame) -> Unit)? = null
    private var pixelRecordingFinished = false

    override fun createSession(isAdmissionOpen: () -> Boolean): EncoderSession = synchronized(gate) {
        check(!attached) { "The recorder belongs to one capture session" }
        attached = true
        this
    }

    override fun prepare(layout: Rgba8888Layout, events: EncoderInputEvents) {
        val (canPrepare, reusableStorage) = synchronized(gate) {
            record(Event.Prepare, "${layout.widthPx}x${layout.heightPx}")
            val open = isOpen()
            if (open) checkNoLoanForPreparation()
            val reusable = carrierStorage?.takeIf { open && it.capacity() >= layout.byteCount }
            if (open && reusable == null) {
                carrier = null
                carrierStorage = null
            }
            open to reusable
        }
        val storage = if (canPrepare) reusableStorage ?: ByteBuffer.allocateDirect(layout.byteCount) else null
        val failure = synchronized(gate) {
            if (storage != null && isOpen()) {
                checkNoLoanForPreparation()
                carrierStorage = storage
                carrier = storage.duplicate().apply { limit(layout.byteCount) }.slice()
                preparationEvents = events
                borrowWaiting = false
                null
            } else {
                EncoderInputFailure(ScreenCaptureProblem.InternalFailure)
            }
        }
        events.prepared(failure)
    }

    override fun tryBorrow(): EncoderInputResult = synchronized(gate) {
        record(Event.BorrowAttempt)
        if (!isOpen()) return EncoderInputResult.Busy
        if (outstanding != null) {
            borrowWaiting = true
            return EncoderInputResult.Busy
        }
        val prepared = checkNotNull(carrier) { "The Engine tried to borrow without a prepared layout" }
        prepared.clear()
        val loan = Loan(prepared, count(Event.Loan) + 1)
        outstanding = loan
        record(Event.Loan, "loan=${loan.id}")
        loan
    }

    override fun requestCutoff() {
        synchronized(gate) { record(Event.Cutoff) }
    }

    override fun requestClose() {
        synchronized(gate) {
            val unsettled = returning ?: outstanding
            if (unsettled != null) violation("Close arrived before loan ${unsettled.id} returned")
            record(Event.Close)
            carrier = null
            carrierStorage = null
            preparationEvents = null
            borrowWaiting = false
        }
        finishPixelRecording()
        closed.complete(Unit)
    }

    fun finishPixelRecording() = synchronized(pixelsGate) {
        pixelRecordingFinished = true
        latest = null
        frameObserver = null
    }

    /** The caller owns the returned pixel copy and can keep it across future submissions and shutdown. */
    fun frameAfter(sequence: Long): OwnedProjectionFrame? = synchronized(pixelsGate) {
        latest?.takeIf { it.sequence > sequence }?.let { it.copy(rgba = it.rgba.copyOf()) }
    }

    /** Reads the latest pixels synchronously. Only data independent of the reusable frame may escape [inspect]. */
    fun <T> inspectFrameAfter(sequence: Long, inspect: (OwnedProjectionFrame) -> T): T? = synchronized(pixelsGate) {
        latest?.takeIf { it.sequence > sequence }?.let(inspect)
    }

    /** Inspects each frame synchronously. The observer must leave the reusable pixels untouched. */
    fun observeFrames(observer: ((OwnedProjectionFrame) -> Unit)?) = synchronized(pixelsGate) {
        frameObserver = observer
    }

    suspend fun awaitClose() = closed.await()

    fun verifyClosed() = synchronized(gate) {
        check(firstViolation == null && count(Event.Cutoff) > 0L && count(Event.Close) == 1L &&
                outstanding == null && returning == null &&
                count(Event.Loan) == count(Event.Submit) + count(Event.Discard) &&
                recentEvents.lastOrNull()?.startsWith("Close") == true) {
            "Encoder shutdown did not settle exactly: ${describeEvents()}"
        }
    }

    fun describeEvents(): String = synchronized(gate) {
        val counts = Event.entries.joinToString { "$it=${count(it)}" }
        "$counts firstViolation=$firstViolation outstanding=${outstanding?.id} returning=${returning?.id}\n" +
                recentEvents.joinToString("\n")
    }

    private fun record(event: Event, details: String = "") {
        if (count(Event.Close) != 0L) violation("$event arrived after close")
        if (recentEvents.size == 192) recentEvents.removeFirst()
        recentEvents.addLast("$event ${System.nanoTime()} $details")
        totals[event.ordinal]++
    }

    private fun count(event: Event): Long = totals[event.ordinal]

    private fun isOpen(): Boolean = count(Event.Cutoff) == 0L && count(Event.Close) == 0L

    private fun checkNoLoanForPreparation() {
        check(outstanding == null && returning == null) { "A replacement layout arrived with an outstanding encoder loan" }
    }

    private fun violation(message: String) {
        if (firstViolation == null) firstViolation = message
    }

    private inline fun handBack(loan: Loan, event: Event, consume: (Long) -> Unit): EncodingInputSettlement.Immediate {
        val sequence = synchronized(gate) {
            record(event, "loan=${loan.id}")
            if (outstanding !== loan || returning != null) {
                violation(
                    "$event did not return the outstanding loan: returned=${loan.id} " +
                            "outstanding=${outstanding?.id} returning=${returning?.id}",
                )
                return EncodingInputSettlement.Settled
            }
            returning = loan
            count(event)
        }

        consume(sequence)
        val notify = synchronized(gate) {
            outstanding = null
            val events = preparationEvents.takeIf { borrowWaiting && isOpen() }
            borrowWaiting = false
            events
        }
        // Keep settlement visible to close until the availability callback also finishes.
        notify?.inputAvailable()
        synchronized(gate) { returning = null }
        return EncodingInputSettlement.Settled
    }

    private inner class Loan(buffer: ByteBuffer, val id: Long) : EncoderInputResult.Borrowed(buffer) {
        override fun discard(): EncodingInputSettlement.Immediate = handBack(this, Event.Discard) {}

        override fun submit(
            revision: CaptureRevision,
            presentationTimeNs: Long,
            onComplete: (TransferredInputResult) -> Unit,
        ): EncodingInputSettlement = handBack(this, Event.Submit) { sequence ->
            if (synchronized(gate) { isOpen() } && revision.status == CaptureRevision.Status.Active) {
                synchronized(pixelsGate) {
                    if (pixelRecordingFinished) return@handBack
                    val source = buffer.duplicate().apply { clear() }
                    val bytes = latest?.rgba?.takeIf { it.size == source.remaining() } ?: run {
                        latest = null
                        ByteArray(source.remaining())
                    }
                    source.get(bytes)
                    val frame = OwnedProjectionFrame(bytes, sequence, presentationTimeNs, revision.outputInfo)
                    latest = frame
                    frameObserver?.invoke(frame)
                }
                onFrame()
            }
        }
    }
}
