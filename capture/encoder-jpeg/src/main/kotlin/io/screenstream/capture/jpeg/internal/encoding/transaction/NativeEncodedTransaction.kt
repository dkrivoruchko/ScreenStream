package io.screenstream.capture.jpeg.internal.encoding.transaction

import io.screenstream.capture.jpeg.internal.encoding.NativeSegmentSink
import java.nio.ByteBuffer

/**
 * Owns managed segments for one synchronous JNI invocation. The segments are already exact-sized and transfer
 * into immutable storage without a second byte copy.
 */
internal class NativeEncodedTransaction : ManagedEncodedTransaction() {
    internal val segmentSink: NativeSegmentSink = NativeSegmentSink(this)

    /**
     * Synchronously copies an exact, nonempty direct view at position zero without retaining it. Advances the
     * managed byte count only after copying and appending the segment.
     */
    internal fun copyNativeSegment(nativeSegmentView: ByteBuffer, segmentByteCount: Int) {
        requireOpenProducer()
        if ((segmentByteCount <= 0) ||
            (!nativeSegmentView.isDirect) ||
            (nativeSegmentView.position() != 0) ||
            (nativeSegmentView.limit() != segmentByteCount) ||
            (nativeSegmentView.remaining() != segmentByteCount) ||
            (nativeSegmentView.capacity() != segmentByteCount)
        ) {
            recordFaultAndThrow(kind = FailureKind.InternalFailure)
        }

        val projectedByteCount = checkedByteCountAfterWrite(segmentByteCount)
        val managedSegment = try {
            ByteArray(segmentByteCount)
        } catch (allocationFailure: OutOfMemoryError) {
            recordFaultAndThrow(kind = FailureKind.ResourceExhausted, cause = allocationFailure)
        }

        try {
            nativeSegmentView.get(managedSegment)
        } catch (failure: Exception) {
            recordFaultAndThrow(kind = FailureKind.InternalFailure, cause = failure)
        }
        try {
            appendSegment(managedSegment)
        } catch (allocationFailure: OutOfMemoryError) {
            recordFaultAndThrow(kind = FailureKind.ResourceExhausted, cause = allocationFailure)
        } catch (failure: Exception) {
            recordFaultAndThrow(kind = FailureKind.InternalFailure, cause = failure)
        }
        recordAcceptedByteCount(projectedByteCount)
    }

    /** Call after invocation exit and before commit or abort. A recorded sink fault remains available for classification. */
    internal fun closeSegmentSink() {
        closeProducer()
    }

    override fun buildExactSegments(segments: List<ByteArray>): Array<ByteArray>? = try {
        segments.toTypedArray()
    } catch (allocationFailure: OutOfMemoryError) {
        recordFault(FailureKind.ResourceExhausted, allocationFailure)
        null
    }
}
