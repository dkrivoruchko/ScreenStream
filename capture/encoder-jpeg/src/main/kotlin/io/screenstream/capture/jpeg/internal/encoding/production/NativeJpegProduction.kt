package io.screenstream.capture.jpeg.internal.encoding.production

import io.screenstream.capture.jpeg.JpegOptions
import io.screenstream.capture.jpeg.internal.ElapsedRealtimeClock
import io.screenstream.capture.jpeg.internal.encoding.EncoderBackendState
import io.screenstream.capture.jpeg.internal.encoding.EncoderRuntime
import io.screenstream.capture.jpeg.internal.encoding.JpegEncodingInput
import io.screenstream.capture.jpeg.internal.encoding.NativeHealthCell
import io.screenstream.capture.jpeg.internal.encoding.NativeJpegFacade
import io.screenstream.capture.jpeg.internal.encoding.checkedJpegEncodeDurationNanos
import io.screenstream.capture.jpeg.internal.encoding.resources.isExactWritableDirectBuffer
import io.screenstream.capture.jpeg.internal.encoding.transaction.ManagedEncodedTransaction
import io.screenstream.capture.jpeg.internal.encoding.transaction.NativeEncodedTransaction
import io.screenstream.capture.jpeg.internal.storage.ImmutableEncodedPayload
import java.nio.ByteBuffer

internal val nativeJpegSettlementMismatch: RuntimeException =
    object : RuntimeException("Native JPEG ownership failed internally", null, false, false) {}

/**
 * Attempts carrier and transaction settlement before recording a normal or contained failure outcome.
 * [NativeInvocationEvidenceCell] reconciles invocation exit with the native writer and the managed copy.
 * Only a safely settled compressor rejection is eligible for the encoder owner's in-place Framework fallback.
 */
