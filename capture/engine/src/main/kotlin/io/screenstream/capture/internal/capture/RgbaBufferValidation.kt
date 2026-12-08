package io.screenstream.capture.internal.capture

import java.nio.ByteBuffer

/**
 * Returns true for a direct writable view with position zero and both limit and capacity equal to the positive
 * [expectedByteCount]. The caller's layout supplies the RGBA format and dimensions.
 */
@JvmSynthetic
internal fun ByteBuffer.isExactWritableRgbaCarrier(expectedByteCount: Int): Boolean =
    (expectedByteCount > 0) && isDirect && !isReadOnly && (position() == 0) && (limit() == expectedByteCount) && (capacity() == expectedByteCount)
