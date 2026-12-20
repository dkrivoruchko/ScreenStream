package io.screenstream.capture.sink

import java.nio.ByteBuffer

/**
 * A tightly packed, top-down image with opaque pixels in R, G, B, A byte order. Both byte counts fit in [Int].
 *
 * @property widthPx positive width in pixels.
 * @property heightPx positive height in pixels.
 * @property rowByteCount bytes in an unpadded row, equal to [widthPx] times [BYTES_PER_PIXEL].
 * @property byteCount bytes in the full image, equal to [rowByteCount] times [heightPx].
 */
public class Rgba8888Layout private constructor(
    public val widthPx: Int,
    public val heightPx: Int,
    public val rowByteCount: Int,
    public val byteCount: Int,
) {
    /** Compares width and height. Different shapes can have the same byte count. */
    public fun hasSameDimensionsAs(other: Rgba8888Layout): Boolean =
        (widthPx == other.widthPx) && (heightPx == other.heightPx)

    @JvmSynthetic
    internal fun acceptsReadbackBuffer(buffer: ByteBuffer): Boolean =
        buffer.isDirect && !buffer.isReadOnly && (buffer.position() == 0) && (buffer.limit() == byteCount) && (buffer.capacity() == byteCount)

    public companion object {
        /** Each channel occupies one byte. */
        public const val BYTES_PER_PIXEL: Int = 4

        /**
         * Calculates the row and total byte counts for the given pixel dimensions.
         *
         * @throws IllegalArgumentException if either dimension is nonpositive.
         * @throws ArithmeticException if the row or total byte count exceeds [Int.MAX_VALUE].
         */
        public fun create(widthPx: Int, heightPx: Int): Rgba8888Layout {
            require(widthPx > 0)
            require(heightPx > 0)
            val rowByteCount = Math.multiplyExact(widthPx.toLong(), BYTES_PER_PIXEL.toLong())
            if (rowByteCount > Int.MAX_VALUE.toLong()) {
                throw ArithmeticException("RGBA row exceeds the addressable Int range")
            }
            val byteCount = Math.multiplyExact(rowByteCount, heightPx.toLong())
            if (byteCount > Int.MAX_VALUE.toLong()) {
                throw ArithmeticException("RGBA carrier exceeds the addressable Int range")
            }
            return Rgba8888Layout(
                widthPx = widthPx,
                heightPx = heightPx,
                rowByteCount = rowByteCount.toInt(),
                byteCount = byteCount.toInt(),
            )
        }
    }
}
