package io.screenstream.capture.jpeg.internal.encoding

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class NativeJpegProcessWireProtocolTest {
    // Verification: ENC-04
    @Test
    fun newResultBlockHasExactWritableShapeAndPendingWords() {
        val block = NativeJpegProcess.newResultBlock()

        assertTrue(block.isDirect)
        assertFalse(block.isReadOnly)
        assertEquals(16, block.capacity())
        assertEquals(16, block.limit())
        assertEquals(0, block.position())
        assertEquals(ByteOrder.nativeOrder(), block.order())
        assertTrue(NativeJpegProcess.hasExactResultShape(block))
        assertEquals(-1L, block.getLong(0))
        assertEquals(-1L, block.getLong(8))
        assertEquals(NativeJpegProcess.NativeWireStatus.Unknown, NativeJpegProcess.readNativeWireStatus(block))
    }

    // Verification: ENC-04
    @Test
    fun managedDecoderMapsStatusesZeroThroughFourAndUnknown() {
        val statuses = listOf(
            0L to NativeJpegProcess.NativeWireStatus.NativeTransferComplete,
            1L to NativeJpegProcess.NativeWireStatus.SafeCompressorRejection,
            2L to NativeJpegProcess.NativeWireStatus.NativeOutOfMemory,
            3L to NativeJpegProcess.NativeWireStatus.InternalFailure,
            4L to NativeJpegProcess.NativeWireStatus.JavaThrowable,
            5L to NativeJpegProcess.NativeWireStatus.Unknown,
            -1L to NativeJpegProcess.NativeWireStatus.Unknown,
        )
        val produced = 0x0102_0304_0506_0708L
        val block = NativeJpegProcess.newResultBlock()

        block.putLong(0, produced)
        block.position(8)
        assertTrue(NativeJpegProcess.hasExactResultShape(block))
        for ((wire, status) in statuses) {
            block.putLong(8, wire)
            assertEquals(produced, NativeJpegProcess.readProducedByteCount(block))
            assertEquals(status, NativeJpegProcess.readNativeWireStatus(block), "wire status $wire")
            assertEquals(8, block.position())
        }
    }

    // Verification: ENC-04
    @Test
    fun shapeRejectsHeapReadOnlyWrongCapacityLimitAndByteOrder() {
        val oppositeOrder = when (ByteOrder.nativeOrder()) {
            ByteOrder.BIG_ENDIAN -> ByteOrder.LITTLE_ENDIAN
            else -> ByteOrder.BIG_ENDIAN
        }
        val malformed = listOf(
            "heap" to ByteBuffer.allocate(16).order(ByteOrder.nativeOrder()),
            "read-only" to NativeJpegProcess.newResultBlock().asReadOnlyBuffer().order(ByteOrder.nativeOrder()),
            "wrong capacity" to ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).apply { limit(16) },
            "wrong limit" to NativeJpegProcess.newResultBlock().apply { limit(8) },
            "wrong byte order" to NativeJpegProcess.newResultBlock().order(oppositeOrder),
        )
        for ((reason, block) in malformed) {
            assertFalse(NativeJpegProcess.hasExactResultShape(block), reason)
        }
    }
}
