package io.screenstream.capture.jpeg.internal.encoding

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * In production, JNI calls require a published loaded state. [newResultBlock] uses managed allocation and can
 * run independently of library loading.
 */
internal interface NativeJpegFacade {
    fun resolveLibraryLoadStatus(): NativeJpegProcess.LibraryLoadStatus

    fun isPlatformCompressorAvailable(): Boolean

    fun newResultBlock(): ByteBuffer

    fun allocateCarrier(carrierByteCount: Long): ByteBuffer

    fun freeCarrier(carrierBuffer: ByteBuffer)

    /**
     * Borrows the carrier, sink, and result block for this invocation. JNI can write wire evidence while a Java
     * throwable is pending, so classification needs both the wire and the actual exit.
     */
    fun compress(
        carrierBuffer: ByteBuffer,
        rgbaByteCount: Long,
        widthPx: Int,
        heightPx: Int,
        rowByteCount: Int,
        quality: Int,
        sink: NativeSegmentSink,
        resultBlock: ByteBuffer,
    )
}

/**
 * JNI registration receiver. Sessions using this defining class share the companion's [NativeLibraryLoadCell].
 * Each encoder owner keeps its own backend selection and Native health. The runtime owns library unloading.
 */
internal class NativeJpegProcess private constructor() {
    internal enum class LibraryLoadStatus { Loaded, CleanUnavailable, Poisoned, }

    /** Raw wire evidence. [NativeWireStatus.Unknown] includes the pending marker. */
    internal enum class NativeWireStatus { NativeTransferComplete, SafeCompressorRejection, NativeOutOfMemory, InternalFailure, JavaThrowable, Unknown }

    private external fun nativeAllocateCarrier(carrierByteCount: Long): ByteBuffer

    private external fun nativeFreeCarrier(carrierBuffer: ByteBuffer)

    private external fun nativeHasWeakCompressor(): Boolean

    private external fun nativeCompress(
        carrierBuffer: ByteBuffer,
        rgbaByteCount: Long,
        widthPx: Int,
        heightPx: Int,
        rowByteCount: Int,
        format: Int,
        flags: Long,
        dataspace: Int,
        compressFormat: Int,
        quality: Int,
        sink: NativeSegmentSink,
        resultBlock: ByteBuffer,
    )

