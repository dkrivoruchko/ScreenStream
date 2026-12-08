package io.screenstream.capture.jpeg.internal.encoding

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import io.screenstream.capture.encoder.EncoderInputFailure
import io.screenstream.capture.encoder.EncodingInputSettlement
import io.screenstream.capture.jpeg.JpegOptions
import io.screenstream.capture.jpeg.internal.encoding.transaction.ManagedEncodedTransaction
import io.screenstream.capture.jpeg.internal.encoding.transaction.NativeEncodedTransaction
import io.screenstream.capture.jpeg.internal.output.JpegOutput
import io.screenstream.capture.jpeg.internal.storage.ImmutableEncodedPayload
import io.screenstream.capture.testutil.QueuedNonInlineDispatcher
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
internal class NativeJpegRuntimeTest {
    // Verification: ENC-02
    @Test
    fun belowApi30AutoUsesFrameworkWithoutWeakCompressor() {
        assumeTrue(Build.VERSION.SDK_INT < Build.VERSION_CODES.R)
        val dispatcher = QueuedNonInlineDispatcher()
        val native = TrackingNativeJpegFacade(allowNativeProduction = false)
        val owner = EncodingOwner(dispatcher, { 0L }, JpegOutput(JpegOptions()), native)

        try {
            prepareDeviceJpegLayout(owner, dispatcher)
            val (_, encoded) = encodeTilePattern(owner, dispatcher)
            DeviceJpegFixture.assertDecodedJpegMatchesPattern(assertIs<ImmutableEncodedPayload>(encoded.payload))
        } finally {
            owner.requestRetirement()
            dispatcher.drain()
        }
        assertEquals(listOf(NativeJpegProcess.LibraryLoadStatus.Loaded), native.loads)
        assertEquals(listOf(false), native.capabilityResults)
    }

