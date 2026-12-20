package io.screenstream.capture.jpeg.internal.encoding

import io.screenstream.capture.jpeg.internal.checkRgbaBuffer
import io.screenstream.capture.jpeg.internal.storage.JpegBlocks
import io.screenstream.capture.sink.Rgba8888Layout
import java.nio.ByteBuffer

/** One worker owns this JNI receiver and reuses its [NativeSegmentSink] across calls. */
internal class NativeJpegCompressor private constructor() {
    internal enum class Result { Success, SafeCompressorRejection, ResourceExhausted }

    private val sink = NativeSegmentSink()

    /**
     * Borrows the direct RGBA [buffer] and empty, open [output] for one synchronous call.
     * The caller closes [output] on normal return and discards it whenever publication
     * fails or is skipped, including when this call throws.
     *
     * [Result.Success] requires a positive native byte count equal to the number of bytes copied
     * into [output] and no write failure. Resource exhaustion may leave partial output.
     * Internal failures and inconsistent results throw.
     *
     * Only [Result.SafeCompressorRejection] permits a framework retry. It leaves [output]
     * untouched. Before retrying, discard the attempt and then recheck that the quality
     * generation is current and the frame is still compatible.
     */
    internal fun compress(buffer: ByteBuffer, layout: Rgba8888Layout, quality: Int, output: JpegBlocks): Result {
        checkRgbaBuffer(buffer, layout)
        check(quality in 0..100)
        check(sink.output == null && output.byteCount == 0 && output.failure == null)

        sink.output = output
        val nativeResult = try {
            nativeCompress(buffer, layout.widthPx, layout.heightPx, quality, sink)
        } finally {
            sink.output = null
        }

        return interpretResult(nativeResult, output.byteCount, output.failure)
    }

    private external fun nativeIsCompressorAvailable(): Boolean

    private external fun nativeCompress(
        rgbaBuffer: ByteBuffer,
        widthPx: Int,
        heightPx: Int,
        quality: Int,
        sink: NativeSegmentSink,
    ): Int

    internal companion object {
        private const val SAFE_COMPRESSOR_REJECTION: Int = -1
        private const val RESOURCE_EXHAUSTED: Int = -2
        private const val INTERNAL_FAILURE: Int = -3
        private val libraryLoader = NativeLibraryLoader { System.loadLibrary("screenstream_jpeg") }

        internal fun interpretResult(nativeResult: Int, byteCount: Int, failure: JpegBlocks.Failure?): Result {
            val outputUntouched = byteCount == 0 && failure == null
            return when {
                nativeResult > 0 && nativeResult == byteCount && failure == null -> Result.Success
                nativeResult == SAFE_COMPRESSOR_REJECTION && outputUntouched -> Result.SafeCompressorRejection
                nativeResult == RESOURCE_EXHAUSTED && (outputUntouched || failure == JpegBlocks.Failure.ResourceExhausted) ->
                    Result.ResourceExhausted

                nativeResult == INTERNAL_FAILURE -> error("Native JPEG encoding failed internally")
                else -> error("Inconsistent native JPEG result $nativeResult for $byteCount copied bytes")
            }
        }

        /**
         * Auto workers share the library loader. After a successful load, each worker probes
         * the platform compressor on its first encode. Returns `null` if the library or compressor
         * is unavailable. Throws on other failures.
         */
        internal fun createIfAvailable(): NativeJpegCompressor? = when (libraryLoader.loadIfNeeded()) {
            NativeLibraryLoader.Status.Loaded -> NativeJpegCompressor().takeIf { it.nativeIsCompressorAvailable() }
            NativeLibraryLoader.Status.Unavailable -> null
            NativeLibraryLoader.Status.Failed -> error("Native JPEG library loading failed")
        }
    }
}
