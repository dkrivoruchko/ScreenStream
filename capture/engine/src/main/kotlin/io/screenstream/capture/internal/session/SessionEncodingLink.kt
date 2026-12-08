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
 * loan for late settlement and discards other session-facing facts.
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
        internal var callbackRecorded = false

        override fun invoke(result: TransferredInputResult) =
            link.coordinator.onTransferredInputResult(link, this, result)
    }

    internal class ProductionFact(internal val request: ProductionRequest, internal val result: TransferredInputResult)

    internal enum class FactAdmission { Recorded, MismatchOrDuplicate, }

    internal enum class ProductionPhase { Acquiring, Loaned, Settling, Transferred, }

    private var pendingReconcile: ReconcileRequest? = null
    private var reconcileFact: ReconcileFact? = null
    private var pendingProduction: ProductionRequest? = null
    private var productionFact: ProductionFact? = null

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
        if (pendingProduction !== request || request.phase != ProductionPhase.Acquiring || request.callbackRecorded) {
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
        val request = pendingProduction ?: return null
        if (request.record !== record || request.input !== input || request.phase != ProductionPhase.Loaned) return null
        request.isEncodeSettlement = isEncodeSettlement
        request.phase = ProductionPhase.Settling
        return request
    }

    /**
     * Only submit can transfer the loan. An immediate outcome can clear the request only before any
     * transferred-input callback was recorded.
     */
    internal fun recordSettlementReturnedLocked(record: SessionProductionRecord, input: EncodingInput, result: EncodingInputSettlement): Boolean {
        val request = pendingProduction ?: return false
        return !(request.record !== record || request.input !== input || request.phase != ProductionPhase.Settling) && when (result) {
            EncodingInputSettlement.Transferred -> {
                if (request.isEncodeSettlement != true) return false
                request.phase = ProductionPhase.Transferred
                if (request.callbackRecorded) pendingProduction = null
                true
            }

            is EncodingInputSettlement.Immediate -> {
                if (request.callbackRecorded) return false
                pendingProduction = null
                true
            }
        }
    }

    internal fun recordProductionCallbackLocked(request: ProductionRequest, result: TransferredInputResult): FactAdmission {
        if (pendingProduction !== request || request.isEncodeSettlement != true || request.callbackRecorded || productionFact != null ||
            request.phase != ProductionPhase.Settling && request.phase != ProductionPhase.Transferred
        ) {
            return FactAdmission.MismatchOrDuplicate
        }
        request.callbackRecorded = true
        productionFact = ProductionFact(request, result)
        if (request.phase == ProductionPhase.Transferred) pendingProduction = null
        return FactAdmission.Recorded
    }

    internal fun takeProductionFactLocked(): ProductionFact? = productionFact.also { productionFact = null }

    internal val isProductionSlotFree: Boolean
        get() = (pendingProduction == null) && (productionFact == null)

    internal fun canFreezeTerminalLocked(preservedRecord: SessionProductionRecord?, preservedInput: EncodingInput?): Boolean {
        if ((preservedRecord == null) != (preservedInput == null)) return false
        val request = pendingProduction
        if (request?.phase != ProductionPhase.Loaned) return preservedRecord == null
        return request.record === preservedRecord && request.input === preservedInput
    }

    internal fun freezeTerminalLocked(preservedRecord: SessionProductionRecord?, preservedInput: EncodingInput?) {
        check(canFreezeTerminalLocked(preservedRecord, preservedInput))
        pendingReconcile = null
        reconcileFact = null
        productionFact = null
        if (pendingProduction?.phase != ProductionPhase.Loaned) pendingProduction = null
    }

}
