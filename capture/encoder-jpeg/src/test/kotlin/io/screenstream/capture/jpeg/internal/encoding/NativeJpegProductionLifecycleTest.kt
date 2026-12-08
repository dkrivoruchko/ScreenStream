package io.screenstream.capture.jpeg.internal.encoding

import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.encoder.EncoderInputFailure
import io.screenstream.capture.encoder.EncodingInputSettlement
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.jpeg.internal.encoding.production.DefaultEncodingProductionFactory
import io.screenstream.capture.jpeg.internal.encoding.production.EncodingProductionFactory
import io.screenstream.capture.jpeg.internal.encoding.transaction.FrameworkEncodedTransaction
import io.screenstream.capture.jpeg.internal.encoding.transaction.ManagedEncodedTransaction
import io.screenstream.capture.jpeg.internal.encoding.transaction.NativeEncodedTransaction
import io.screenstream.capture.jpeg.internal.output.JpegOutput
import io.screenstream.capture.testutil.ControlledNonInlineDispatcher
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class NativeJpegProductionLifecycleTest {
    private val layout = Rgba8888Layout.create(widthPx = 4, heightPx = 2)

    // Verification: ENC-02
    // Verification: ENC-04
    @Test
    fun pendingWireAfterSegmentCopyAbortsAndRelendsExactCarrier() {
        assertNativeFailureThenRecovery(ScreenCaptureProblem.InternalFailure, copiedPrefix = 3) { _, sink, _ ->
            sink.copyTestSegment(byteArrayOf(1, 2, 3))
        }
    }

    // Verification: ENC-02
    // Verification: ENC-04
    @Test
    fun nativeOutOfMemoryWireStatusYieldsResourceExhaustedAfterSettlement() {
        assertNativeFailureThenRecovery(ScreenCaptureProblem.ResourceExhausted, copiedPrefix = 0) { _, _, resultBlock ->
            resultBlock.putLong(0, 7L)
            resultBlock.putLong(8, 2L)
        }
    }

    // Verification: ENC-02
    // Verification: ENC-04
    @Test
    fun nativeOutOfMemoryWireStatusYieldsInternalFailureWhenCarrierReturnIsRefused() {
        assertNativeFailureThenRecovery(ScreenCaptureProblem.InternalFailure, copiedPrefix = 0) { input, _, resultBlock ->
            // Pre-return this exact loan so production's own return is refused despite coherent OOM wire evidence.
            assertTrue(input.carrier.releaseAfterEncodingUse(input))
            resultBlock.putLong(0, 7L)
            resultBlock.putLong(8, 2L)
        }
    }

    // Verification: ENC-04
    // Verification: ENC-05
    @Test
    fun foreignNativeOutOfMemoryEscapesAndRetainsExactOperation() {
        val escaped = OutOfMemoryError("foreign Native invocation OOM")
        val native = RecordingNativeJpegFacade(layout = layout, quality = QUALITY) { _, resultBlock ->
            resultBlock.putLong(0, 7L)
            resultBlock.putLong(8, 4L)
            throw escaped
        }
        val transactions = RecordingNativeTransactions()
        ControlledNonInlineDispatcher().use { dispatcher ->
            val owner = EncodingOwner(dispatcher, { 0L }, JpegOutput(), native, transactions)
            try {
                prepareReadyJpegLayout(owner, dispatcher, layout)
                val input = owner.borrowJpegInputForTest()
                val results = mutableListOf<EncodingResult>()
                val settlement = input.submitOpaqueRgbaForTest(QUALITY) { results += it }
                assertSame(EncodingInputSettlement.Transferred, settlement)
                val task = checkNotNull(dispatcher.scheduleNextAcceptedTask())

                assertSame(escaped, task.awaitCompletion())
                assertSame(input.buffer, native.compressedCarriers.single())
                assertNull(transactions.created.single().committedPayload)
                assertTrue(results.isEmpty())
                assertIs<EncoderInputFailure>(owner.tryBorrow())
                val preparations = mutableListOf<EncoderInputFailure?>()
                owner.prepare(layout) { preparations += it }
                assertSame(ScreenCaptureProblem.InternalFailure, checkNotNull(preparations.single()).problem)

                val retirements = mutableListOf<Result<Unit>>()
                owner.requestRetirement { retirements += it }
                assertEquals(0, dispatcher.unscheduledAcceptedTaskCount())
                assertTrue(retirements.isEmpty())
                assertTrue(native.freeAttempts.isEmpty())
                assertTrue(results.isEmpty())
            } finally {
                owner.requestRetirement()
                dispatcher.drainJpegWorkForTest()
            }
        }
    }

    private fun assertNativeFailureThenRecovery(
        expectedProblem: ScreenCaptureProblem,
        copiedPrefix: Int,
        arrangeFailure: (JpegEncodingInput, NativeSegmentSink, ByteBuffer) -> Unit,
    ) {
        lateinit var firstInput: JpegEncodingInput
        val firstSegment = byteArrayOf(0x12, 0x34)
        val secondSegment = byteArrayOf(0x56, 0x78, 0x7F)
        val expectedBytes = firstSegment + secondSegment
        var firstAttempt = true
        val native = RecordingNativeJpegFacade(layout = layout, quality = QUALITY) { sink, resultBlock ->
            if (firstAttempt) {
                firstAttempt = false
                arrangeFailure(firstInput, sink, resultBlock)
            } else {
                // JNI segment views are borrowed only for the synchronous copy.
                sink.copyTestSegment(firstSegment).put(0, 0)
                sink.copyTestSegment(secondSegment).put(0, 0)
                resultBlock.putLong(0, expectedBytes.size.toLong())
                resultBlock.putLong(8, 0L)
            }
        }
        val transactions = RecordingNativeTransactions()
        ControlledNonInlineDispatcher().use { dispatcher ->
            val owner = EncodingOwner(dispatcher, { 0L }, JpegOutput(), native, transactions)
            val retirements = mutableListOf<Result<Unit>>()
            try {
                prepareReadyJpegLayout(owner, dispatcher, layout)
                firstInput = owner.borrowJpegInputForTest()
                val failed = assertIs<EncodingResult.Failed>(firstInput.encodeOpaqueRgbaForTest(dispatcher, QUALITY))
                assertSame(expectedProblem, failed.problem)
                assertNull(failed.cause)
                assertSame(firstInput.buffer, native.compressedCarriers.single())
                val aborted = transactions.created.single()
                assertSame(ManagedEncodedTransaction.State.Aborted, aborted.state)
                assertEquals(copiedPrefix, aborted.acceptedByteCount)
                assertNull(aborted.committedPayload)
                assertTrue(native.freeAttempts.isEmpty())

                val successor = owner.borrowJpegInputForTest()
                val encoded = assertIs<EncodingResult.Encoded>(successor.encodeOpaqueRgbaForTest(dispatcher, QUALITY))
                assertSame(firstInput.carrier, successor.carrier)
                assertSame(firstInput.buffer, successor.buffer)
                assertEquals(2, native.compressedCarriers.size)
                assertSame(successor.buffer, native.compressedCarriers.last())
                val committed = transactions.created.last()
                assertSame(ManagedEncodedTransaction.State.Committed, committed.state)
                assertNull(committed.committedPayload)
                assertEquals(expectedBytes.size, encoded.payload.byteCount)
                val actualBytes = ByteArray(encoded.payload.byteCount)
                assertEquals(actualBytes.size, encoded.payload.copyTo(actualBytes, 0))
                assertContentEquals(expectedBytes, actualBytes)
                assertSame(firstInput.buffer, native.allocatedCarrier)
            } finally {
                owner.requestRetirement { retirements += it }
                dispatcher.drainJpegWorkForTest()
            }
            retirements.single().getOrThrow()
            assertSame(firstInput.buffer, native.freeAttempts.single())
        }
    }

    private fun NativeSegmentSink.copyTestSegment(bytes: ByteArray): ByteBuffer {
        val view = ByteBuffer.allocateDirect(bytes.size)
        view.put(bytes)
        view.flip()
        copySegment(view, bytes.size)
        return view
    }

    private class RecordingNativeTransactions : EncodingProductionFactory by DefaultEncodingProductionFactory {
        val created = mutableListOf<NativeEncodedTransaction>()

        override fun createNativeTransaction(): NativeEncodedTransaction =
            DefaultEncodingProductionFactory.createNativeTransaction().also { created += it }

        override fun createFrameworkTransaction(): FrameworkEncodedTransaction =
            throw AssertionError("Native invocation failure entered Framework")
    }

    private companion object {
        private const val QUALITY = 73
    }
}

