package io.screenstream.capture.jpeg.internal.encoding

import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.jpeg.internal.encoding.resources.CaptureLoanDisposition
import io.screenstream.capture.jpeg.internal.encoding.resources.EncodingRetirement
import io.screenstream.capture.jpeg.internal.encoding.resources.ManagedDirectCarrier
import io.screenstream.capture.jpeg.internal.output.JpegOutput
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class ManagedDirectCarrierLifecycleTest {
    // Verification: ENC-06
    @Test
    fun directAllocationClassifiesExhaustionAndInternalFailureWithoutResidue() {
        val layout = Rgba8888Layout.create(2, 2)
        val failures = listOf(
            OutOfMemoryError("direct allocation exhausted") to ScreenCaptureProblem.ResourceExhausted,
            IllegalStateException("direct allocation failed") to ScreenCaptureProblem.InternalFailure,
        )
        for ((cause, problem) in failures) {
            val candidate = ManagedDirectCarrier(layout)

            val failed = assertIs<ManagedDirectCarrier.Creation.Failed>(candidate.allocateIntoPendingOwner { throw cause })

            assertSame(problem, failed.problem)
            assertSame(cause, failed.cause)
            assertNull(failed.retainedCarrier)
        }
    }

    // Verification: ENC-06
    @Test
    fun returnedMalformedBackingIsRetainedForRetirement() {
        val layout = Rgba8888Layout.create(2, 2)
        val carrier = ManagedDirectCarrier(layout)

        val failed = carrier.allocateIntoPendingOwner { byteCount ->
            ByteBuffer.allocateDirect(byteCount - 1)
        } as ManagedDirectCarrier.Creation.Failed

        assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
        assertSame(carrier, failed.retainedCarrier)
        assertSame(EncodingRetirement.Closed, carrier.retireIfIdle())
    }

    // Verification: ENC-01
    // Verification: ENC-06
    @Test
    fun exactDirectRangeHasOneLinearLoanAndRejectsStaleOrDuplicateSettlement() {
        val layout = Rgba8888Layout.create(3, 2)
        val carrier = ManagedDirectCarrier(layout)
        val runtime = (EncoderRuntime.allocateManagedRuntime(layout, carrier) as EncoderRuntimeCreation.Created).runtime
        assertSame(carrier, runtime.carrier)
        assertFailsWith<IllegalStateException> { carrier.allocateIntoPendingOwner() }
        val owner = EncodingOwner(
            dispatcher = { error("Carrier-only test cannot dispatch codec work") },
            clock = { error("Carrier-only test cannot sample codec time") },
            output = JpegOutput(),
        )

        val first = checkNotNull(carrier.lend(owner))
        val buffer = first.buffer
        assertSame(carrier, first.carrier)
        assertTrue(buffer.isDirect)
        assertFalse(buffer.isReadOnly)
        assertEquals(layout.byteCount, buffer.capacity())
        assertFullRange(buffer, layout)
        assertNull(carrier.lend(owner))
        val borrowedRetirement = assertIs<EncodingRetirement.Retained>(carrier.retireIfIdle())
        assertNull(borrowedRetirement.cause)

        buffer.position(1).limit(2)
        assertSame(first, carrier.settleCaptureLoan(first, CaptureLoanDisposition.Filled))
        assertNull(carrier.settleCaptureLoan(first, CaptureLoanDisposition.Filled))
        assertFullRange(buffer, layout)
        buffer.position(1).limit(2)
        assertSame(buffer, carrier.enterEncoding(first))
        assertNull(carrier.enterEncoding(first))
        assertFullRange(buffer, layout)
        assertIs<EncodingRetirement.Retained>(runtime.retireCarrier())
        assertTrue(carrier.releaseAfterEncodingUse(first))
        assertFalse(carrier.releaseAfterEncodingUse(first))

        val successor = checkNotNull(carrier.lend(owner))
        assertNotSame(first, successor)
        assertSame(buffer, successor.buffer)
        assertFullRange(successor.buffer, layout)
        assertNull(carrier.settleCaptureLoan(first, CaptureLoanDisposition.Discarded))
        assertSame(successor, carrier.settleCaptureLoan(successor, CaptureLoanDisposition.Discarded))
        assertNull(carrier.settleCaptureLoan(successor, CaptureLoanDisposition.Discarded))
        assertSame(EncodingRetirement.Closed, runtime.retireCarrier())
        assertNull(carrier.lend(owner))
    }

    private fun assertFullRange(buffer: ByteBuffer, layout: Rgba8888Layout) {
        assertEquals(0, buffer.position())
        assertEquals(layout.byteCount, buffer.limit())
    }
}
