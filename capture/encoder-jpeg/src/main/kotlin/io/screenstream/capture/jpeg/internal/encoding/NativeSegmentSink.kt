package io.screenstream.capture.jpeg.internal.encoding

import io.screenstream.capture.jpeg.internal.encoding.transaction.NativeEncodedTransaction
import java.nio.ByteBuffer

/**
 * JNI enters [copyNativeSegment] with a borrowed native view, which is copied synchronously and never retained.
 * JNI can free the backing segment as soon as the callback returns or throws.
 */
internal class NativeSegmentSink(private val transaction: NativeEncodedTransaction) {
    internal fun copySegment(nativeSegmentView: ByteBuffer, segmentByteCount: Int) {
        transaction.copyNativeSegment(nativeSegmentView, segmentByteCount)
    }

    @Suppress("unused")
    private fun copyNativeSegment(nativeSegmentView: ByteBuffer, segmentByteCount: Int) {
        copySegment(nativeSegmentView, segmentByteCount)
    }
}
