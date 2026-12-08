package io.screenstream.capture.jpeg.internal.encoding.production

import io.screenstream.capture.jpeg.internal.encoding.NativeJpegProcess
import io.screenstream.capture.jpeg.internal.encoding.transaction.ManagedEncodedTransaction
import io.screenstream.capture.jpeg.internal.encoding.transaction.NativeEncodedTransaction
import java.nio.ByteBuffer

/**
 * Reconciles actual invocation exit with the wire result and managed settlement. Pending, unreadable, or
 * contradictory evidence makes classification unsafe. [NativeJpegProcess.newResultBlock] defines the wire layout.
 */
internal class NativeInvocationEvidenceCell {
    internal enum class CarrierSettlementState { NotEntered, Entered, Settled, SettlementFailed, }
    private enum class WireState { NotRead, Readable, Invalid, }

    private var invocationExitRecorded: Boolean = false
    private var invocationThrowable: Throwable? = null
    private var wireState: WireState = WireState.NotRead
    private var producedByteCountSlot: Long = NativeJpegProcess.NATIVE_RESULT_PENDING
    private var wireStatus: NativeJpegProcess.NativeWireStatus = NativeJpegProcess.NativeWireStatus.Unknown
    internal var carrierSettlementState: CarrierSettlementState = CarrierSettlementState.NotEntered
        private set

    internal var carrierSettlementFailure: Exception? = null
        private set

    internal fun markCarrierEntered() {
        check(carrierSettlementState == CarrierSettlementState.NotEntered)
        carrierSettlementState = CarrierSettlementState.Entered
    }

    /** Records one exit after carrier entry and saves the throwable even when the wire fields are unreadable. */
    internal fun recordInvocationExit(resultBlock: ByteBuffer, invocationThrowable: Throwable?) {
        check(!invocationExitRecorded)
        check(carrierSettlementState == CarrierSettlementState.Entered)
        invocationExitRecorded = true
        this.invocationThrowable = invocationThrowable
        wireState = try {
            if (!NativeJpegProcess.hasExactResultShape(resultBlock)) {
                WireState.Invalid
            } else {
                producedByteCountSlot = NativeJpegProcess.readProducedByteCount(resultBlock)
                wireStatus = NativeJpegProcess.readNativeWireStatus(resultBlock)
                WireState.Readable
            }
        } catch (_: Exception) {
            WireState.Invalid
        }
    }

    internal fun recordCarrierSettlement(settled: Boolean) {
        check((carrierSettlementState == CarrierSettlementState.NotEntered) || (carrierSettlementState == CarrierSettlementState.Entered))
        if (settled) {
            carrierSettlementState = CarrierSettlementState.Settled
        } else {
            carrierSettlementFailure = nativeJpegSettlementMismatch
            carrierSettlementState = CarrierSettlementState.SettlementFailed
        }
    }

    internal fun recordCarrierSettlementFailure(failure: Exception) {
        check((carrierSettlementState == CarrierSettlementState.NotEntered) || (carrierSettlementState == CarrierSettlementState.Entered))
        carrierSettlementFailure = failure
        carrierSettlementState = CarrierSettlementState.SettlementFailed
    }

    private fun threwRecordedAllocationError(transaction: NativeEncodedTransaction): Boolean {
        check(invocationExitRecorded)
        val thrownOutOfMemory = (invocationThrowable as? OutOfMemoryError) ?: return false
        return transaction.matchesRecordedAllocationError(thrownOutOfMemory)
    }

    /**
     * Requires a recorded exit, exact carrier settlement, and a closed or faulted producer consistent with its
     * recorded failure kind. The counts must satisfy `0 <= managed <= native <= Int.MAX_VALUE`. The managed count
     * covers bytes copied and appended, while the native count covers everything accepted by the writer.
     *
     * A normal return with an unfaulted producer can qualify for complete transfer with equal positive counts, or
     * for rejection or native exhaustion with zero managed bytes. A Java-throwable status qualifies as exhaustion
     * only with a recorded transaction resource fault and an actual [Exception] or the identical recorded allocation
     * [OutOfMemoryError]. Transaction commit or abort still follows classification.
     */
    internal fun classifyInvocationEvidence(transaction: NativeEncodedTransaction): NativeJpegDisposition.AfterProductionEntry {
        check(invocationExitRecorded)
        if (wireState != WireState.Readable || carrierSettlementState != CarrierSettlementState.Settled) {
            return NativeJpegDisposition.AfterProductionEntry.UnsafeInternalFailure
        }

        val nativeAcceptedByteCount = producedByteCountSlot
        val managedAcceptedByteCount = transaction.acceptedByteCount
        if (nativeAcceptedByteCount !in 0L..Int.MAX_VALUE.toLong() || managedAcceptedByteCount < 0 ||
            managedAcceptedByteCount.toLong() > nativeAcceptedByteCount
        ) {
            return NativeJpegDisposition.AfterProductionEntry.UnsafeInternalFailure
        }

        val transactionFailureKind = transaction.failureKind
        val producerCoherent = when (transaction.state) {
            ManagedEncodedTransaction.State.ProducerClosed -> transactionFailureKind == null
            ManagedEncodedTransaction.State.Faulted -> transactionFailureKind != null
            ManagedEncodedTransaction.State.Open,
            ManagedEncodedTransaction.State.Committed,
            ManagedEncodedTransaction.State.Aborted,
                -> false
        }
        if (!producerCoherent) return NativeJpegDisposition.AfterProductionEntry.UnsafeInternalFailure

        val throwable = invocationThrowable
        val thrownStorageOutOfMemory = threwRecordedAllocationError(transaction)
        return when (wireStatus) {
            NativeJpegProcess.NativeWireStatus.NativeTransferComplete ->
                if (throwable == null && transactionFailureKind == null && nativeAcceptedByteCount > 0L &&
                    managedAcceptedByteCount.toLong() == nativeAcceptedByteCount
                ) {
                    NativeJpegDisposition.AfterProductionEntry.CompleteTransfer
                } else {
                    NativeJpegDisposition.AfterProductionEntry.UnsafeInternalFailure
                }

            NativeJpegProcess.NativeWireStatus.SafeCompressorRejection ->
                if (throwable == null && transactionFailureKind == null && managedAcceptedByteCount == 0) {
                    NativeJpegDisposition.AfterProductionEntry.SafeCompressorRejection
                } else {
                    NativeJpegDisposition.AfterProductionEntry.UnsafeInternalFailure
                }

            NativeJpegProcess.NativeWireStatus.NativeOutOfMemory ->
                if (throwable == null && transactionFailureKind == null && managedAcceptedByteCount == 0) {
                    NativeJpegDisposition.AfterProductionEntry.ResourceExhausted
                } else {
                    NativeJpegDisposition.AfterProductionEntry.UnsafeInternalFailure
                }

            NativeJpegProcess.NativeWireStatus.JavaThrowable ->
                if (throwable != null && transactionFailureKind == ManagedEncodedTransaction.FailureKind.ResourceExhausted &&
                    (throwable is Exception || thrownStorageOutOfMemory)
                ) {
                    NativeJpegDisposition.AfterProductionEntry.ResourceExhausted
                } else {
                    NativeJpegDisposition.AfterProductionEntry.UnsafeInternalFailure
                }

            NativeJpegProcess.NativeWireStatus.InternalFailure,
            NativeJpegProcess.NativeWireStatus.Unknown,
                -> NativeJpegDisposition.AfterProductionEntry.UnsafeInternalFailure
        }
    }
}
