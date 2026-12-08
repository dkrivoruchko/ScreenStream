package io.screenstream.capture.jpeg.internal.encoding

import io.mockk.every
import io.mockk.mockk
import io.screenstream.capture.jpeg.internal.encoding.production.NativeInvocationEvidenceCell
import io.screenstream.capture.jpeg.internal.encoding.production.NativeJpegDisposition.AfterProductionEntry
import io.screenstream.capture.jpeg.internal.encoding.production.NativeJpegDisposition.AfterProductionEntry.CompleteTransfer
import io.screenstream.capture.jpeg.internal.encoding.production.NativeJpegDisposition.AfterProductionEntry.ResourceExhausted
import io.screenstream.capture.jpeg.internal.encoding.production.NativeJpegDisposition.AfterProductionEntry.SafeCompressorRejection
import io.screenstream.capture.jpeg.internal.encoding.production.NativeJpegDisposition.AfterProductionEntry.UnsafeInternalFailure
import io.screenstream.capture.jpeg.internal.encoding.transaction.ManagedEncodedTransaction
import io.screenstream.capture.jpeg.internal.encoding.transaction.NativeEncodedTransaction
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals

internal class NativeInvocationEvidenceCellContractTest {
    // Verification: ENC-04
    @Test
    fun coherentCompleteTransferRequiresExactProducedAndCopiedCounts() {
        val exact = resultBlock(producedByteCount = 3L, wireStatus = 0L)

        assertEquals(CompleteTransfer, classify(exact, transaction(copiedBytes = 3)))
        assertEquals(UnsafeInternalFailure, classify(exact, transaction(copiedBytes = 2)))
        assertEquals(UnsafeInternalFailure, classify(exact, transaction(copiedBytes = 3, closeProducer = false)))
    }

    // Verification: ENC-04
    @Test
    fun coherentRejectionAndNativeExhaustionAllowNativeBytesButNoManagedCopy() {
        val statuses = listOf(1L to SafeCompressorRejection, 2L to ResourceExhausted)
        for ((wireStatus, expected) in statuses) {
            val label = "wire status $wireStatus"
            assertEquals(expected, classify(resultBlock(producedByteCount = 0L, wireStatus = wireStatus)), label)
            val withNativeBytes = resultBlock(producedByteCount = 17L, wireStatus = wireStatus)
            assertEquals(expected, classify(withNativeBytes), label)
            assertEquals(UnsafeInternalFailure, classify(withNativeBytes, transaction(copiedBytes = 1)), label)
        }
    }

    // Verification: ENC-04
    @Test
    fun thrownFailureOrUnrepresentableCountInvalidatesSafeRejection() {
        assertEquals(
            UnsafeInternalFailure,
            classify(resultBlock(producedByteCount = Int.MAX_VALUE.toLong() + 1L, wireStatus = 1L)),
        )
        assertEquals(
            UnsafeInternalFailure,
            classify(
                resultBlock(producedByteCount = 0L, wireStatus = 1L),
                thrown = IllegalStateException("compressor rejected with a Java throwable"),
            ),
        )
    }

    // Verification: ENC-04
    @Test
    fun javaThrowableRequiresOrdinaryExceptionOrExactTransactionOwnedOutOfMemory() {
        val ordinaryFailure = IllegalStateException("transaction storage failure")
        val ownedOutOfMemory = OutOfMemoryError("storage exhausted")
        val foreignOutOfMemory = OutOfMemoryError("storage exhausted")
        val block = resultBlock(producedByteCount = 0L, wireStatus = 4L)
        // Supply the existing named allocation fault without exhausting the test JVM.
        val transaction = mockk<NativeEncodedTransaction> {
            every { acceptedByteCount } returns 0
            every { state } returns ManagedEncodedTransaction.State.Faulted
            every { failureKind } returns ManagedEncodedTransaction.FailureKind.ResourceExhausted
            every { matchesRecordedAllocationError(any()) } answers {
                firstArg<OutOfMemoryError>() === ownedOutOfMemory
            }
        }

        assertEquals(ResourceExhausted, classify(block, transaction, thrown = ordinaryFailure))
        assertEquals(ResourceExhausted, classify(block, transaction, thrown = ownedOutOfMemory))
        assertEquals(UnsafeInternalFailure, classify(block, transaction, thrown = foreignOutOfMemory))
        assertEquals(UnsafeInternalFailure, classify(block, transaction))
        assertEquals(UnsafeInternalFailure, classify(block, thrown = ordinaryFailure))
    }

    // Verification: ENC-04
    @Test
    fun internalUnknownAndPendingWireEvidenceRemainUnsafe() {
        val cases = listOf(
            "internal" to resultBlock(producedByteCount = 0L, wireStatus = 3L),
            "unknown" to resultBlock(producedByteCount = 0L, wireStatus = 99L),
            "pending" to NativeJpegProcess.newResultBlock(),
        )
        for ((label, block) in cases) {
            assertEquals(UnsafeInternalFailure, classify(block), label)
        }
    }

    // Verification: ENC-04
    @Test
    fun invalidBlockOrCarrierSettlementContradictionOutranksWireEvidence() {
        val malformed = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder())
        assertEquals(UnsafeInternalFailure, classify(malformed))
        assertEquals(
            UnsafeInternalFailure,
            classify(resultBlock(producedByteCount = 0L, wireStatus = 2L), carrierSettled = false),
        )
    }

    private fun classify(
        block: ByteBuffer,
        transaction: NativeEncodedTransaction = transaction(),
        thrown: Throwable? = null,
        carrierSettled: Boolean = true,
    ): AfterProductionEntry {
        val evidence = NativeInvocationEvidenceCell()
        evidence.markCarrierEntered()
        evidence.recordInvocationExit(block, thrown)
        evidence.recordCarrierSettlement(settled = carrierSettled)
        return evidence.classifyInvocationEvidence(transaction)
    }

    private fun transaction(copiedBytes: Int = 0, closeProducer: Boolean = true): NativeEncodedTransaction {
        val transaction = NativeEncodedTransaction()
        if (copiedBytes > 0) {
            transaction.copyNativeSegment(ByteBuffer.allocateDirect(copiedBytes), copiedBytes)
        }
        if (closeProducer) transaction.closeSegmentSink()
        return transaction
    }

    private fun resultBlock(producedByteCount: Long, wireStatus: Long): ByteBuffer =
        NativeJpegProcess.newResultBlock().apply {
            putLong(0, producedByteCount)
            putLong(8, wireStatus)
        }
}
