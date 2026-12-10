package io.screenstream.capture.vnc.internal.capture

import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.encoder.CaptureInputChange
import io.screenstream.capture.encoder.CaptureRevision
import io.screenstream.capture.encoder.EncoderInputEvents
import io.screenstream.capture.encoder.EncoderInputFailure
import io.screenstream.capture.encoder.EncoderInputResult
import io.screenstream.capture.encoder.EncoderSession
import io.screenstream.capture.encoder.EncodingInputSettlement
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.encoder.TransferredInputResult
import io.screenstream.capture.vnc.MAX_RFB_DIMENSION
import io.screenstream.capture.vnc.VncFrameInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/** Owns the exact input loans and the two backing slots. The executor dispatches work without running it inline. */
internal class CaptureInputOwner(
    private val executor: Executor,
    private val allocate: (Int) -> ByteBuffer,
) : EncoderSession {
    private val gate = Any()
    private val publishedFrameInfo = MutableStateFlow<VncFrameInfo?>(null)
    private var engineAdmissionCheck: (() -> Boolean)? = null
    private var cutoffRequested = false

    private var slotLayout: Rgba8888Layout? = null
    private var slots = emptyList<Slot>()
    private var pendingPreparation: Preparation? = null
    private var currentPreparation: Preparation? = null
    private var activeRevision: CaptureRevision? = null
    private var latestFrame: StoredFrame? = null
    private var currentFrameInfo: VncFrameInfo? = null
    private var framePublicationScheduled = false
    private var generation = 0L
    private var sequence = 0L

    @get:JvmSynthetic
    internal val latestFrameInfo: StateFlow<VncFrameInfo?> = publishedFrameInfo.asStateFlow()

    @JvmSynthetic
    internal fun attach(isAdmissionOpen: () -> Boolean): EncoderSession = synchronized(gate) {
        check(engineAdmissionCheck == null) { "A VNC encoder belongs to one capture run" }
        engineAdmissionCheck = isAdmissionOpen
        this
    }

    override fun onCaptureInputChanged(change: CaptureInputChange) {
        val releasedLatestFrame = synchronized(gate) {
            if (!isAdmissionOpenLocked()) return
            val hadLatestFrame = latestFrame != null
            when (change) {
                is CaptureInputChange.Active -> {
                    val revision = change.revision
                    if (activeRevision === revision && revision.status == CaptureRevision.Status.Active) return
                    activeRevision = revision.takeIf { it.status == CaptureRevision.Status.Active }
                    val storedFrame = latestFrame
                    if (activeRevision != null && storedFrame != null &&
                        !storedFrame.isImageCompatibleWith(revision.outputInfo)
                    ) {
                        invalidateImageLocked()
                    }
                    currentFrameInfo = latestFrame?.takeIf { activeRevision != null && currentPreparation != null }
                        ?.newFrameInfo()
                }

                is CaptureInputChange.Paused -> {
                    activeRevision = null
                    currentFrameInfo = null
                    if (change.imageContinuityLost) invalidateImageLocked()
                }
            }
            hadLatestFrame && latestFrame == null
        }
        if (releasedLatestFrame) {
            signalInputAvailable()
            schedulePreparation()
        }
        scheduleFramePublication()
    }

    override fun prepare(layout: Rgba8888Layout, events: EncoderInputEvents) {
        val failure = synchronized(gate) {
            when {
                !isAdmissionOpenLocked() -> admissionClosedFailure()
                pendingPreparation != null -> internalFailure("VNC input preparation already pending")
                layout.widthPx > MAX_RFB_DIMENSION || layout.heightPx > MAX_RFB_DIMENSION -> {
                    EncoderInputFailure(ScreenCaptureProblem.InvalidRequest, IllegalArgumentException("Framebuffer exceeds RFB dimensions"))
                }

                else -> {
                    currentPreparation = null
                    activeRevision = null
                    currentFrameInfo = null
                    if (slotLayout?.hasSameDimensionsAs(layout) == false && latestFrame != null) invalidateImageLocked()
                    pendingPreparation = Preparation(layout, events)
                    null
                }
            }
        }
        if (failure != null) {
            events.prepared(failure)
            return
        }
        schedulePreparation()
        scheduleFramePublication()
    }

    override fun tryBorrow(): EncoderInputResult = synchronized(gate) {
        val preparation = currentPreparation
        if (preparation == null || !isAdmissionOpenLocked()) return EncoderInputResult.Busy
        val slot = slots.firstOrNull(::canLendLocked)
        if (slot == null) {
            preparation.inputWakePending = true
            return EncoderInputResult.Busy
        }
        slot.buffer.clear()
        Loan(slot, preparation).also { slot.loan = it }
    }

    @JvmSynthetic
    internal fun <T> withCurrentFramePixels(expectedFrame: VncFrameInfo, readPixels: (ByteBuffer) -> T): T? {
        val storedFrame = synchronized(gate) {
            val frame = latestFrame ?: return null
            if (expectedFrame !== currentFrameInfo ||
                activeRevision?.status != CaptureRevision.Status.Active || !isAdmissionOpenLocked()
            ) {
                return null
            }
            frame.slot.readPinCount++
            frame
        }
        return try {
            readPixels(storedFrame.slot.buffer.asReadOnlyBuffer())
        } finally {
            synchronized(gate) {
                storedFrame.slot.readPinCount--
                retireSlotsAfterCutoffLocked()
            }
            signalInputAvailable()
            schedulePreparation()
        }
    }

    override fun requestCutoff() {
        val cancelledPreparation = synchronized(gate) {
            if (cutoffRequested) return
            cutoffRequested = true
            currentPreparation = null
            activeRevision = null
            invalidateImageLocked()
            retireSlotsAfterCutoffLocked()
            pendingPreparation?.takeUnless { it.workerEntered }?.also { pendingPreparation = null }
        }
        cancelledPreparation?.events?.prepared(admissionClosedFailure())
        scheduleFramePublication()
    }

    // The Engine can close a created attachment directly if its own factory fails.
    override fun requestClose() = requestCutoff()

    private fun schedulePreparation() {
        val preparation = synchronized(gate) {
            val candidate = pendingPreparation ?: return
            if (candidate.workerScheduled) return
            if (slotLayout?.hasSameDimensionsAs(candidate.layout) != true) {
                slots = slots.filter { it.loan != null || it.readPinCount != 0 }
                if (slots.isNotEmpty()) return
                slotLayout = null
            } else if (slots.none(::canLendLocked)) {
                return
            }
            candidate.workerScheduled = true
            candidate
        }
        try {
            executor.execute { prepareOnWorker(preparation) }
        } catch (failure: RejectedExecutionException) {
            finishPreparation(preparation, EncoderInputFailure(ScreenCaptureProblem.InternalFailure, failure))
        }
    }

    private fun prepareOnWorker(preparation: Preparation) {
        val needsAllocation = synchronized(gate) {
            if (pendingPreparation !== preparation) return
            preparation.workerEntered = true
            if (isAdmissionOpenLocked()) slotLayout == null else null
        }
        if (needsAllocation == null) {
            finishPreparation(preparation, admissionClosedFailure())
            return
        }
        val newSlots = try {
            if (needsAllocation) allocateSlots(preparation.layout) else null
        } catch (failure: OutOfMemoryError) {
            finishPreparation(preparation, EncoderInputFailure(ScreenCaptureProblem.ResourceExhausted, failure))
            return
        } catch (failure: Exception) {
            finishPreparation(preparation, EncoderInputFailure(ScreenCaptureProblem.InternalFailure, failure))
            return
        }
        finishPreparation(preparation, null, newSlots)
    }

    private fun allocateSlots(layout: Rgba8888Layout): List<Slot>? {
        val first = allocateSlot(layout)
        if (!synchronized(gate) { isAdmissionOpenLocked() }) return null
        return listOf(first, allocateSlot(layout))
    }

    private fun allocateSlot(layout: Rgba8888Layout): Slot {
        val buffer = allocate(layout.byteCount)
        check(buffer.isDirect && !buffer.isReadOnly && buffer.capacity() == layout.byteCount) {
            "Invalid VNC direct RGBA backing"
        }
        return Slot(buffer)
    }

    private fun finishPreparation(preparation: Preparation, failure: EncoderInputFailure?, newSlots: List<Slot>? = null) {
        val result = synchronized(gate) {
            if (pendingPreparation !== preparation) return
            pendingPreparation = null
            if (!isAdmissionOpenLocked()) {
                admissionClosedFailure()
            } else if (failure != null) {
                failure
            } else {
                if (newSlots != null) slots = newSlots
                slotLayout = preparation.layout
                currentPreparation = preparation
                null
            }
        }
        preparation.events.prepared(result)
    }

    private fun settleLoan(
        loan: Loan,
        revision: CaptureRevision?,
        presentationTimeNs: Long,
    ): EncodingInputSettlement.Immediate {
        val result = synchronized(gate) {
            val slot = loan.slot
            if (slot.loan !== loan) return internalFailure("VNC input loan already returned")
            slot.loan = null
            val outcome = if (
                revision != null && revision === activeRevision && currentPreparation === loan.preparation &&
                revision.status == CaptureRevision.Status.Active && isAdmissionOpenLocked()
            ) {
                val outputInfo = revision.outputInfo
                val frameSize = outputInfo.finalImageSize
                val loanLayout = loan.preparation.layout
                if (frameSize.widthPx != loanLayout.widthPx || frameSize.heightPx != loanLayout.heightPx) {
                    internalFailure("VNC input dimensions do not match the current revision")
                } else {
                    val frame = StoredFrame(slot, outputInfo, presentationTimeNs, ++sequence, generation)
                    latestFrame = frame
                    currentFrameInfo = frame.newFrameInfo()
                    EncodingInputSettlement.Settled
                }
            } else {
                EncodingInputSettlement.Settled
            }
            retireSlotsAfterCutoffLocked()
            outcome
        }
        signalInputAvailable()
        schedulePreparation()
        scheduleFramePublication()
        return result
    }

    private fun signalInputAvailable() {
        val events = synchronized(gate) {
            val preparation = currentPreparation ?: return
            if (!preparation.inputWakePending || !isAdmissionOpenLocked() || slots.none(::canLendLocked)) return
            preparation.inputWakePending = false
            preparation.events
        }
        events.inputAvailable()
    }

    private fun scheduleFramePublication() {
        synchronized(gate) {
            if (framePublicationScheduled || publishedFrameInfo.value === currentFrameInfo) return
            framePublicationScheduled = true
        }
        try {
            executor.execute { publishFrameInfoOnWorker() }
        } catch (_: RejectedExecutionException) {
            // A failed notification cannot authorize pixels. A later state change can retry.
            synchronized(gate) { framePublicationScheduled = false }
        }
    }

    private fun publishFrameInfoOnWorker() {
        while (true) {
            val next = synchronized(gate) {
                if (publishedFrameInfo.value === currentFrameInfo) {
                    framePublicationScheduled = false
                    return
                }
                currentFrameInfo
            }
            publishedFrameInfo.value = next
        }
    }

    private fun canLendLocked(slot: Slot): Boolean =
        slot.loan == null && slot.readPinCount == 0 && latestFrame?.slot !== slot

    private fun isAdmissionOpenLocked(): Boolean = !cutoffRequested && engineAdmissionCheck?.invoke() == true

    private fun invalidateImageLocked() {
        latestFrame = null
        currentFrameInfo = null
        generation++
    }

    private fun retireSlotsAfterCutoffLocked() {
        if (cutoffRequested) slots = slots.filter { it.loan != null || it.readPinCount != 0 }
    }

    private fun admissionClosedFailure(): EncoderInputFailure = internalFailure("VNC input admission is closed")

    private fun internalFailure(message: String): EncoderInputFailure =
        EncoderInputFailure(ScreenCaptureProblem.InternalFailure, IllegalStateException(message))

    private inner class Loan(val slot: Slot, val preparation: Preparation) : EncoderInputResult.Borrowed(slot.buffer) {
        override fun discard(): EncodingInputSettlement.Immediate = settleLoan(this, null, 0L)

        override fun submit(
            revision: CaptureRevision,
            presentationTimeNs: Long,
            onComplete: (TransferredInputResult) -> Unit,
        ): EncodingInputSettlement = settleLoan(this, revision, presentationTimeNs)
    }

    private class Preparation(val layout: Rgba8888Layout, val events: EncoderInputEvents) {
        var workerScheduled = false
        var workerEntered = false
        var inputWakePending = false
    }

    private class Slot(val buffer: ByteBuffer) {
        var readPinCount = 0
        var loan: Loan? = null
    }

    private class StoredFrame(
        val slot: Slot,
        private val outputInfo: CaptureOutputInfo,
        private val presentationTimeNs: Long,
        private val sequence: Long,
        private val generation: Long,
    ) {
        fun newFrameInfo(): VncFrameInfo = VncFrameInfo(outputInfo, presentationTimeNs, sequence, generation)

        fun isImageCompatibleWith(other: CaptureOutputInfo): Boolean =
            outputInfo.finalImageSize == other.finalImageSize &&
                    outputInfo.captureGeometry == other.captureGeometry &&
                    outputInfo.appliedSourceRect == other.appliedSourceRect &&
                    outputInfo.parameters.copy(frameRate = other.parameters.frameRate) == other.parameters
    }
}