internal class NativeJpegProduction(
    override val runtime: EncoderRuntime,
    override val input: JpegEncodingInput,
    internal val transaction: NativeEncodedTransaction,
    private val jpegQuality: Int,
    internal val healthCell: NativeHealthCell,
    private val nativeJpeg: NativeJpegFacade,
) : JpegProductionAttempt() {
    private val invocationEvidence: NativeInvocationEvidenceCell = NativeInvocationEvidenceCell()
    internal val result: NativeJpegResult = NativeJpegResult(transaction)
    private var durationMeasurementAttempted: Boolean = false
    private var encodeDurationNanos: Long = 0L
    private var durationFailed: Boolean = false
    private var resultBlockSlot: ByteBuffer? = null

    init {
        require(input.carrier === runtime.carrier)
        require(jpegQuality in JpegOptions.QUALITY_RANGE)
    }

    internal val hasResultBlock: Boolean
        get() = resultBlockSlot != null

    override val hasRecordedResult: Boolean
        get() = result.isRecorded

    private fun allocateInvocationResultBlock(): ByteBuffer {
        check(resultBlockSlot == null)
        return nativeJpeg.newResultBlock().also { resultBlockSlot = it }
    }

    internal fun recordSkippedBeforeEntry(): NativeJpegResult = result.recordSkippedBeforeEntry()

    override fun execute(clock: ElapsedRealtimeClock) {
        check(!result.isRecorded)
        check(executeProduction(clock) === result)
    }

    override fun skipBeforeEntry() {
        check(!result.isRecorded)
        check(runtime.skipNativeBeforeEntry(this) === result)
    }

    override fun cleanupResources(cleanup: ResourceCleanupState.Failure) {
        settleProductionCarrier(
            input = input,
            discardReady = { runtime.discardNativeReadyInput(this) },
            releaseEntered = { runtime.releaseNativeCarrierAfterUse(this) },
            cleanup = cleanup,
        )
        cleanup.attempt { settleProducerTransaction(transaction) }
    }

    override fun detachTransactionPayload(): Exception? = try {
        with(result) {
            when (requireDisposition()) {
                NativeJpegDisposition.AfterProductionEntry.CompleteTransfer ->
                    check(transaction.detachCommittedPayload(checkNotNull(payload)))

                NativeJpegDisposition.AfterProductionEntry.SafeCompressorRejection,
                NativeJpegDisposition.AfterProductionEntry.ResourceExhausted,
                NativeJpegDisposition.AfterProductionEntry.UnsafeInternalFailure,
                    -> detachCommittedPayloadIfPresent(transaction)

                NativeJpegDisposition.SkippedBeforeEntry -> Unit
            }
        }
        null
    } catch (failure: Exception) {
        failure
    }

    /**
     * Samples the start after exact carrier entry, before input validation and result-block allocation. After
     * a normal or contained invocation exit, samples the finish after attempting producer close and carrier
     * settlement. Classification and transaction finalization follow.
     */
    private fun executeProduction(clock: ElapsedRealtimeClock): NativeJpegResult {
        val carrierBuffer = try {
            runtime.enterNativeCarrierUse(this)
        } catch (_: Exception) {
            return settlePreInvocationFailure(clock = clock, startedAtNanos = null)
        } ?: return settlePreInvocationFailure(clock = clock, startedAtNanos = null)
        invocationEvidence.markCarrierEntered()

        val startedAtNanos = try {
            clock.nowNanos()
        } catch (_: Exception) {
            return settlePreInvocationFailure(clock = clock, startedAtNanos = null)
        }

        if (!canInvokeNativeCompression(carrierBuffer)) {
            return settlePreInvocationFailure(clock = clock, startedAtNanos = startedAtNanos)
        }

        val resultBlock = try {
            allocateInvocationResultBlock()
        } catch (_: Exception) {
            return settlePreInvocationFailure(clock = clock, startedAtNanos = startedAtNanos)
        }

        var invocationThrowable: Throwable? = null
        try {
            nativeJpeg.compress(
                carrierBuffer = carrierBuffer,
                rgbaByteCount = runtime.layout.byteCount.toLong(),
                widthPx = runtime.layout.widthPx,
                heightPx = runtime.layout.heightPx,
                rowByteCount = runtime.layout.rowByteCount,
                quality = jpegQuality,
                sink = transaction.segmentSink,
                resultBlock = resultBlock,
            )
        } catch (failure: Exception) {
            invocationThrowable = failure
        } catch (failure: OutOfMemoryError) {
            if (!transaction.matchesRecordedAllocationError(failure)) throw failure
            invocationThrowable = failure
        }

        val evidence = invocationEvidence
        evidence.recordInvocationExit(resultBlock, invocationThrowable)
        val producerCloseFailure = try {
            transaction.closeSegmentSink()
            null
        } catch (failure: Exception) {
            failure
        }
        val carrierFailure = settleCarrier()
        recordEncodeDuration(clock, startedAtNanos)

        var invocationDisposition = if ((producerCloseFailure == null) && (carrierFailure == null)) {
            evidence.classifyInvocationEvidence(transaction)
        } else {
            NativeJpegDisposition.AfterProductionEntry.UnsafeInternalFailure
        }
        if (durationFailed) {
            invocationDisposition = NativeJpegDisposition.AfterProductionEntry.UnsafeInternalFailure
        }

        val productionDisposition = finalizeTransactionForDisposition(invocationDisposition)

        val payload = if (productionDisposition == NativeJpegDisposition.AfterProductionEntry.CompleteTransfer) {
            checkNotNull(transaction.committedPayload)
        } else {
            null
        }
        val recorded = result.recordOutcomeAfterProductionEntry(
            disposition = productionDisposition,
            resultBlock = resultBlockSlot,
            encodeDurationNanos = encodeDurationNanos,
            payload = payload,
        )
        check(recorded === result)
        return recorded
    }

    private fun settleCarrier(): Exception? {
        val evidence = invocationEvidence
        val settled = try {
            when (evidence.carrierSettlementState) {
                NativeInvocationEvidenceCell.CarrierSettlementState.NotEntered -> runtime.discardNativeReadyInput(this)
                NativeInvocationEvidenceCell.CarrierSettlementState.Entered -> runtime.releaseNativeCarrierAfterUse(this)
                NativeInvocationEvidenceCell.CarrierSettlementState.Settled -> return null
                NativeInvocationEvidenceCell.CarrierSettlementState.SettlementFailed ->
                    return evidence.carrierSettlementFailure ?: nativeJpegSettlementMismatch
            }
        } catch (failure: Exception) {
            evidence.recordCarrierSettlementFailure(failure)
            return failure
        }
        evidence.recordCarrierSettlement(settled)
        return if (settled) null else nativeJpegSettlementMismatch
    }

    private fun settlePreInvocationFailure(clock: ElapsedRealtimeClock, startedAtNanos: Long?): NativeJpegResult {
        settleCarrier()
        startedAtNanos?.let { recordEncodeDuration(clock, it) }
        abortTransaction()

        val disposition = NativeJpegDisposition.AfterProductionEntry.UnsafeInternalFailure
        val recorded = result.recordOutcomeAfterProductionEntry(
            disposition = disposition,
            resultBlock = resultBlockSlot,
            encodeDurationNanos = encodeDurationNanos,
            payload = null,
        )
        check(recorded === result)
        return recorded
    }

    /**
     * Complete transfer exposes a payload only after successful commit. Safe rejection and resource exhaustion
     * require clean abort. A failed commit can report exhaustion only after clean abort of a transaction with a
     * recorded resource fault.
     */
    private fun finalizeTransactionForDisposition(disposition: NativeJpegDisposition.AfterProductionEntry): NativeJpegDisposition.AfterProductionEntry {
        if (disposition != NativeJpegDisposition.AfterProductionEntry.CompleteTransfer) {
            val abortFailure = abortTransaction()
            if (abortFailure != null) {
                return NativeJpegDisposition.AfterProductionEntry.UnsafeInternalFailure
            }
            return disposition
        }

        val committed = try {
            transaction.commit()
        } catch (_: Exception) {
            false
        }
        if (committed) {
            return NativeJpegDisposition.AfterProductionEntry.CompleteTransfer
        }

        val abortFailure = abortTransaction()
        if (abortFailure != null) {
            return NativeJpegDisposition.AfterProductionEntry.UnsafeInternalFailure
        }

        val resourceExhausted = transaction.failureKind == ManagedEncodedTransaction.FailureKind.ResourceExhausted
        return if (resourceExhausted) {
            NativeJpegDisposition.AfterProductionEntry.ResourceExhausted
        } else {
            NativeJpegDisposition.AfterProductionEntry.UnsafeInternalFailure
        }
    }

    private fun abortTransaction(): Exception? = try {
        when (transaction.state) {
            ManagedEncodedTransaction.State.Open,
            ManagedEncodedTransaction.State.ProducerClosed,
            ManagedEncodedTransaction.State.Faulted,
                -> if (!transaction.abort()) return nativeJpegSettlementMismatch

            ManagedEncodedTransaction.State.Aborted -> Unit
            ManagedEncodedTransaction.State.Committed -> return nativeJpegSettlementMismatch
        }
        null
    } catch (failure: Exception) {
        failure
    }

    private fun recordEncodeDuration(clock: ElapsedRealtimeClock, startedAtNanos: Long) {
        check(!durationMeasurementAttempted)
        durationMeasurementAttempted = true
        try {
            encodeDurationNanos = checkedJpegEncodeDurationNanos(startedAtNanos, clock.nowNanos())
        } catch (_: Exception) {
            durationFailed = true
        }
    }

    private fun canInvokeNativeCompression(carrierBuffer: ByteBuffer): Boolean {
        val layout = runtime.layout
        return ((runtime.backendState is EncoderBackendState.NativeOnNativeCarrier) &&
                (healthCell.state == NativeHealthCell.State.Enabled) &&
                layout.isExactWritableDirectBuffer(carrierBuffer) &&
                (jpegQuality in JpegOptions.QUALITY_RANGE))
    }
}

