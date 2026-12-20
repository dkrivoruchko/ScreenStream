package io.screenstream.capture.sink

import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.ScreenCaptureProblem
import kotlinx.coroutines.CompletableDeferred
import java.nio.ByteBuffer

/** Pixels are reused under the recorder lock. Call [copyPixels] before retaining a frame beyond inspection. */
internal data class RecordedProjectionFrame(
    val rgba: ByteArray,
    val sequence: Long,
    val readGrantTimeNs: Long,
    val outputInfo: CaptureOutputInfo,
) {
    fun copyPixels(reuse: ByteArray? = null): RecordedProjectionFrame =
        copy(rgba = reuse?.takeIf { it.size == rgba.size }?.let { rgba.copyInto(it) } ?: rgba.copyOf())
}

/** Records active pixels and tracks exact loan settlement even after the bounded event log rolls over. */
internal class RecordingProjectionSink(private val onFrame: () -> Unit) : RgbaSink, RgbaSession {
    private companion object {
        const val EVENT_LIMIT = 192
    }

    private enum class Event { InputChanged, Prepare, BorrowAttempt, Loan, Submit, Discard, Cutoff, Close }

    private val eventLock = Any()
    private val pixelLock = Any()
    private val recentEvents = ArrayDeque<String>()
    private val totals = LongArray(Event.entries.size)
    private val closed = CompletableDeferred<Unit>()
    private var firstViolation: String? = null
    private lateinit var admissionOpen: () -> Boolean
    private var storage: ByteBuffer? = null
    private var preparation: RgbaPreparation? = null
    private var outstanding: Loan? = null
    private var handbackInProgress = false
    private var latestFrame: RecordedProjectionFrame? = null
    private var frameObserver: ((RecordedProjectionFrame) -> Unit)? = null
    private var pixelRecordingFinished = false

    override fun attach(isAdmissionOpen: () -> Boolean): RgbaSession = synchronized(eventLock) {
        check(!::admissionOpen.isInitialized) { "The recorder belongs to one capture session" }
        admissionOpen = isAdmissionOpen
        this
    }

    override fun onCaptureInputChanged(change: CaptureInputChange) {
        synchronized(eventLock) { record(Event.InputChanged) }
    }

    override fun prepare(input: RgbaPreparation) {
        val layout = input.layout
        val (mayPrepare, reusable) = synchronized(eventLock) {
            record(Event.Prepare, "${layout.widthPx}x${layout.heightPx}")
            if (outstanding != null) violation("Preparation arrived during loan ${outstanding?.id}")
            preparation = null
            val open = isOpen() && outstanding == null
            if (open && (storage?.capacity() ?: 0) < layout.byteCount) storage = null
            open to storage
        }
        val available = if (mayPrepare) reusable ?: ByteBuffer.allocateDirect(layout.byteCount) else null
        val carrier = synchronized(eventLock) {
            if (available == null || !isOpen() || outstanding != null) return@synchronized null
            storage = available
            preparation = input
            available.duplicate().apply { limit(layout.byteCount) }.slice()
        }
        if (carrier == null) {
            input.reject(InputFailure(ScreenCaptureProblem.InternalFailure))
        } else {
            // A later preparation can have identical dimensions and even reuse this storage.
            input.ready { borrow(input, carrier) }
        }
    }

    private fun borrow(input: RgbaPreparation, carrier: ByteBuffer): BorrowResult = synchronized(eventLock) {
        record(Event.BorrowAttempt)
        // An already reserved borrow can enter after cutoff.
        if (!isOpen()) return BorrowResult.Busy
        if (preparation !== input || outstanding != null) {
            violation("Displaced lender or overlapping loan ${outstanding?.id}")
            return InputFailure(ScreenCaptureProblem.InternalFailure)
        }
        carrier.clear()
        val loan = Loan(carrier, input, count(Event.Loan) + 1)
        outstanding = loan
        record(Event.Loan, "loan=${loan.id}")
        loan
    }

    override fun requestCutoff() {
        val open = admissionOpen()
        synchronized(eventLock) {
            if (open) violation("Cutoff arrived with admission open")
            record(Event.Cutoff)
        }
    }