/** One synthetic Native backing, with optional scripted compressor behavior. All work is driven by the test dispatcher. */
internal class RecordingNativeJpegFacade(
    private val layout: Rgba8888Layout? = null,
    private val quality: Int = 80,
    private val libraryStatus: NativeJpegProcess.LibraryLoadStatus = NativeJpegProcess.LibraryLoadStatus.Loaded,
    private val probe: () -> Boolean = { true },
    private val produce: ((NativeSegmentSink, ByteBuffer) -> Unit)? = null,
) : NativeJpegFacade {
    val loads = mutableListOf<NativeJpegProcess.LibraryLoadStatus>()
    var capabilityChecks = 0
        private set
    var allocatedCarrier: ByteBuffer? = null
        private set
    val compressedCarriers = mutableListOf<ByteBuffer>()
    val freeAttempts = mutableListOf<ByteBuffer>()

    override fun resolveLibraryLoadStatus(): NativeJpegProcess.LibraryLoadStatus = libraryStatus.also { loads += it }

    override fun isPlatformCompressorAvailable(): Boolean {
        assertTrue(loads.isNotEmpty(), "Native capability was queried before load resolution")
        capabilityChecks++
        return probe()
    }

    override fun newResultBlock(): ByteBuffer {
        if (produce == null) throw AssertionError("Unexpected Native result block")
        return NativeJpegProcess.newResultBlock()
    }

    override fun allocateCarrier(carrierByteCount: Long): ByteBuffer {
        val expected = layout ?: throw AssertionError("Unexpected Native allocation")
        assertNull(allocatedCarrier, "Unexpected second Native allocation")
        assertEquals(expected.byteCount.toLong(), carrierByteCount)
        return ByteBuffer.allocateDirect(expected.byteCount).also { allocatedCarrier = it }
    }

    override fun freeCarrier(carrierBuffer: ByteBuffer) {
        assertSame(allocatedCarrier, carrierBuffer)
        assertEquals(emptyList(), freeAttempts, "Unexpected second Native free")
        freeAttempts += carrierBuffer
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
        val expected = layout ?: throw AssertionError("Unexpected Native compression")
        val compressor = produce ?: throw AssertionError("Unexpected Native compression")
        assertSame(allocatedCarrier, carrierBuffer)
        assertTrue(freeAttempts.isEmpty())
        assertEquals(expected.widthPx, widthPx)
        assertEquals(expected.heightPx, heightPx)
        assertEquals(expected.rowByteCount, rowByteCount)
        assertEquals(expected.byteCount.toLong(), rgbaByteCount)
        assertEquals(this.quality, quality)
        assertTrue(NativeJpegProcess.hasExactResultShape(resultBlock))
        assertEquals(-1L, resultBlock.getLong(0))
        assertEquals(-1L, resultBlock.getLong(8))
        compressedCarriers += carrierBuffer
        compressor(sink, resultBlock)
    }
}

