package io.screenstream.capture.internal.session

import io.screenstream.capture.encoder.EncoderInputFailure
import io.screenstream.capture.encoder.EncoderInputResult
import io.screenstream.capture.encoder.EncodingInputSettlement
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.encoder.TransferredInputResult
import io.screenstream.capture.internal.encoding.EncoderSessionOwner
import io.screenstream.capture.internal.encoding.EncodingInput
import io.screenstream.capture.internal.encoding.EncodingReconcileSubmission
import io.screenstream.capture.internal.session.production.SessionProductionRecord

/**
 * Correlates bounded encoding submissions, callbacks, and the exact input-loan phase.
 *
 * The coordinator decides currentness. Terminal freeze retains a detached read's exact production record and
 * loan for late settlement and discards other session-facing facts. A quarantined production correlation is retained
 * unchanged through freeze.
 *
 * Methods ending in `Locked` require the session gate. Preparation and transferred-input callbacks can arrive
 * before the enclosing call returns. Each callback and call return has separate correlation.
 */
internal class SessionEncodingLink(
    private val coordinator: SessionCoordinator,
    private val owner: EncoderSessionOwner,
) {
    internal class ReconcileRequest(
        internal val configRevision: Long,
        internal val layout: Rgba8888Layout,
    ) {
        internal var submissionReturned = false
        internal var callbackRecorded = false
    }

    internal class ReconcileFact(internal val request: ReconcileRequest, internal val failure: EncoderInputFailure?)

    /**
     * The acquisition request is also the callback identity for the transferred input.
     */
    internal class ProductionRequest(
        private val link: SessionEncodingLink,
        internal val record: SessionProductionRecord,
    ) : (TransferredInputResult) -> Unit {
        internal var phase: ProductionPhase = ProductionPhase.Acquiring
        internal var input: EncodingInput? = null
        internal var isEncodeSettlement: Boolean? = null
        internal var provisionalResult: TransferredInputResult? = null
        internal var provisionalDuplicate = false

        override fun invoke(result: TransferredInputResult) =
            link.coordinator.onTransferredInputResult(link, this, result)
    }

    internal class ProductionFact(internal val request: ProductionRequest, internal val result: TransferredInputResult)

    internal class QuarantinedProduction(internal val request: ProductionRequest?, internal val fact: ProductionFact?)

    internal enum class FactAdmission { Recorded, Provisional, MismatchOrDuplicate, Inert, }

    internal enum class SettlementAdmission { Recorded, CallbackWithoutTransfer, DuplicateCallback, Mismatch, }

    internal enum class ProductionPhase { Acquiring, Loaned, Settling, Transferred, Unresolved, }

    private var pendingReconcile: ReconcileRequest? = null
    private var reconcileFact: ReconcileFact? = null
    private var pendingProduction: ProductionRequest? = null
    private var productionFact: ProductionFact? = null
    private var productionQuarantine: QuarantinedProduction? = null

    internal fun prepareReconcileLocked(configRevision: Long, layout: Rgba8888Layout): ReconcileRequest {
        check((pendingReconcile == null) && (reconcileFact == null))
        return ReconcileRequest(configRevision, layout).also { pendingReconcile = it }
    }

    internal fun executeReconcile(request: ReconcileRequest): EncodingReconcileSubmission =
        owner.reconcileLayout(request.layout) { failure -> coordinator.onEncodingPreparationResult(this, request, failure) }

    internal fun recordReconcileSubmissionLocked(request: ReconcileRequest, submission: EncodingReconcileSubmission): Boolean {
        if ((pendingReconcile !== request) || (request.submissionReturned)) return false
        request.submissionReturned = true
        when (submission) {
            EncodingReconcileSubmission.Accepted -> if (request.callbackRecorded) pendingReconcile = null
            is EncodingReconcileSubmission.Rejected -> {
                if (request.callbackRecorded) return false
                pendingReconcile = null
            }
        }
        return true
    }

    internal fun recordReconcileCallbackLocked(request: ReconcileRequest, failure: EncoderInputFailure?): FactAdmission {
        if ((pendingReconcile !== request) || request.callbackRecorded || (reconcileFact != null)) {
            return FactAdmission.MismatchOrDuplicate
        }
        request.callbackRecorded = true
        reconcileFact = ReconcileFact(request, failure)
        if (request.submissionReturned) pendingReconcile = null
        return FactAdmission.Recorded
    }

    internal fun takeReconcileFactLocked(): ReconcileFact? = reconcileFact.also { reconcileFact = null }

    internal fun prepareProductionLocked(record: SessionProductionRecord): ProductionRequest {
        check(pendingProduction == null && productionFact == null)
        return ProductionRequest(this, record).also { pendingProduction = it }
    }

    internal fun executeAcquire(): EncoderInputResult = owner.acquireInput()

    internal fun recordAcquireReturnedLocked(request: ProductionRequest, result: EncoderInputResult): Boolean {
        if (pendingProduction !== request || request.phase != ProductionPhase.Acquiring) {
            return false
        }
        when (result) {
            is EncodingInput -> {
                request.input = result
                request.phase = ProductionPhase.Loaned
            }

            EncoderInputResult.Busy, is EncoderInputFailure -> {
                pendingProduction = null
            }
        }
        return true
    }

    internal fun beginSettlementLocked(
        record: SessionProductionRecord,
        input: EncodingInput,
        isEncodeSettlement: Boolean,
    ): ProductionRequest? {
        val request = loanedRequestLocked(record, input) ?: return null
        return beginPreparedSettlementLocked(request, isEncodeSettlement)
    }

    internal fun loanedRequestLocked(record: SessionProductionRecord, input: EncodingInput): ProductionRequest? {
        if (productionQuarantine != null || productionFact != null) return null
        val request = pendingProduction ?: return null
        if (request.record !== record || request.input !== input || request.phase != ProductionPhase.Loaned) return null
        return request
    }

    internal fun beginPreparedSettlementLocked(request: ProductionRequest, isEncodeSettlement: Boolean): ProductionRequest {
        request.isEncodeSettlement = isEncodeSettlement
        request.phase = ProductionPhase.Settling
        return request
    }

    internal fun abandonSettlementLocked(request: ProductionRequest) {
        request.provisionalResult = null
        request.provisionalDuplicate = false
        request.phase = ProductionPhase.Unresolved
    }

    /**
     * Joins a submit report only with its exact normal transfer. A thrown handback does not reach this method;
     * [abandonSettlementLocked] leaves the exact request unresolved.
     */
    internal fun recordSettlementOutcomeLocked(
        record: SessionProductionRecord,
        input: EncodingInput,
        result: EncodingInputSettlement,
    ): SettlementAdmission {
        val request = pendingProduction ?: return SettlementAdmission.Mismatch
        if (request.record !== record || request.input !== input || request.phase != ProductionPhase.Settling) {
            return SettlementAdmission.Mismatch
        }
        if (result === EncodingInputSettlement.Transferred && request.isEncodeSettlement != true) {
            return SettlementAdmission.Mismatch
        }

        val provisionalResult = request.provisionalResult
        request.provisionalResult = null
        return when (result) {
            EncodingInputSettlement.Transferred -> {
                request.phase = ProductionPhase.Transferred
                if (provisionalResult != null) publishProductionFactLocked(request, provisionalResult)
                if (request.provisionalDuplicate) SettlementAdmission.DuplicateCallback else SettlementAdmission.Recorded
            }

            is EncodingInputSettlement.Immediate -> {
                pendingProduction = null
                if (provisionalResult != null) SettlementAdmission.CallbackWithoutTransfer else SettlementAdmission.Recorded
            }
        }
    }

    internal fun recordProductionCallbackLocked(request: ProductionRequest, result: TransferredInputResult): FactAdmission {
        if (productionQuarantine != null) return FactAdmission.Inert
        if (pendingProduction !== request || request.isEncodeSettlement != true || productionFact != null) {
            return if (request.phase == ProductionPhase.Unresolved) FactAdmission.Inert else FactAdmission.MismatchOrDuplicate
        }
        return when (request.phase) {
            ProductionPhase.Settling -> {
                if (request.provisionalResult == null) {
                    request.provisionalResult = result
                } else {
                    request.provisionalDuplicate = true
                }
                FactAdmission.Provisional
            }

            ProductionPhase.Transferred -> {
                publishProductionFactLocked(request, result)
                FactAdmission.Recorded
            }

            ProductionPhase.Acquiring, ProductionPhase.Loaned -> FactAdmission.MismatchOrDuplicate
            ProductionPhase.Unresolved -> FactAdmission.Inert
        }
    }

    private fun publishProductionFactLocked(request: ProductionRequest, result: TransferredInputResult) {
        productionFact = ProductionFact(request, result)
        pendingProduction = null
    }

    internal fun takeProductionFactLocked(): ProductionFact? = productionFact.also { productionFact = null }

    internal val isProductionSlotFree: Boolean
        get() = (pendingProduction == null) && (productionFact == null)

    internal val hasUnresolvedHandback: Boolean
        get() = pendingProduction?.phase == ProductionPhase.Unresolved

    internal fun quarantineProductionLocked(): QuarantinedProduction =
        QuarantinedProduction(pendingProduction, productionFact).also { productionQuarantine = it }

    internal fun canFreezeTerminalLocked(
        preservedRecord: SessionProductionRecord?,
        preservedInput: EncodingInput?,
        quarantine: QuarantinedProduction? = null,
    ): Boolean {
        if ((preservedRecord == null) != (preservedInput == null)) return false
        if (productionQuarantine !== quarantine) return false
        if (quarantine != null) {
            return preservedRecord == null && pendingProduction === quarantine.request && productionFact === quarantine.fact
        }
        val request = pendingProduction
        if (request?.phase != ProductionPhase.Loaned) return preservedRecord == null
        return request.record === preservedRecord && request.input === preservedInput
    }

    internal fun freezeTerminalLocked() {
        pendingReconcile = null
        reconcileFact = null
        if (productionQuarantine != null) return
        productionFact = null
        if (pendingProduction?.phase != ProductionPhase.Loaned) {
            pendingProduction?.provisionalResult = null
            pendingProduction = null
        }
    }

}
