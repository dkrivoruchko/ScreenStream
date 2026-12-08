package io.screenstream.capture.jpeg.internal.encoding

import io.screenstream.capture.jpeg.internal.encoding.transaction.FrameworkEncodedTransaction
import io.screenstream.capture.jpeg.internal.encoding.transaction.ManagedEncodedTransaction
import io.screenstream.capture.jpeg.internal.encoding.transaction.NativeEncodedTransaction
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class ManagedEncodedTransactionLifecycleTest {
    // Verification: ENC-01
    // Verification: ENC-07
    @Test
    fun frameworkProducerCloseLeavesBytesTentativeAndCommitAllowsOneDetach() {
        val transaction = FrameworkEncodedTransaction()
        val output = transaction.outputStream
        output.write(byteArrayOf(1, 2, 3), 0, 3)
        output.write(4)
        val writeBuffer = byteArrayOf(90, 5, 6, 7, 8, 9, 91)
        output.write(writeBuffer, 1, 5)
        output.write(byteArrayOf(9), 0, 0)
        writeBuffer.fill(0)

        output.close()

        assertNull(transaction.committedPayload)
        assertTrue(transaction.commit())

        val expected = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9)
        val payload = assertNotNull(transaction.committedPayload, "Commit did not expose payload")
        val equalContent = FrameworkEncodedTransaction().apply {
            outputStream.write(expected)
            outputStream.close()
            check(commit())
        }.committedPayload ?: error("commit of independent payload failed")
        assertFalse(transaction.detachCommittedPayload(equalContent))
        assertTrue(transaction.detachCommittedPayload(payload))
        assertFalse(transaction.detachCommittedPayload(payload))
        assertNull(transaction.committedPayload)
        val copy = payload.toByteArray()
        assertContentEquals(expected, copy)
        copy.fill(0)
        assertContentEquals(expected, payload.toByteArray())
    }

    // Verification: ENC-07
    @Test
    fun writeAfterProducerClosedFaultsAndCannotCommitPayload() {
        val transaction = FrameworkEncodedTransaction()
        val output = transaction.outputStream
        output.write(1)
        output.close()

        assertFailsWith<RuntimeException> {
            output.write(2)
        }

        assertEquals(ManagedEncodedTransaction.FailureKind.InternalFailure, transaction.failureKind)
        assertFalse(transaction.commit())
        assertNull(transaction.committedPayload)
        assertTrue(transaction.abort())
        assertEquals(ManagedEncodedTransaction.State.Aborted, transaction.state)
    }

    // Verification: ENC-07
    @Test
    fun openCommitAndInvalidWriteFaultWithoutCommittingPayload() {
        val open = FrameworkEncodedTransaction().apply { outputStream.write(1) }
        val closedEmpty = FrameworkEncodedTransaction().apply { outputStream.close() }
        for (transaction in listOf(open, closedEmpty)) {
            assertFalse(transaction.commit())
            assertEquals(ManagedEncodedTransaction.FailureKind.InternalFailure, transaction.failureKind)
            assertNull(transaction.committedPayload)
            assertTrue(transaction.abort())
            assertFalse(transaction.abort())
        }

        val invalid = FrameworkEncodedTransaction()
        invalid.outputStream.write(byteArrayOf(7, 8))
        assertFailsWith<RuntimeException> {
            invalid.outputStream.write(byteArrayOf(9), -1, 1)
        }
        assertEquals(ManagedEncodedTransaction.FailureKind.InternalFailure, invalid.failureKind)
        assertEquals(2, invalid.acceptedByteCount)
        assertFalse(invalid.commit())
        assertNull(invalid.committedPayload)
        assertTrue(invalid.abort())
        assertEquals(ManagedEncodedTransaction.State.Aborted, invalid.state)
    }

    // Verification: STO-01
    // Verification: ENC-07
    @Test
    fun nativeSegmentsCommitInOrderAndPayloadDetachesOnce() {
        val transaction = NativeEncodedTransaction()
        val first = directBytes(1, 2)
        val second = directBytes(3, 4, 5)

        transaction.copyNativeSegment(first, 2)
        transaction.copyNativeSegment(second, 3)
        assertEquals(first.limit(), first.position())
        assertEquals(second.limit(), second.position())
        first.put(0, 0.toByte())
        second.put(0, 0.toByte())
        transaction.closeSegmentSink()

        assertNull(transaction.committedPayload)
        assertTrue(transaction.commit())
        val payload = assertNotNull(transaction.committedPayload, "Native commit did not expose payload")
        assertContentEquals(byteArrayOf(1, 2, 3, 4, 5), payload.toByteArray())
        assertTrue(transaction.detachCommittedPayload(payload))
        assertFalse(transaction.detachCommittedPayload(payload))
    }

    // Verification: ENC-07
    @Test
    fun abortDropsTentativeNativeBytesWithoutCommittingPayload() {
        val transaction = NativeEncodedTransaction()
        transaction.copyNativeSegment(directBytes(6, 7, 8), 3)
        transaction.closeSegmentSink()

        assertTrue(transaction.abort())
        assertEquals(ManagedEncodedTransaction.State.Aborted, transaction.state)
        assertNull(transaction.committedPayload)
        assertFailsWith<RuntimeException> { transaction.commit() }
        assertFalse(transaction.abort())
    }

    private fun directBytes(vararg values: Int): ByteBuffer = ByteBuffer.allocateDirect(values.size).apply {
        values.forEach { put(it.toByte()) }
        flip()
    }
}
