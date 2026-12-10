package io.screenstream.capture.vnc

/** Nonempty rectangle in framebuffer coordinates. Coordinates and dimensions fit RFB unsigned 16-bit fields. */
public class RfbRectangle(public val x: Int, public val y: Int, public val width: Int, public val height: Int) {
    init {
        require(x in 0..MAX_RFB_DIMENSION && y in 0..MAX_RFB_DIMENSION) { "Invalid RFB rectangle origin" }
        require(width in 1..MAX_RFB_DIMENSION && height in 1..MAX_RFB_DIMENSION) { "Invalid RFB rectangle size" }
    }

    public override fun equals(other: Any?): Boolean =
        other is RfbRectangle && x == other.x && y == other.y && width == other.width && height == other.height

    public override fun hashCode(): Int {
        var result = x
        result = 31 * result + y
        result = 31 * result + width
        result = 31 * result + height
        return result
    }

    public override fun toString(): String = "RfbRectangle(x=$x, y=$y, width=$width, height=$height)"
}

@field:JvmSynthetic
internal const val MAX_RFB_DIMENSION: Int = 0xffff
