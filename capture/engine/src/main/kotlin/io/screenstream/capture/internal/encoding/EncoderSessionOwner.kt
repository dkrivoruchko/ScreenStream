package io.screenstream.capture.internal.encoding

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
import io.screenstream.capture.internal.runtime.NonInlineDispatcher

/**
 * Admission result for reconciliation. This return and the preparation result can arrive in either order.
 */
internal sealed interface EncodingReconcileSubmission {
    data object Accepted : EncodingReconcileSubmission
    class Rejected(internal val cause: Throwable?) : EncodingReconcileSubmission
}

/** The exact encoder-owned RGBA loan held by the engine until a normal discard or encode return. */
internal typealias EncodingInput = EncoderInputResult.Borrowed

/**
 * Owns admission, exact preparation identity, and the engine-held input slot for one fixed encoder session.
 *
 * The plugin owns the prepared layout and its resources. [TrackedInput] releases the engine slot when discard or
 * submission returns normally, including a returned failure. [EncodingInputSettlement.Transferred] leaves physical
 * settlement with the plugin. Close dispatch requires a retirement request, normal cutoff return, no pending
 * preparation, and a free engine input slot. Logical termination can precede physical closure.
 */
internal class EncoderSessionOwner(
    private val encoderSession: EncoderSession,
    private val closeDispatcher: NonInlineDispatcher,
    private val requestControl: () -> Unit,
    private val onInputFailure: (Exception, ifCurrent: (() -> Unit) -> Unit) -> Unit,
) {
    private class Preparation

    private class InputReservation {
        var loan: EncodingInput? = null
        var handbackStarted = false
    }

    private enum class PrepareInvocation { Pending, Returned, Threw }

    private val gate = Any()
    private var currentPreparation: Preparation? = null
    private var pendingPreparation: Preparation? = null
    private var inputReservation: InputReservation? = null
    private var admissionClosed = false
    private var retirementRequested = false
    private var cutoffStarted = false
    private var cutoffFinished = false
    private var cutoffReturnedNormally = false
    private var terminalCloseClaimed = false

    /** Requires an empty input slot and no pending preparation. */
    internal fun reconcileLayout(
        layout: Rgba8888Layout,
        onPreparationResult: (EncoderInputFailure?) -> Unit,
    ): EncodingReconcileSubmission {
        val preparation = Preparation()
        synchronized(gate) {
            if (admissionClosed) return EncodingReconcileSubmission.Rejected(null)
            check((pendingPreparation == null) && (inputReservation == null))
            pendingPreparation = preparation
            currentPreparation = null
        }
        // An inline report or duplicate is provisional until prepare returns normally.
        val invocationGate = Any()
        var invocation = PrepareInvocation.Pending
        var resultRecorded = false
        var recordedFailure: EncoderInputFailure? = null
        var duplicateRecorded = false
        fun complete(failure: EncoderInputFailure?) {
            val shouldReportResult = synchronized(gate) {
                check(pendingPreparation === preparation)
                pendingPreparation = null
                if (!admissionClosed && failure == null) currentPreparation = preparation
                !admissionClosed
            }
            if (shouldReportResult) onPreparationResult(failure) else dispatchCloseRequestIfReady()
        }

        val events = object : EncoderInputEvents {
            override fun prepared(failure: EncoderInputFailure?) {
                val duplicate = synchronized(invocationGate) {
                    if (invocation == PrepareInvocation.Threw) return
                    val repeat = resultRecorded
                    resultRecorded = true
                    if (invocation == PrepareInvocation.Pending) {
                        if (repeat) duplicateRecorded = true else recordedFailure = failure
                        return
                    }
                    repeat
                }
                if (duplicate) reportDuplicate() else complete(failure)
            }

            fun reportDuplicate() = failed(IllegalStateException("Encoder reported preparation twice"))

            override fun inputAvailable() {
                if (synchronized(gate) { !admissionClosed && currentPreparation === preparation }) requestControl()
            }

            override fun failed(cause: Exception) {
                onInputFailure(cause) { admit ->
                    synchronized(gate) {
                        if (!admissionClosed && (currentPreparation === preparation || pendingPreparation === preparation)) admit()
                    }
                }
            }
        }

        var returnedNormally = false
        val thrownFailure = try {
            encoderSession.prepare(layout, events)
            returnedNormally = true
            null
        } catch (failure: Exception) {
            EncoderInputFailure(ScreenCaptureProblem.InternalFailure, failure)
        } finally {
            if (!returnedNormally) {
                synchronized(invocationGate) {
                    invocation = PrepareInvocation.Threw
                    recordedFailure = null
                }
            }
        }
        if (thrownFailure != null) {
            complete(thrownFailure)
            return EncodingReconcileSubmission.Accepted
        }

        val (failure, duplicate) = synchronized(invocationGate) {
            invocation = PrepareInvocation.Returned
            if (!resultRecorded) return EncodingReconcileSubmission.Accepted
            recordedFailure to duplicateRecorded
        }
        if (duplicate) events.reportDuplicate()
        complete(failure)
        return EncodingReconcileSubmission.Accepted
    }

    internal fun acquireInput(): EncoderInputResult {
        val reservation = synchronized(gate) {
            if (admissionClosed) return EncoderInputResult.Busy
            check(inputReservation == null && currentPreparation != null)
            InputReservation().also { inputReservation = it }
        }
        val acquired = try {
            encoderSession.tryBorrow()
        } catch (failure: Exception) {
            releaseInputSlot(reservation)
            throw failure
        }
        return when (acquired) {
            is EncodingInput -> {
                synchronized(gate) { reservation.loan = acquired }
                TrackedInput(reservation, acquired)
            }

            else -> {
                releaseInputSlot(reservation)
                acquired
            }
        }
    }

    internal fun notifyCaptureInputChanged(change: CaptureInputChange): Unit = encoderSession.onCaptureInputChanged(change)

    /** Fences further layout preparation and borrowing. Plugin cutoff follows outside the session gates. */
    internal fun closeAdmission() {
        synchronized(gate) { admissionClosed = true }
    }

    /**
     * Returns false while another caller is running the sole cutoff attempt. The caller performing cutoff can resume
     * terminal processing after a normal return or a caught [Exception]. Dispatching close requires a normal cutoff
     * return.
     */
    internal fun tryFinishCutoffAttempt(): Boolean {
        synchronized(gate) {
            if (cutoffStarted) return cutoffFinished
            admissionClosed = true
            cutoffStarted = true
        }
        val established = try {
            encoderSession.requestCutoff()
            true
        } catch (_: Exception) {
            false
        }
        synchronized(gate) {
            cutoffReturnedNormally = established
            cutoffFinished = true
        }
        return true
    }

    internal fun retire() {
        if (!tryFinishCutoffAttempt()) return
        synchronized(gate) { retirementRequested = true }
        dispatchCloseRequestIfReady()
    }

    private fun releaseInputSlot(reservation: InputReservation) {
        synchronized(gate) {
            check(inputReservation === reservation)
            reservation.loan = null
            inputReservation = null
        }
        dispatchCloseRequestIfReady()
    }

    private fun dispatchCloseRequestIfReady() {
        synchronized(gate) {
            if (!retirementRequested || !cutoffReturnedNormally || terminalCloseClaimed || pendingPreparation != null || inputReservation != null) return
            terminalCloseClaimed = true
        }
        try {
            closeDispatcher.tryDispatch {
                try {
                    encoderSession.requestClose()
                } catch (_: Exception) {
                    // Physical close is separate from the already settled logical terminal result.
                }
            }
        } catch (_: Exception) {
            // A dispatch failure supplies no physical closure receipt and does not authorize retry.
        }
    }

    /**
     * Preserves the exact borrowed buffer reference. A throwing submission or discard leaves the slot reserved.
     */
    private inner class TrackedInput(
        private val reservation: InputReservation,
        private val delegate: EncodingInput,
    ) : EncodingInput(delegate.buffer) {
        override fun discard(): EncodingInputSettlement.Immediate = handBack { delegate.discard() }

        override fun submit(
            revision: CaptureRevision,
            presentationTimeNs: Long,
            onComplete: (TransferredInputResult) -> Unit,
        ): EncodingInputSettlement = handBack { delegate.submit(revision, presentationTimeNs, onComplete) }

        private inline fun <T : EncodingInputSettlement> handBack(invoke: () -> T): T {
            synchronized(gate) {
                check(inputReservation === reservation && reservation.loan === delegate && !reservation.handbackStarted)
                reservation.handbackStarted = true
            }
            return invoke().also { releaseInputSlot(reservation) }
        }
    }
}
