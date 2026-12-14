package io.screenstream.capture.jpeg.internal

import io.screenstream.capture.sink.Rgba8888Layout
import io.screenstream.capture.sink.RgbaPreparation
import java.nio.ByteBuffer

/**
 * The session keeps [buffer] out of circulation while this input is pending or in use.
 * Report copy failures through the original [preparation] even if the engine has requested another.
 */
internal class RgbaInput(
    val buffer: ByteBuffer,
    val preparation: RgbaPreparation,
    val metadata: FrameMetadata,
) {
    val layout: Rgba8888Layout get() = preparation.layout
}

internal fun checkRgbaBuffer(buffer: ByteBuffer, layout: Rgba8888Layout) {
    check(buffer.isDirect && !buffer.isReadOnly && buffer.position() == 0)
    check(buffer.limit() == layout.byteCount && buffer.capacity() == layout.byteCount)
}