internal sealed interface NativeJpegDisposition {
    enum class AfterProductionEntry : NativeJpegDisposition { CompleteTransfer, SafeCompressorRejection, ResourceExhausted, UnsafeInternalFailure, }

    data object SkippedBeforeEntry : NativeJpegDisposition
}

/**
 * Distinguishes cutoff before production entry from an entered attempt that fails before invoking JNI.
 * A successful result retains the exact committed payload across detachment from the transaction.
 */
internal class NativeJpegResult(internal val transaction: NativeEncodedTransaction) {
    private var dispositionSlot: NativeJpegDisposition? = null

    internal val isRecorded: Boolean
        get() = dispositionSlot != null

    internal var encodeDurationNanos: Long = 0L
        private set

    internal var payload: ImmutableEncodedPayload? = null
        private set

    internal fun requireDisposition(): NativeJpegDisposition = checkNotNull(dispositionSlot)

    internal fun recordOutcomeAfterProductionEntry(
        disposition: NativeJpegDisposition.AfterProductionEntry,
        resultBlock: ByteBuffer?,
        encodeDurationNanos: Long,
        payload: ImmutableEncodedPayload?,
    ): NativeJpegResult {
        check(dispositionSlot == null)
        require(encodeDurationNanos >= 0L)
        when (disposition) {
            NativeJpegDisposition.AfterProductionEntry.CompleteTransfer -> {
                check(resultBlock != null)
                check(transaction.state == ManagedEncodedTransaction.State.Committed)
                check(transaction.committedPayload === payload)
            }

            NativeJpegDisposition.AfterProductionEntry.SafeCompressorRejection -> {
                check((resultBlock != null) && (payload == null))
                check(transaction.state == ManagedEncodedTransaction.State.Aborted)
            }

            NativeJpegDisposition.AfterProductionEntry.ResourceExhausted -> {
                check(payload == null)
                check(transaction.state == ManagedEncodedTransaction.State.Aborted)
            }

            NativeJpegDisposition.AfterProductionEntry.UnsafeInternalFailure -> check(payload == null)
        }
        this.encodeDurationNanos = encodeDurationNanos
        this.payload = payload
        dispositionSlot = disposition
        return this
    }

    internal fun recordSkippedBeforeEntry(): NativeJpegResult {
        check(dispositionSlot == null)
        check(transaction.state == ManagedEncodedTransaction.State.Aborted)
        dispositionSlot = NativeJpegDisposition.SkippedBeforeEntry
        return this
    }
}
