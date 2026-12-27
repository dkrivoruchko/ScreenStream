package io.screenstream.capture.jpeg.internal

import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.sink.BorrowResult
import io.screenstream.capture.sink.CaptureInputChange
import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.sink.FrameSubmission
import io.screenstream.capture.sink.Handback
import io.screenstream.capture.sink.InputFailure
import io.screenstream.capture.sink.Rgba8888Layout
import io.screenstream.capture.sink.RgbaLoan
import io.screenstream.capture.sink.RgbaPreparation
import io.screenstream.capture.sink.RgbaSession
import java.nio.ByteBuffer

/**
 * One direct buffer can stay with the worker for encoding or a later quality change. The other
 * can be on loan to the engine or hold a pending frame. Either use fills the single loan slot,
 * so another borrow returns [BorrowResult.Busy] even if a buffer is free.
 */
internal class JpegSession(private val state: JpegEncoderState) : RgbaSession {
    private class InputBuffers(val layout: Rgba8888Layout) {
        val first: ByteBuffer = ByteBuffer.allocateDirect(layout.byteCount)
        val second: ByteBuffer = ByteBuffer.allocateDirect(layout.byteCount)
    }

    private val gate = state.gate
    private var workerStartClaimed = false
    private var pendingPreparation: RgbaPreparation? = null
    private var installedPreparation: RgbaPreparation? = null
    private var inputBuffers: InputBuffers? = null
    private var availabilitySignalPending = false
    private var loanOutstanding = false
    private var pendingInput: RgbaInput? = null
    private var retainedInput: RgbaInput? = null

    private var activeRevision: CaptureRevision? = null

    // Keep the latest known revision across pauses for failure reports and stale counts, even after it becomes obsolete.
    private var lastRevision: CaptureRevision? = null
    private var lastOutputInfo: CaptureOutputInfo? = null
    private var continuityToken = Any()

    override fun prepare(input: RgbaPreparation) {
        val shouldStartWorker = synchronized(gate) {
            if (!state.isAdmissionOpenLocked()) return@synchronized false
            // The engine waits for ready or reject before requesting another layout.
            check(pendingPreparation == null)
            installedPreparation = null
            availabilitySignalPending = false
            pendingPreparation = input
            if (workerStartClaimed) {
                gate.notifyAll()
                return
            }
            workerStartClaimed = true
            true
        }
        if (!shouldStartWorker) {
            input.reject(admissionClosedFailure())
            return
        }
        try {
            Thread(JpegWorker(state, this), "ScreenCaptureJpeg").start()
        } catch (failure: OutOfMemoryError) {
            handleWorkerStartFailure(input, InputFailure(ScreenCaptureProblem.ResourceExhausted, failure))
        } catch (failure: Exception) {
            handleWorkerStartFailure(input, InputFailure(ScreenCaptureProblem.InternalFailure, failure))
        }
    }

    private fun handleWorkerStartFailure(preparation: RgbaPreparation, failure: InputFailure) {
        synchronized(gate) { workerStartClaimed = false }
        rejectPreparation(preparation, failure)
    }

    internal fun nextPreparationLocked(): RgbaPreparation? = if (loanOutstanding) null else pendingPreparation

    /** Called between encodes after the worker releases incompatible bitmap storage. */
    internal fun prepareOnWorker(preparation: RgbaPreparation) {
        val layout = preparation.layout
        val reusableBuffers: InputBuffers?
        // Cutoff can reject this preparation during bitmap retirement. Recheck its identity
        // and admission before allocating a replacement.
        val canPrepare = synchronized(gate) {
            if (pendingPreparation !== preparation) return
            check(!loanOutstanding)
            if (inputBuffers?.layout?.hasSameDimensionsAs(layout) == false) {
                inputBuffers = null
                pendingInput = null
                retainedInput = null
            }
            reusableBuffers = inputBuffers
            state.isAdmissionOpenLocked()
        }
        if (!canPrepare) {
            rejectPreparation(preparation, admissionClosedFailure())
            return
        }
        val selectedBuffers = try {
            reusableBuffers ?: InputBuffers(layout)
        } catch (failure: OutOfMemoryError) {
            rejectPreparation(preparation, InputFailure(ScreenCaptureProblem.ResourceExhausted, failure))
            return
        } catch (failure: Exception) {
            rejectPreparation(preparation, InputFailure(ScreenCaptureProblem.InternalFailure, failure))
            return
        }

        // Clearing the pending slot claims the report before cutoff can reject it. Install the
        // buffers now because another preparation can start before ready returns.
        val canReportReady = synchronized(gate) {
            if (pendingPreparation !== preparation) return
            pendingPreparation = null
            if (!state.isAdmissionOpenLocked()) return@synchronized false
            inputBuffers = selectedBuffers
            installedPreparation = preparation
            true
        }
        if (canReportReady) preparation.ready { tryBorrow(preparation) } else preparation.reject(admissionClosedFailure())
    }

