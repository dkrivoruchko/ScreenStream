package io.screenstream.capture.vnc

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * RFB TrueColor format using the exact negotiated fields.
 *
 * Channel maxima must be positive `2^n - 1` values that fit in an unsigned 16-bit field. Shifted masks
 * must fit in the pixel width and be disjoint.
 *
 * @property bitsPerPixel negotiated pixel width of 8, 16, or 32 bits.
 * @property byteOrder negotiated order for multibyte pixels.
 * @property depth negotiated wire depth in `1..bitsPerPixel`. It also governs ZRLE compact pixel width.
 * @throws IllegalArgumentException if the pixel format is invalid.
 */
public class RfbTrueColorPixelFormat(
    public val bitsPerPixel: Int,
    public val byteOrder: ByteOrder,
    public val redMax: Int,
    public val greenMax: Int,
    public val blueMax: Int,
    public val redShift: Int,
    public val greenShift: Int,
    public val blueShift: Int,
    public val depth: Int,
) {
    @get:JvmSynthetic
    internal val bytesPerPixel: Int

    @get:JvmSynthetic
    internal val compactBytesPerPixel: Int

    @get:JvmSynthetic
    internal val compactPixelShift: Int

    init {
        require(bitsPerPixel == 8 || bitsPerPixel == 16 || bitsPerPixel == 32) { "RFB pixel width must be 8, 16 or 32" }
        require(depth in 1..bitsPerPixel) { "RFB depth must fit the pixel width" }
        val redMask = componentMask(redMax, redShift)
        val greenMask = componentMask(greenMax, greenShift)
        val blueMask = componentMask(blueMax, blueShift)
        require(redMask and greenMask == 0L && redMask and blueMask == 0L && greenMask and blueMask == 0L) {
            "RFB color masks overlap"
        }

        val rgbMask = redMask or greenMask or blueMask
        val fitsLowThreeBytes = rgbMask ushr 24 == 0L
        val fitsHighThreeBytes = rgbMask and 0xffL == 0L
        val usesThreeBytePixels = bitsPerPixel == 32 && depth <= 24 && (fitsLowThreeBytes || fitsHighThreeBytes)
        bytesPerPixel = bitsPerPixel / Byte.SIZE_BITS
        compactBytesPerPixel = if (usesThreeBytePixels) 3 else bytesPerPixel
        compactPixelShift = if (usesThreeBytePixels && !fitsLowThreeBytes) Byte.SIZE_BITS else 0
    }

    /** Returns a validated format with the supplied fields replaced. */
    internal fun copy(
        bitsPerPixel: Int = this.bitsPerPixel,
        byteOrder: ByteOrder = this.byteOrder,
        redMax: Int = this.redMax,
        greenMax: Int = this.greenMax,
        blueMax: Int = this.blueMax,
        redShift: Int = this.redShift,
        greenShift: Int = this.greenShift,
        blueShift: Int = this.blueShift,
        depth: Int = this.depth,
    ): RfbTrueColorPixelFormat = RfbTrueColorPixelFormat(
        bitsPerPixel = bitsPerPixel,
        byteOrder = byteOrder,
        redMax = redMax,
        greenMax = greenMax,
        blueMax = blueMax,
        redShift = redShift,
        greenShift = greenShift,
        blueShift = blueShift,
        depth = depth,
    )

    public override fun equals(other: Any?): Boolean =
        other is RfbTrueColorPixelFormat &&
                bitsPerPixel == other.bitsPerPixel && byteOrder == other.byteOrder &&
                redMax == other.redMax && greenMax == other.greenMax && blueMax == other.blueMax &&
                redShift == other.redShift && greenShift == other.greenShift && blueShift == other.blueShift &&
                depth == other.depth

    public override fun hashCode(): Int {
        var result = bitsPerPixel
        result = 31 * result + byteOrder.hashCode()
        result = 31 * result + redMax
        result = 31 * result + greenMax
        result = 31 * result + blueMax
        result = 31 * result + redShift
        result = 31 * result + greenShift
        result = 31 * result + blueShift
        result = 31 * result + depth
        return result
    }

    public override fun toString(): String =
        "RfbTrueColorPixelFormat(bitsPerPixel=$bitsPerPixel, byteOrder=$byteOrder, redMax=$redMax, greenMax=$greenMax, " +
                "blueMax=$blueMax, redShift=$redShift, greenShift=$greenShift, blueShift=$blueShift, depth=$depth)"

    private fun componentMask(maximum: Int, shift: Int): Long {
        require(maximum in 1..0xffff && maximum and (maximum + 1) == 0) { "Invalid RFB channel maximum" }
        require(shift in 0..<bitsPerPixel) { "Invalid RFB channel shift" }
        val mask = maximum.toLong() shl shift
        require(mask ushr bitsPerPixel == 0L) { "RFB channel mask exceeds the pixel width" }
        return mask
    }

    @JvmSynthetic
    internal fun packPixel(rgba: ByteBuffer, offset: Int): Int =
        packPixel(rgba.get(offset), rgba.get(offset + 1), rgba.get(offset + 2))

    @JvmSynthetic
    internal fun packPixel(red: Byte, green: Byte, blue: Byte): Int =
        (scaleChannel(red, redMax) shl redShift) or
                (scaleChannel(green, greenMax) shl greenShift) or
                (scaleChannel(blue, blueMax) shl blueShift)

    @JvmSynthetic
    internal fun writePixel(destination: ByteArray, offset: Int, pixel: Int, byteCount: Int) {
        val littleEndian = byteOrder == ByteOrder.LITTLE_ENDIAN
        for (index in 0..<byteCount) {
            val shift = (if (littleEndian) index else byteCount - index - 1) * Byte.SIZE_BITS
            destination[offset + index] = (pixel ushr shift).toByte()
        }
    }

    private fun scaleChannel(component: Byte, maximum: Int): Int =
        ((component.toInt() and 0xff) * maximum + 127) / 255
}
