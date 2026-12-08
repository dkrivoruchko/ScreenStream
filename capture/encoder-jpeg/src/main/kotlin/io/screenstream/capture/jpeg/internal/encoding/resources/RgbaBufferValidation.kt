package io.screenstream.capture.jpeg.internal.encoding.resources

import io.screenstream.capture.encoder.Rgba8888Layout
import java.nio.ByteBuffer

@JvmSynthetic
internal fun Rgba8888Layout.isExactWritableDirectBuffer(buffer: ByteBuffer): Boolean =
    buffer.isDirect && !buffer.isReadOnly && (buffer.position() == 0) && (buffer.limit() == byteCount) && (buffer.capacity() == byteCount)
