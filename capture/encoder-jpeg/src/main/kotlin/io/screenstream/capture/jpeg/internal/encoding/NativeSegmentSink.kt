package io.screenstream.capture.jpeg.internal.encoding

import io.screenstream.capture.jpeg.internal.storage.JpegBlocks
import java.nio.ByteBuffer

/** [output] belongs to the caller and is bound only for the duration of the native call. */
internal class NativeSegmentSink {
    internal var output: JpegBlocks? = null

    // JNI looks up this callback by name. Copy the segment before returning because native code
    // may free it immediately afterward. Never retain the view or any alias.
    // Return false only for recorded resource exhaustion. Let other failures propagate through JNI.
    @Suppress("unused")
    private fun copyNativeSegment(view: ByteBuffer, segmentByteCount: Int): Boolean {
        val blocks = checkNotNull(output)
        val copied = blocks.copyNativeSegment(view, segmentByteCount)
        if (!copied) check(blocks.failure == JpegBlocks.Failure.ResourceExhausted)
        return copied
    }
}
