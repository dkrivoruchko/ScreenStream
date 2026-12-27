package io.screenstream.capture.internal.session

import io.screenstream.capture.internal.session.SinkCallbacks.ProductionRequest
import io.screenstream.capture.internal.session.frame.FrameRecord
import io.screenstream.capture.sink.BorrowResult
import io.screenstream.capture.sink.Handback
import io.screenstream.capture.sink.InputFailure
import io.screenstream.capture.sink.RgbaLoan

/**
 * One production from lender reservation through exact completion consumption. The session gate protects
 * all transitions. Physical loan ownership survives terminal freeze until a matching normal handback.
 */
internal class SinkFrameSlot(private val callbacks: SinkCallbacks) {
    /** A null result specifically requests invalidation of this preparation. */
    internal class CompletionFact(
        internal val record: FrameRecord,
        internal val preparationId: PreparationId,
        internal val result: Handback.Immediate?,
    )

    internal class QuarantinedProduction(
        internal val request: ProductionRequest?,
        internal val record: FrameRecord?,
        internal val loan: RgbaLoan?,
        internal val completion: CompletionFact?,
    )

    internal enum class CompletionAdmission { Recorded, Provisional, MismatchOrDuplicate, Inert }
    internal enum class HandbackAdmission { Recorded, CallbackWithoutDeferral, DuplicateCallback, Mismatch }
    private enum class Phase { Free, Borrowing, Loaned, ReturningLoan, Deferred, UnresolvedHandback }

    private var phase = Phase.Free
    private var request: ProductionRequest? = null
    private var preparationId: PreparationId? = null
    private var record: FrameRecord? = null
    private var loan: RgbaLoan? = null
    private var completion: CompletionFact? = null
    private var duplicateEarlyReport = false
    private var quarantine: QuarantinedProduction? = null

    internal val isFreeLocked: Boolean get() = phase == Phase.Free && quarantine == null
    internal val hasUnresolvedHandbackLocked: Boolean get() = phase == Phase.UnresolvedHandback

    // Broken correlation cannot prove that the read's loan was returned.
    internal val mayHoldLoanLocked: Boolean get() = quarantine != null || phase == Phase.Borrowing || loan != null

    internal fun reserveBorrowLocked(
        record: FrameRecord,
        preparationId: PreparationId,
        readGrantTimeNs: Long,
    ): ProductionRequest {
        check(isFreeLocked && record.configRevision == preparationId.configRevision)
        val request = ProductionRequest(callbacks, record.captureRevision, readGrantTimeNs)
        this.request = request
        this.record = record
        this.preparationId = preparationId
        phase = Phase.Borrowing
        return request
    }

    internal fun recordBorrowResultLocked(request: ProductionRequest, result: BorrowResult): Boolean {
        if (this.request !== request || phase != Phase.Borrowing) return false
        when (result) {
            is RgbaLoan -> {
                loan = result
                phase = Phase.Loaned
            }

            BorrowResult.Busy, is InputFailure -> clearLocked()
        }
        return true
    }

    internal fun requestForLoanLocked(record: FrameRecord, loan: RgbaLoan): ProductionRequest? {
        if (quarantine != null || phase != Phase.Loaned || this.record !== record || this.loan !== loan) return null
        return request
    }

    internal fun tryBeginHandbackLocked(record: FrameRecord, loan: RgbaLoan, submit: Boolean): ProductionRequest? {
        val request = requestForLoanLocked(record, loan) ?: return null
        return beginHandbackLocked(request, submit)
    }

    internal fun beginHandbackLocked(request: ProductionRequest, submit: Boolean): ProductionRequest {
        check(this.request === request && phase == Phase.Loaned && quarantine == null)
        request.reserveHandbackLocked(submit)
        phase = Phase.ReturningLoan
        return request
    }

    internal fun markHandbackUnresolvedLocked(request: ProductionRequest) {
        check(this.request === request && phase == Phase.ReturningLoan)
        completion = null
        duplicateEarlyReport = false
        phase = Phase.UnresolvedHandback
    }

    /**
     * An early report settles work only after `submit` returns [Handback.Deferred]. An early report paired
     * with an immediate return flags a protocol violation. A throw goes through [markHandbackUnresolvedLocked].
     */
    internal fun recordHandbackReturnLocked(
        record: FrameRecord,
        loan: RgbaLoan,
        result: Handback,
    ): HandbackAdmission {
        if (this.record !== record || this.loan !== loan || phase != Phase.ReturningLoan) return HandbackAdmission.Mismatch
        return when (result) {
            Handback.Deferred -> {
                if (request?.isSubmitReserved != true) return HandbackAdmission.Mismatch
                this.loan = null
                phase = Phase.Deferred
                if (duplicateEarlyReport) HandbackAdmission.DuplicateCallback else HandbackAdmission.Recorded
            }

            is Handback.Immediate -> {
                val hadEarlyReport = completion != null
                clearLocked()
                if (hadEarlyReport) HandbackAdmission.CallbackWithoutDeferral else HandbackAdmission.Recorded
            }
        }
    }

    internal fun recordCompletionLocked(request: ProductionRequest, result: Handback.Immediate?): CompletionAdmission {
        if (quarantine != null) return CompletionAdmission.Inert
        if (this.request !== request) return CompletionAdmission.MismatchOrDuplicate
        when (phase) {
            Phase.UnresolvedHandback -> return CompletionAdmission.Inert
            Phase.ReturningLoan -> {
                if (!request.isSubmitReserved) return CompletionAdmission.MismatchOrDuplicate
                if (completion != null) {
                    duplicateEarlyReport = true
                    return CompletionAdmission.Provisional
                }
            }

            Phase.Deferred -> if (completion != null) return CompletionAdmission.MismatchOrDuplicate
            Phase.Free, Phase.Borrowing, Phase.Loaned -> return CompletionAdmission.MismatchOrDuplicate
        }
        completion = CompletionFact(checkNotNull(record), checkNotNull(preparationId), result)
        return if (phase == Phase.Deferred) CompletionAdmission.Recorded else CompletionAdmission.Provisional
    }

    internal fun takeCompletionFactLocked(): CompletionFact? {
        if (phase != Phase.Deferred || quarantine != null) return null
        val pendingCompletion = completion ?: return null
        clearLocked()
        return pendingCompletion
    }

    internal fun quarantineProductionLocked(): QuarantinedProduction =
        QuarantinedProduction(request, record, loan, completion).also { quarantine = it }

    internal fun canFreezeTerminalLocked(
        preservedRecord: FrameRecord?,
        preservedLoan: RgbaLoan?,
        quarantine: QuarantinedProduction? = null,
    ): Boolean {
        if ((preservedRecord == null) != (preservedLoan == null) || this.quarantine !== quarantine) return false
        if (quarantine != null) {
            return preservedRecord == null && request === quarantine.request && record === quarantine.record &&
                    loan === quarantine.loan && completion === quarantine.completion
        }
        if (phase != Phase.Loaned) return preservedRecord == null
        return record === preservedRecord && loan === preservedLoan
    }

    internal fun freezeTerminalLocked() {
        // An outstanding read can still return for discard. A throw keeps the physical slot unresolved.
        if (quarantine == null && !mayHoldLoanLocked) clearLocked()
    }

    private fun clearLocked() {
        phase = Phase.Free
        request = null
        record = null
        preparationId = null
        loan = null
        completion = null
        duplicateEarlyReport = false
    }
}