    internal companion object : NativeJpegFacade {
        private val receiver: NativeJpegProcess = NativeJpegProcess()
        private val libraryLoadCell: NativeLibraryLoadCell = NativeLibraryLoadCell { System.loadLibrary(LIBRARY_NAME) }

        override fun resolveLibraryLoadStatus(): LibraryLoadStatus = libraryLoadCell.resolve()

        override fun allocateCarrier(carrierByteCount: Long): ByteBuffer = requireLoadedReceiver().nativeAllocateCarrier(carrierByteCount)

        override fun freeCarrier(carrierBuffer: ByteBuffer): Unit = requireLoadedReceiver().nativeFreeCarrier(carrierBuffer)

        override fun isPlatformCompressorAvailable(): Boolean = requireLoadedReceiver().nativeHasWeakCompressor()

        override fun compress(
            carrierBuffer: ByteBuffer,
            rgbaByteCount: Long,
            widthPx: Int,
            heightPx: Int,
            rowByteCount: Int,
            quality: Int,
            sink: NativeSegmentSink,
            resultBlock: ByteBuffer,
        ): Unit = requireLoadedReceiver().nativeCompress(
            carrierBuffer = carrierBuffer,
            rgbaByteCount = rgbaByteCount,
            widthPx = widthPx,
            heightPx = heightPx,
            rowByteCount = rowByteCount,
            format = ANDROID_BITMAP_FORMAT_RGBA_8888,
            flags = ANDROID_BITMAP_FLAGS_ALPHA_OPAQUE,
            dataspace = ADATASPACE_SRGB,
            compressFormat = ANDROID_BITMAP_COMPRESS_FORMAT_JPEG,
            quality = quality,
            sink = sink,
            resultBlock = resultBlock,
        )

        /**
         * Allocates a writable direct 16-byte block in native order. Absolute 64-bit words at offsets 0 and 8
         * hold the produced byte count and wire status. Both begin at -1.
         */
        override fun newResultBlock(): ByteBuffer =
            ByteBuffer.allocateDirect(NATIVE_RESULT_BLOCK_BYTE_COUNT)
                .order(ByteOrder.nativeOrder())
                .apply {
                    putLong(NATIVE_PRODUCED_BYTE_COUNT_OFFSET, NATIVE_RESULT_PENDING)
                    putLong(NATIVE_WIRE_STATUS_OFFSET, NATIVE_RESULT_PENDING)
                }

        /** Result words use absolute offsets, so the buffer position is irrelevant. */
        internal fun hasExactResultShape(resultBlock: ByteBuffer): Boolean =
            ((resultBlock.isDirect) &&
                    (!resultBlock.isReadOnly) &&
                    (resultBlock.capacity() == NATIVE_RESULT_BLOCK_BYTE_COUNT) &&
                    (resultBlock.limit() == NATIVE_RESULT_BLOCK_BYTE_COUNT) &&
                    (resultBlock.order() == ByteOrder.nativeOrder()))

        internal fun readProducedByteCount(resultBlock: ByteBuffer): Long =
            resultBlock.getLong(NATIVE_PRODUCED_BYTE_COUNT_OFFSET)

        internal fun readNativeWireStatus(resultBlock: ByteBuffer): NativeWireStatus =
            when (resultBlock.getLong(NATIVE_WIRE_STATUS_OFFSET)) {
                NATIVE_WIRE_STATUS_TRANSFER_COMPLETE -> NativeWireStatus.NativeTransferComplete
                NATIVE_WIRE_STATUS_SAFE_COMPRESSOR_REJECTION -> NativeWireStatus.SafeCompressorRejection
                NATIVE_WIRE_STATUS_OUT_OF_MEMORY -> NativeWireStatus.NativeOutOfMemory
                NATIVE_WIRE_STATUS_INTERNAL_FAILURE -> NativeWireStatus.InternalFailure
                NATIVE_WIRE_STATUS_JAVA_THROWABLE -> NativeWireStatus.JavaThrowable
                else -> NativeWireStatus.Unknown
            }

        private fun requireLoadedReceiver(): NativeJpegProcess {
            libraryLoadCell.requireLibraryLoaded()
            return receiver
        }

        private const val LIBRARY_NAME: String = "screen_capture_engine"
        private const val NATIVE_RESULT_BLOCK_BYTE_COUNT: Int = 16
        private const val NATIVE_PRODUCED_BYTE_COUNT_OFFSET: Int = 0
        private const val NATIVE_WIRE_STATUS_OFFSET: Int = 8
        internal const val NATIVE_RESULT_PENDING: Long = -1L

        private const val NATIVE_WIRE_STATUS_TRANSFER_COMPLETE: Long = 0L
        private const val NATIVE_WIRE_STATUS_SAFE_COMPRESSOR_REJECTION: Long = 1L
        private const val NATIVE_WIRE_STATUS_OUT_OF_MEMORY: Long = 2L
        private const val NATIVE_WIRE_STATUS_INTERNAL_FAILURE: Long = 3L
        private const val NATIVE_WIRE_STATUS_JAVA_THROWABLE: Long = 4L

        private const val ANDROID_BITMAP_FORMAT_RGBA_8888: Int = 1
        private const val ANDROID_BITMAP_FLAGS_ALPHA_OPAQUE: Long = 1L
        private const val ADATASPACE_SRGB: Int = 142_671_872
        private const val ANDROID_BITMAP_COMPRESS_FORMAT_JPEG: Int = 0
    }
}

/**
 * Publishes one sticky load result based on the throwable's type. The exact base [UnsatisfiedLinkError] class
 * and any [SecurityException] mean clean unavailability. This includes a `JNI_OnLoad` rejection reported as that
 * base error. Any other [Exception] poisons the cell. Other throwables escape before publication, so [resolve] can retry.
 */
internal class NativeLibraryLoadCell(
    private val loadLibrary: () -> Unit,
) {
    private var publishedLoadStatus: NativeJpegProcess.LibraryLoadStatus? = null

    @Synchronized
    internal fun resolve(): NativeJpegProcess.LibraryLoadStatus {
        publishedLoadStatus?.let { return it }
        val loadStatus = try {
            loadLibrary()
            NativeJpegProcess.LibraryLoadStatus.Loaded
        } catch (failure: UnsatisfiedLinkError) {
            if (failure.javaClass != UnsatisfiedLinkError::class.java) throw failure
            NativeJpegProcess.LibraryLoadStatus.CleanUnavailable
        } catch (_: SecurityException) {
            NativeJpegProcess.LibraryLoadStatus.CleanUnavailable
        } catch (_: Exception) {
            NativeJpegProcess.LibraryLoadStatus.Poisoned
        }
        return publish(loadStatus)
    }

    @Synchronized
    internal fun requireLibraryLoaded(): Unit =
        check(publishedLoadStatus == NativeJpegProcess.LibraryLoadStatus.Loaded) {
            "Native JPEG facade is unavailable"
        }

    private fun publish(loadStatus: NativeJpegProcess.LibraryLoadStatus): NativeJpegProcess.LibraryLoadStatus {
        check(publishedLoadStatus == null)
        publishedLoadStatus = loadStatus
        return loadStatus
    }
}