    private fun rejectPreparation(preparation: RgbaPreparation, failure: InputFailure) {
        synchronized(gate) {
            if (pendingPreparation !== preparation) return
            pendingPreparation = null
        }
        preparation.reject(failure)
    }

    private fun tryBorrow(preparation: RgbaPreparation): BorrowResult {
        val buffer: ByteBuffer
        val loanContinuityToken: Any
        synchronized(gate) {
            if (installedPreparation !== preparation || !state.isAdmissionOpenLocked()) return BorrowResult.Busy
            if (loanOutstanding || pendingInput != null) {
                availabilitySignalPending = true
                return BorrowResult.Busy
            }
            val buffers = checkNotNull(inputBuffers)
            buffer = if (buffers.first === retainedInput?.buffer) buffers.second else buffers.first
            loanContinuityToken = continuityToken
            availabilitySignalPending = false
            loanOutstanding = true
        }
        buffer.clear()
        return Loan(buffer, preparation, loanContinuityToken)
    }

    private inner class Loan(
        buffer: ByteBuffer,
        private val preparation: RgbaPreparation,
        private val loanContinuityToken: Any,
    ) : RgbaLoan(buffer) {
        private var returned = false

        override fun discard(): Handback.Immediate = handBack(null)

        override fun submit(frame: FrameSubmission): Handback =
            handBack(RgbaInput(buffer, preparation, FrameMetadata(frame.revision, frame.readGrantTimeNs, loanContinuityToken)))

        // Handback.Done settles the loan without waiting for encoding. A pending frame still
        // prevents another borrow until the worker takes it or the session drops it.
        private fun handBack(submittedInput: RgbaInput?): Handback.Immediate {
            val preparationToNotify = synchronized(gate) {
                if (returned) return InputFailure(ScreenCaptureProblem.InternalFailure)
                returned = true
                loanOutstanding = false
                if (submittedInput != null && installedPreparation === preparation && state.isAdmissionOpenLocked() &&
                    loanContinuityToken === continuityToken &&
                    submittedInput.metadata.revision.status == CaptureRevision.Status.Active
                ) {
                    // The first submission can establish the active revision before its notification arrives.
                    if (lastOutputInfo == null) {
                        activeRevision = submittedInput.metadata.revision
                        lastOutputInfo = submittedInput.metadata.revision.outputInfo
                    }
                    lastRevision = submittedInput.metadata.revision
                    buffer.clear()
                    pendingInput = submittedInput
                }
                gate.notifyAll()
                takeAvailabilitySignalLocked()
            }
            preparationToNotify?.inputAvailable()
            return Handback.Done
        }
    }

    // Notify this preparation outside the lock. Another borrow can return Busy before the call finishes.
    internal fun takeAvailabilitySignalLocked(): RgbaPreparation? {
        if (!availabilitySignalPending || loanOutstanding || pendingInput != null || !state.isAdmissionOpenLocked()) return null
        val preparation = installedPreparation ?: return null
        availabilitySignalPending = false
        return preparation
    }

    override fun onCaptureInputChanged(change: CaptureInputChange) {
        val nextContinuityToken = Any()
        val preparationToNotify = synchronized(gate) {
            if (!state.isAdmissionOpenLocked()) return
            when (change) {
                is CaptureInputChange.Paused -> {
                    activeRevision = null
                    // Repeated pauses must preserve any earlier break in image continuity.
                    if (change.imageContinuityLost) invalidateImageLocked(nextContinuityToken)
                }

                is CaptureInputChange.Active -> {
                    val outputInfo = change.revision.outputInfo
                    if (lastOutputInfo?.hasSameImageConfigurationAs(outputInfo) == false) {
                        invalidateImageLocked(nextContinuityToken)
                    }
                    lastOutputInfo = outputInfo
                    activeRevision = change.revision
                    lastRevision = change.revision
                }
            }
            gate.notifyAll()
            takeAvailabilitySignalLocked()
        }
        preparationToNotify?.inputAvailable()
    }