    override fun requestClose() {
        synchronized(eventLock) {
            if (outstanding != null) violation("Close arrived before loan ${outstanding?.id} returned")
            record(Event.Close)
            storage = null
            preparation = null
        }
        finishPixelRecording()
        closed.complete(Unit)
    }

    fun finishPixelRecording() = synchronized(pixelLock) {
        pixelRecordingFinished = true
        latestFrame = null
        frameObserver = null
    }

    /** Only the sequence and independently copied data may escape the reusable frame. */
    fun <T> inspectFrameAfter(sequence: Long, inspect: (RecordedProjectionFrame) -> T): T? = synchronized(pixelLock) {
        latestFrame?.takeIf { it.sequence > sequence }?.let(inspect)
    }

    /** Inspects every recording synchronously, even when the next one replaces it before a checkpoint. */
    fun observeFrames(observer: ((RecordedProjectionFrame) -> Unit)?) = synchronized(pixelLock) {
        frameObserver = observer
    }

    suspend fun awaitClose() = closed.await()

    fun verifyClosed() = synchronized(eventLock) {
        check(
            firstViolation == null && count(Event.Cutoff) == 1L && count(Event.Close) == 1L &&
                    outstanding == null && !handbackInProgress && count(Event.Loan) == count(Event.Submit) + count(Event.Discard)
        ) { "Sink shutdown did not settle exactly: ${describeEvents()}" }
    }

    fun describeEvents(): String = synchronized(eventLock) {
        val counts = Event.entries.joinToString { "$it=${count(it)}" }
        "$counts firstViolation=$firstViolation outstanding=${outstanding?.id} returning=$handbackInProgress\n" +
                recentEvents.joinToString("\n")
    }

    private fun record(event: Event, details: String = "") {
        if (count(Event.Close) != 0L) violation("$event arrived after close")
        if (recentEvents.size == EVENT_LIMIT) recentEvents.removeFirst()
        recentEvents.addLast("$event ${System.nanoTime()} $details")
        totals[event.ordinal]++
    }

    private fun count(event: Event): Long = totals[event.ordinal]

    private fun isOpen(): Boolean = count(Event.Cutoff) == 0L && count(Event.Close) == 0L

    private fun violation(message: String) {
        if (firstViolation == null) firstViolation = message
    }

    private inline fun handBack(loan: Loan, event: Event, consume: (Long) -> Unit): Handback.Immediate {
        val sequence = synchronized(eventLock) {
            record(event, "loan=${loan.id}")
            if (outstanding !== loan || handbackInProgress) {
                violation("$event did not return outstanding loan ${outstanding?.id}: loan=${loan.id} returning=$handbackInProgress")
                return Handback.Done
            }
            handbackInProgress = true
            count(event)
        }
        consume(sequence)
        synchronized(eventLock) {
            outstanding = null
            handbackInProgress = false
        }
        return Handback.Done
    }

    private inner class Loan(buffer: ByteBuffer, private val input: RgbaPreparation, val id: Long) : RgbaLoan(buffer) {
        override fun discard(): Handback.Immediate = handBack(this, Event.Discard) {}

        override fun submit(frame: FrameSubmission): Handback = handBack(this, Event.Submit) { sequence ->
            val revision = frame.revision
            val size = revision.outputInfo.finalImageSize
            if (input.layout.widthPx != size.widthPx || input.layout.heightPx != size.heightPx) {
                synchronized(eventLock) { violation("Submitted loan $id for $size with an incompatible prepared layout") }
                return@handBack
            }
            if (!synchronized(eventLock) { isOpen() } || revision.status != CaptureRevision.Status.Active) return@handBack
            synchronized(pixelLock) {
                if (pixelRecordingFinished) return@handBack
                val source = buffer.duplicate().apply { clear() }
                val bytes = latestFrame?.rgba?.takeIf { it.size == source.remaining() } ?: run {
                    latestFrame = null
                    ByteArray(source.remaining())
                }
                source.get(bytes)
                val recorded = RecordedProjectionFrame(bytes, sequence, frame.readGrantTimeNs, revision.outputInfo)
                latestFrame = recorded
                frameObserver?.invoke(recorded)
            }
            onFrame()
        }
    }
}