    // Verification: ENC-02
    // Verification: ENC-04
    // Verification: ENC-09
    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.R)
    fun autoNativeEncodesAndRetiresExactCarrier() {
        val dispatcher = QueuedNonInlineDispatcher()
        val native = TrackingNativeJpegFacade(allowNativeProduction = true)
        val owner = EncodingOwner(dispatcher, { 0L }, JpegOutput(JpegOptions()), native)
        val retirements = mutableListOf<Result<Unit>>()
        var freedAtRetirement: ByteBuffer? = null
        val original = try {
            prepareDeviceJpegLayout(owner, dispatcher)
            val (input, encoded) = encodeTilePattern(owner, dispatcher)
            assertSame(input.buffer, native.allocatedCarrier)
            assertSame(input.buffer, native.compressedCarrier)
            assertEquals(encoded.payload.byteCount.toLong(), native.producedByteCount)
            DeviceJpegFixture.assertDecodedJpegMatchesPattern(assertIs<ImmutableEncodedPayload>(encoded.payload))

            val relend = assertIs<JpegEncodingInput>(owner.tryBorrow(), "Auto did not relend its Native carrier")
            try {
                assertSame(input.carrier, relend.carrier)
                assertSame(input.buffer, relend.buffer)
            } finally {
                assertSame(EncodingInputSettlement.Settled, relend.discard())
            }
            assertNull(native.freedCarrier)
            input.buffer
        } finally {
            owner.requestRetirement { result ->
                freedAtRetirement = native.freedCarrier
                retirements += result
            }
            dispatcher.drain()
        }
        retirements.single().getOrThrow()
        assertEquals(listOf(NativeJpegProcess.LibraryLoadStatus.Loaded), native.loads)
        assertEquals(listOf(true), native.capabilityResults)
        assertSame(original, freedAtRetirement)
        assertIs<EncoderInputFailure>(owner.tryBorrow())
    }

    // Verification: ENC-04
    // Verification: ENC-07
    @Test
    fun registeredJniTransfersSegmentsAndManagedCommitAllowsDetach() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
        assertSame(NativeJpegProcess.LibraryLoadStatus.Loaded, NativeJpegProcess.resolveLibraryLoadStatus())
        assertTrue(NativeJpegProcess.isPlatformCompressorAvailable())

        val layout = DeviceJpegFixture.layout
        val transaction = NativeEncodedTransaction()
        val carrier = NativeJpegProcess.allocateCarrier(layout.byteCount.toLong())
        val payload = try {
            carrier.clear()
            DeviceJpegFixture.fillRgbaTilePattern(carrier)
            val resultBlock = NativeJpegProcess.newResultBlock()
            assertTrue(NativeJpegProcess.hasExactResultShape(resultBlock))
            assertEquals(-1L, resultBlock.getLong(0))
            assertEquals(-1L, resultBlock.getLong(8))

            NativeJpegProcess.compress(
                carrierBuffer = carrier,
                rgbaByteCount = layout.byteCount.toLong(),
                widthPx = layout.widthPx,
                heightPx = layout.heightPx,
                rowByteCount = layout.rowByteCount,
                quality = DeviceJpegFixture.JPEG_QUALITY,
                sink = transaction.segmentSink,
                resultBlock = resultBlock,
            )

            assertSame(NativeJpegProcess.NativeWireStatus.NativeTransferComplete, NativeJpegProcess.readNativeWireStatus(resultBlock))
            val produced = NativeJpegProcess.readProducedByteCount(resultBlock)
            assertContains(1L..Int.MAX_VALUE.toLong(), produced, "Native produced byte count")
            assertEquals(produced, transaction.acceptedByteCount.toLong())
            assertNull(transaction.committedPayload)

            transaction.closeSegmentSink()
            assertTrue(transaction.commit())
            val committed = assertNotNull(transaction.committedPayload, "Native commit did not expose its payload")
            assertEquals(produced, committed.byteCount.toLong())
            assertTrue(transaction.detachCommittedPayload(committed))
            assertNull(transaction.committedPayload)
            committed
        } finally {
            try {
                when (transaction.state) {
                    ManagedEncodedTransaction.State.Open,
                    ManagedEncodedTransaction.State.ProducerClosed,
                    ManagedEncodedTransaction.State.Faulted,
                        -> transaction.abort()

                    ManagedEncodedTransaction.State.Committed ->
                        transaction.committedPayload?.let(transaction::detachCommittedPayload)

                    ManagedEncodedTransaction.State.Aborted -> Unit
                }
            } finally {
                NativeJpegProcess.freeCarrier(carrier)
            }
        }
        assertSame(ManagedEncodedTransaction.State.Committed, transaction.state)
        assertNull(transaction.committedPayload)
        DeviceJpegFixture.assertDecodedJpegMatchesPattern(payload)
    }

    private fun encodeTilePattern(
        owner: EncodingOwner,
        dispatcher: QueuedNonInlineDispatcher,
    ): Pair<JpegEncodingInput, EncodingResult.Encoded> {
        val input = assertIs<JpegEncodingInput>(owner.tryBorrow(), "Auto did not lend an input")
        val results = mutableListOf<EncodingResult>()
        var transferred = false
        return try {
            DeviceJpegFixture.fillRgbaTilePattern(input.buffer)
            val settlement = input.submitForEncoding(DeviceJpegFixture.JPEG_QUALITY) { results += it }
            transferred = settlement === EncodingInputSettlement.Transferred
            assertSame(EncodingInputSettlement.Transferred, settlement)
            assertEquals(emptyList(), results, "Encoding reported before worker entry")
            dispatcher.runNext()
            val encoded = assertIs<EncodingResult.Encoded>(results.single(), "Auto did not encode the tile pattern")
            input to encoded
        } finally {
            if (!transferred) input.discard()
        }
    }

    private class TrackingNativeJpegFacade(private val allowNativeProduction: Boolean) : NativeJpegFacade by NativeJpegProcess {
        val loads = mutableListOf<NativeJpegProcess.LibraryLoadStatus>()
        val capabilityResults = mutableListOf<Boolean>()
        var allocatedCarrier: ByteBuffer? = null
            private set
        var compressedCarrier: ByteBuffer? = null
            private set
        var freedCarrier: ByteBuffer? = null
            private set
        var producedByteCount: Long = -1L
            private set

        override fun resolveLibraryLoadStatus(): NativeJpegProcess.LibraryLoadStatus =
            NativeJpegProcess.resolveLibraryLoadStatus().also { loads += it }

        override fun isPlatformCompressorAvailable(): Boolean =
            NativeJpegProcess.isPlatformCompressorAvailable().also { capabilityResults += it }

        override fun newResultBlock(): ByteBuffer {
            assertTrue(allowNativeProduction, "Unexpected Native result block in Framework Auto")
            return NativeJpegProcess.newResultBlock()
        }

        override fun allocateCarrier(carrierByteCount: Long): ByteBuffer {
            assertTrue(allowNativeProduction, "Unexpected Native allocation in Framework Auto")
            assertNull(allocatedCarrier)
            return NativeJpegProcess.allocateCarrier(carrierByteCount).also { allocatedCarrier = it }
        }

        override fun freeCarrier(carrierBuffer: ByteBuffer) {
            assertNull(freedCarrier)
            assertSame(allocatedCarrier, carrierBuffer)
            NativeJpegProcess.freeCarrier(carrierBuffer)
            freedCarrier = carrierBuffer
        }

        override fun compress(
            carrierBuffer: ByteBuffer,
            rgbaByteCount: Long,
            widthPx: Int,
            heightPx: Int,
            rowByteCount: Int,
            quality: Int,
            sink: NativeSegmentSink,
            resultBlock: ByteBuffer,
        ) {
            assertTrue(allowNativeProduction, "Unexpected Native compression in Framework Auto")
            assertNull(compressedCarrier)
            assertNull(freedCarrier)
            assertSame(allocatedCarrier, carrierBuffer)
            val layout = DeviceJpegFixture.layout
            assertEquals(layout.byteCount.toLong(), rgbaByteCount)
            assertEquals(layout.widthPx, widthPx)
            assertEquals(layout.heightPx, heightPx)
            assertEquals(layout.rowByteCount, rowByteCount)
            assertEquals(DeviceJpegFixture.JPEG_QUALITY, quality)

            compressedCarrier = carrierBuffer
            NativeJpegProcess.compress(carrierBuffer, rgbaByteCount, widthPx, heightPx, rowByteCount, quality, sink, resultBlock)
            assertSame(NativeJpegProcess.NativeWireStatus.NativeTransferComplete, NativeJpegProcess.readNativeWireStatus(resultBlock))
            producedByteCount = NativeJpegProcess.readProducedByteCount(resultBlock)
        }
    }
}