    private fun invalidateImageLocked(nextContinuityToken: Any) {
        continuityToken = nextContinuityToken
        lastOutputInfo = null
        pendingInput = null
        state.invalidateCachedJpegLocked()
        // Keep the retained buffer out of circulation while the worker may still be reading it.
    }

    // A pause can prevent reuse without invalidating the pixels. A revision can also become
    // obsolete before the pause arrives. Check the latest revision because a frame rate change
    // can leave pixels from an older revision usable. An unpublished success counts as stale
    // if the latest known revision is obsolete, even if a retry later publishes the same pixels.
    internal fun isImageStaleForStatsLocked(metadata: FrameMetadata): Boolean =
        metadata.continuityToken !== continuityToken || lastRevision?.status == CaptureRevision.Status.Obsolete

    // Obsolescence can precede a rate-only pause. Recheck compatibility with the new
    // active revision through canUseImageLocked before actually reusing the pixels.
    internal fun canScheduleResumeRetryLocked(metadata: FrameMetadata): Boolean =
        state.isAdmissionOpenLocked() && metadata.continuityToken === continuityToken &&
                (activeRevision == null || activeRevision?.status == CaptureRevision.Status.Obsolete)

    internal fun canUseImageLocked(metadata: FrameMetadata): Boolean {
        val destinationRevision = activeRevision ?: return false
        return state.isAdmissionOpenLocked() && metadata.continuityToken === continuityToken &&
                destinationRevision.status == CaptureRevision.Status.Active &&
                destinationRevision.outputInfo.hasSameImageConfigurationAs(metadata.revision.outputInfo)
    }

    /** Replacing the worker's retained input makes its old buffer available for another loan. */
    internal fun takePendingInputLocked(): RgbaInput? {
        val input = pendingInput ?: return null
        if (!canUseImageLocked(input.metadata)) return null
        pendingInput = null
        retainedInput = input
        return input
    }

    internal fun compatibleRetainedInputLocked(): RgbaInput? = retainedInput?.takeIf { canUseImageLocked(it.metadata) }

    internal fun releaseRetainedInput(input: RgbaInput) {
        synchronized(gate) {
            if (retainedInput === input) retainedInput = null
        }
    }

    internal fun reportWorkerFailure(failure: Throwable) {
        val revision: CaptureRevision?
        val preparation: RgbaPreparation?
        synchronized(gate) {
            revision = lastRevision
            preparation = pendingPreparation ?: installedPreparation
        }
        if (revision != null) {
            revision.reportSessionFailure(ScreenCaptureProblem.InternalFailure, failure)
        } else {
            preparation?.reportLayoutFailure(InputFailure(ScreenCaptureProblem.InternalFailure, failure))
        }
    }

    override fun requestCutoff() {
        val nextContinuityToken = Any()
        val unfinishedPreparation = synchronized(gate) {
            // Preserve obsolescence in the token before dropping the revision. A late encode
            // can then distinguish a stale image from a run that simply stopped.
            if (lastRevision?.status == CaptureRevision.Status.Obsolete) invalidateImageLocked(nextContinuityToken)
            if (!state.closeAdmissionLocked()) return
            installedPreparation = null
            availabilitySignalPending = false
            activeRevision = null
            lastRevision = null
            lastOutputInfo = null
            pendingInput = null
            // A late loan return or an unfinished encode still holds its own reference to the buffer.
            inputBuffers = null
            retainedInput = null
            pendingPreparation.also { pendingPreparation = null }
        }
        unfinishedPreparation?.reject(admissionClosedFailure())
    }

    override fun requestClose() = requestCutoff()

    private fun admissionClosedFailure(): InputFailure =
        InputFailure(ScreenCaptureProblem.InternalFailure, IllegalStateException("JPEG input admission closed"))
}
