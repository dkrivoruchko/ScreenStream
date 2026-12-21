package io.screenstream.capture.vnc

/**
 * Fields in RFB wire order. [Viewer.setPixelFormat] validates the complete description.
 *
 * Use true color with 8, 16 or 32 bits per pixel and [depth] from 1 through [bitsPerPixel].
 * Each channel maximum must be in `1..65535` and one less than a power of two.
 * The shifted channel masks must fit the pixel without overlapping.
 */
public class PixelFormat(
    public val bitsPerPixel: Int,
    public val depth: Int,
    public val bigEndian: Boolean,
    public val trueColor: Boolean,
    public val redMax: Int,
    public val greenMax: Int,
    public val blueMax: Int,
    public val redShift: Int,
    public val greenShift: Int,
    public val blueShift: Int,
) {
    public override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PixelFormat) return false
        return bitsPerPixel == other.bitsPerPixel && depth == other.depth &&
                bigEndian == other.bigEndian && trueColor == other.trueColor &&
                redMax == other.redMax && greenMax == other.greenMax && blueMax == other.blueMax &&
                redShift == other.redShift && greenShift == other.greenShift && blueShift == other.blueShift
    }

    public override fun hashCode(): Int {
        var result = bitsPerPixel
        result = 31 * result + depth
        result = 31 * result + bigEndian.hashCode()
        result = 31 * result + trueColor.hashCode()
        result = 31 * result + redMax
        result = 31 * result + greenMax
        result = 31 * result + blueMax
        result = 31 * result + redShift
        result = 31 * result + greenShift
        return 31 * result + blueShift
    }

    internal fun isSupported(): Boolean {
        if (!trueColor || depth !in 1..bitsPerPixel || (bitsPerPixel != 8 && bitsPerPixel != 16 && bitsPerPixel != 32)) return false
        if (!validChannel(redMax, redShift) || !validChannel(greenMax, greenShift) || !validChannel(blueMax, blueShift)) return false
        val red = redMax shl redShift
        val green = greenMax shl greenShift
        val blue = blueMax shl blueShift
        return red and green == 0 && red and blue == 0 && green and blue == 0
    }

    private fun validChannel(max: Int, shift: Int): Boolean =
        max in 1..65535 && max and (max + 1) == 0 && shift in 0..(bitsPerPixel - max.countOneBits())

    internal companion object {
        val RGBA = PixelFormat(32, 24, bigEndian = false, trueColor = true, 255, 255, 255, 0, 8, 16)
    }
}
