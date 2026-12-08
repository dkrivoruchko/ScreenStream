package io.screenstream.capture.jpeg.internal.encoding

import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.jpeg.internal.encoding.resources.EncodingRetirement
import io.screenstream.capture.jpeg.internal.encoding.resources.NativeMallocCarrier
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame

internal class NativeMallocCarrierLifecycleTest {
    private val layout = Rgba8888Layout.create(widthPx = 2, heightPx = 2)

    // Verification: ENC-09
    @Test
    fun allocationFailuresPreserveCauseWithoutResidue() {
        val cases = listOf(
            OutOfMemoryError("carrier allocation exhausted") to ScreenCaptureProblem.ResourceExhausted,
            IllegalStateException("carrier allocation failed") to ScreenCaptureProblem.InternalFailure,
        )
        for ((cause, expectedProblem) in cases) {
            val facade = CarrierFacade(allocate = { throw cause })
            val carrier = NativeMallocCarrier(layout, facade)
            val failure = assertIs<NativeMallocCarrier.Creation.Failed>(carrier.allocateIntoPendingOwner())

            assertSame(expectedProblem, failure.problem)
            assertSame(cause, failure.cause)
            assertNull(failure.retainedCarrier)
            carrier.retireIfIdle()
            assertEquals(listOf(layout.byteCount.toLong()), facade.allocationRequests)
            assertEquals(emptyList(), facade.freeAttempts)
        }
    }

    // Verification: ENC-09
    @Test
    fun malformedReturnedDirectRangeIsRetainedAndPassedToFreeOnce() {
        val malformed = ByteBuffer.allocateDirect(layout.byteCount + 1)
        val facade = CarrierFacade(allocate = { malformed })
        val carrier = NativeMallocCarrier(layout, facade)
        val failure = assertIs<NativeMallocCarrier.Creation.Failed>(carrier.allocateIntoPendingOwner())

        assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
        assertSame(carrier, failure.retainedCarrier)
        assertSame(EncodingRetirement.Closed, carrier.retireIfIdle())
        carrier.retireIfIdle()
        assertEquals(listOf(layout.byteCount.toLong()), facade.allocationRequests)
        assertSame(malformed, facade.freeAttempts.single())
    }

    // Verification: ENC-09
    @Test
    fun validCarrierClosesByFreeingOriginalViewOnce() {
        val original = ByteBuffer.allocateDirect(layout.byteCount)
        val facade = CarrierFacade(allocate = { original })
        val carrier = createCarrier(facade)

        assertSame(EncodingRetirement.Closed, carrier.retireIfIdle())
        carrier.retireIfIdle()
        assertEquals(listOf(layout.byteCount.toLong()), facade.allocationRequests)
        assertSame(original, facade.freeAttempts.single())
    }

    // Verification: ENC-09
    @Test
    fun freeExceptionRetainsExactStableCauseAfterOneAttempt() {
        val failure = IllegalStateException("carrier free failed")
        val original = ByteBuffer.allocateDirect(layout.byteCount)
        val facade = CarrierFacade(allocate = { original }) { throw failure }
        val carrier = createCarrier(facade)

        assertSame(failure, assertIs<EncodingRetirement.Retained>(carrier.retireIfIdle()).cause)
        assertSame(failure, assertIs<EncodingRetirement.Retained>(carrier.retireIfIdle()).cause)
        assertFalse(carrier.isIdle)
        assertSame(original, facade.freeAttempts.single())
    }

    // Verification: ENC-09
    @Test
    fun nonExceptionFreeEscapeRetainsCarrierAndPreventsRetry() {
        val failure = object : Throwable("carrier free escaped") {}
        val original = ByteBuffer.allocateDirect(layout.byteCount)
        val facade = CarrierFacade(allocate = { original }, free = { throw failure })
        val carrier = createCarrier(facade)

        assertSame(failure, assertFailsWith<Throwable> { carrier.retireIfIdle() })
        assertNull(assertIs<EncodingRetirement.Retained>(carrier.retireIfIdle()).cause)
        assertFalse(carrier.isIdle)
        assertSame(original, facade.freeAttempts.single())
    }

    private fun createCarrier(facade: CarrierFacade): NativeMallocCarrier {
        val carrier = NativeMallocCarrier(layout, facade)
        val creation = assertIs<NativeMallocCarrier.Creation.Created>(carrier.allocateIntoPendingOwner())
        assertSame(carrier, creation.carrier)
        return creation.carrier
    }

    private class CarrierFacade(
        private val allocate: () -> ByteBuffer,
        private val free: () -> Unit = {},
    ) : NativeJpegFacade {
        val allocationRequests = mutableListOf<Long>()
        val freeAttempts = mutableListOf<ByteBuffer>()

        override fun allocateCarrier(carrierByteCount: Long): ByteBuffer {
            allocationRequests += carrierByteCount
            return allocate()
        }

        override fun freeCarrier(carrierBuffer: ByteBuffer) {
            freeAttempts += carrierBuffer
            free()
        }

        override fun resolveLibraryLoadStatus(): NativeJpegProcess.LibraryLoadStatus =
            throw AssertionError("Unexpected library load")

        override fun isPlatformCompressorAvailable(): Boolean = throw AssertionError("Unexpected capability probe")

        override fun newResultBlock(): ByteBuffer = throw AssertionError("Unexpected result block allocation")

        override fun compress(
            carrierBuffer: ByteBuffer,
            rgbaByteCount: Long,
            widthPx: Int,
            heightPx: Int,
            rowByteCount: Int,
            quality: Int,
            sink: NativeSegmentSink,
            resultBlock: ByteBuffer,
        ): Unit = throw AssertionError("Unexpected compression")
    }
}