internal fun EncodingOwner.borrowJpegInputForTest(): JpegEncodingInput =
    assertIs<JpegEncodingInput>(tryBorrow(), "JPEG owner did not lend an input")

internal fun JpegEncodingInput.submitOpaqueRgbaForTest(
    quality: Int,
    onResult: EncodingResultCallback,
): EncodingInputSettlement {
    var transferred = false
    return try {
        for (offset in 0 until buffer.capacity() step Rgba8888Layout.BYTES_PER_PIXEL) {
            buffer.put(offset, 0x20.toByte())
            buffer.put(offset + 1, 0x70.toByte())
            buffer.put(offset + 2, 0xB0.toByte())
            buffer.put(offset + 3, 0xFF.toByte())
        }
        val settlement = submitForEncoding(quality, onResult)
        transferred = settlement === EncodingInputSettlement.Transferred
        settlement
    } finally {
        if (!transferred) discard()
    }
}

internal fun JpegEncodingInput.encodeOpaqueRgbaForTest(
    dispatcher: ControlledNonInlineDispatcher,
    quality: Int = 80,
): EncodingResult {
    val results = mutableListOf<EncodingResult>()
    assertSame(EncodingInputSettlement.Transferred, submitOpaqueRgbaForTest(quality) { results += it })
    assertTrue(results.isEmpty())
    checkNotNull(dispatcher.scheduleNextAcceptedTask()).awaitSuccessfulCompletion()
    return results.single()
}

internal fun ControlledNonInlineDispatcher.drainJpegWorkForTest() {
    while (true) {
        val task = scheduleNextAcceptedTask() ?: return
        task.awaitSuccessfulCompletion()
    }
}
