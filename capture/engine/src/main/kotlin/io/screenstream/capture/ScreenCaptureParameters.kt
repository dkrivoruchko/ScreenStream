package io.screenstream.capture

import androidx.annotation.CheckResult
import androidx.annotation.FloatRange
import androidx.annotation.IntRange

/**
 * Immutable parameters requested for screen capture.
 *
 * Source selection, crop, rotation, mirror, and output sizing are applied in that order. Instances
 * use structural equality across the public capture properties, and all nested parameter values are immutable.
 * Output is opaque, top-down RGBA; [ColorMode] states the color assumptions.
 *
 * @property sourceRegion source area selected before crop and transforms. Defaults to
 *     [SourceRegion.Full].
 * @property crop nonnegative pixel insets in the unrotated selected-region coordinate space.
 *     Defaults to [CropInsetsPx.ZERO].
 * @property outputSize requested final-image sizing policy. Defaults to a factor of `0.5`.
 * @property rotation clockwise rotation applied after crop. Defaults to [Rotation.Degrees0].
 * @property mirror reflection in the already-rotated image. Defaults to [Mirror.None].
 * @property colorMode output color conversion. Defaults to [ColorMode.Color].
 * @property frameRate timing policy for fresh-read grants. Defaults to [FrameRate.Auto].
 */
public class ScreenCaptureParameters(
    public val sourceRegion: SourceRegion = SourceRegion.Full,
    public val crop: CropInsetsPx = CropInsetsPx.ZERO,
    public val outputSize: OutputSize = OutputSize.ScaleFactor(0.5),
    public val rotation: Rotation = Rotation.Degrees0,
    public val mirror: Mirror = Mirror.None,
    public val colorMode: ColorMode = ColorMode.Color,
    public val frameRate: FrameRate = FrameRate.Auto,
) {
    @JvmSynthetic
    internal fun hasSameImageSettingsAs(other: ScreenCaptureParameters): Boolean =
        (sourceRegion == other.sourceRegion) &&
                (crop == other.crop) &&
                (outputSize == other.outputSize) &&
                (rotation == other.rotation) &&
                (mirror == other.mirror) &&
                (colorMode == other.colorMode)

    public override fun equals(other: Any?): Boolean =
        this === other || (other is ScreenCaptureParameters) && hasSameImageSettingsAs(other) && (frameRate == other.frameRate)

    public override fun hashCode(): Int {
        var result: Int = sourceRegion.hashCode()
        result = (31 * result) + crop.hashCode()
        result = (31 * result) + outputSize.hashCode()
        result = (31 * result) + rotation.hashCode()
        result = (31 * result) + mirror.hashCode()
        result = (31 * result) + colorMode.hashCode()
        result = (31 * result) + frameRate.hashCode()
        return result
    }

    public override fun toString(): String =
        "ScreenCaptureParameters(" +
                "sourceRegion=$sourceRegion, " +
                "crop=$crop, " +
                "outputSize=$outputSize, " +
                "rotation=$rotation, " +
                "mirror=$mirror, " +
                "colorMode=$colorMode, " +
                "frameRate=$frameRate)"

    /**
     * Creates a new request with selected properties replaced.
     *
     * Omitted properties retain their current values. The copy shares immutable component values.
     * The session validates geometry-dependent constraints when it resolves the request.
     *
     * @param sourceRegion replacement source region.
     * @param crop replacement crop insets.
     * @param outputSize replacement output-sizing policy.
     * @param rotation replacement clockwise rotation.
     * @param mirror replacement oriented-image mirror.
     * @param colorMode replacement color mode.
     * @param frameRate replacement timing policy for fresh-read grants.
     * @return a new [ScreenCaptureParameters] containing the supplied and retained values.
     */
    @CheckResult
    public fun copy(
        sourceRegion: SourceRegion = this.sourceRegion,
        crop: CropInsetsPx = this.crop,
        outputSize: OutputSize = this.outputSize,
        rotation: Rotation = this.rotation,
        mirror: Mirror = this.mirror,
        colorMode: ColorMode = this.colorMode,
        frameRate: FrameRate = this.frameRate,
    ): ScreenCaptureParameters = ScreenCaptureParameters(
        sourceRegion = sourceRegion,
        crop = crop,
        outputSize = outputSize,
        rotation = rotation,
        mirror = mirror,
        colorMode = colorMode,
        frameRate = frameRate,
    )
}

/**
 * Source area selected in authoritative capture coordinates before crop and other transforms.
 * Upstream resampling can mix pixels across the selection boundary. Do not use it for privacy redaction.
 */
public enum class SourceRegion {
    /** The complete capture area. */
    Full,

    /**
     * The left half, spanning `x = 0` until `width / 2`.
     *
     * A half-width selection requires an authoritative width of at least two pixels.
     */
    LeftHalf,

    /**
     * The right half, spanning `x = width / 2` until `width`.
     *
     * For an odd width this region owns the final column. A half-width selection requires an
     * authoritative width of at least two pixels.
     */
    RightHalf,
}

/**
 * Immutable nonnegative crop insets in pixels, measured in the unrotated selected-region coordinate space.
 * Instances use structural equality.
 *
 * Insets select content; they are not a privacy-redaction boundary. Whether the insets leave
 * nonempty content is validated later against authoritative capture geometry.
 *
 * @property left pixels removed from the selected region's left edge.
 * @property top pixels removed from the selected region's top edge.
 * @property right pixels removed from the selected region's right edge.
 * @property bottom pixels removed from the selected region's bottom edge.
 * @throws IllegalArgumentException if any inset is negative.
 */
public class CropInsetsPx(
    @param:IntRange(from = 0) @get:IntRange(from = 0) public val left: Int,
    @param:IntRange(from = 0) @get:IntRange(from = 0) public val top: Int,
    @param:IntRange(from = 0) @get:IntRange(from = 0) public val right: Int,
    @param:IntRange(from = 0) @get:IntRange(from = 0) public val bottom: Int,
) {
    init {
        require(left >= 0) { "left must be non-negative" }
        require(top >= 0) { "top must be non-negative" }
        require(right >= 0) { "right must be non-negative" }
        require(bottom >= 0) { "bottom must be non-negative" }
    }

    public override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CropInsetsPx) return false

        return (left == other.left) && (top == other.top) && (right == other.right) && (bottom == other.bottom)
    }

    public override fun hashCode(): Int {
        var result: Int = left.hashCode()
        result = (31 * result) + top.hashCode()
        result = (31 * result) + right.hashCode()
        result = (31 * result) + bottom.hashCode()
        return result
    }

    public override fun toString(): String = "CropInsetsPx(left=$left, top=$top, right=$right, bottom=$bottom)"

    public companion object {
        /** No crop on any edge. */
        public val ZERO: CropInsetsPx = CropInsetsPx(left = 0, top = 0, right = 0, bottom = 0)
    }
}

/**
 * Final-image sizing policy applied after source selection, crop, rotation, and mirror.
 *
 * On API 32 or later, reducing both axes can use a smaller capture surface that preserves the full
 * source aspect ratio and aligns the final crop edges to surface pixel boundaries. The engine may
 * reuse a larger compatible surface. Upstream resampling can change pixel values even for the same
 * final dimensions.
 *
 * Implementations are immutable structural values. Geometry-dependent arithmetic that cannot
 * produce valid dimensions is reported by the session as [ScreenCaptureProblem.InvalidRequest].
 * Valid dimensions whose RGBA layout exceeds addressable size are reported as
 * [ScreenCaptureProblem.ResourceExhausted].
 */
public sealed interface OutputSize {

    /**
     * Scales both oriented dimensions by [factor].
     *
     * Each dimension is calculated in binary64 as `floor(dimension * factor + 0.5)`. A finite result
     * in `0..Int.MAX_VALUE` is clamped only to a minimum of one pixel; a nonfinite or out-of-range
     * result is reported by the session as [ScreenCaptureProblem.InvalidRequest].
     *
     * @property factor finite factor strictly greater than zero.
     * @throws IllegalArgumentException if [factor] is non-finite or not positive.
     */
    public class ScaleFactor(
        @param:FloatRange(from = 0.0, fromInclusive = false, to = Double.MAX_VALUE)
        @get:FloatRange(from = 0.0, fromInclusive = false, to = Double.MAX_VALUE)
        public val factor: Double,
    ) : OutputSize {
        init {
            require(factor.isFinite() && (factor > 0.0)) { "factor must be finite and positive" }
        }

        public override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ScaleFactor) return false

            return factor == other.factor
        }

        public override fun hashCode(): Int = factor.hashCode()

        public override fun toString(): String = "ScaleFactor(factor=$factor)"
    }

    /**
     * Derives final image dimensions from positive target bounds.
     *
     * The default [ContentMode.AspectFit] can upscale or downscale. It uses a common scale before pixel rounding and
     * adds no padding, so one final dimension may be smaller than its bound. For example, a `1920×1080` image fitted
     * within `1280×1280` becomes `1280×720`. [ContentMode.Stretch] uses the exact supplied width and height and can
     * distort the image.
     *
     * @property widthPx positive target width in pixels.
     * @property heightPx positive target height in pixels.
     * @property contentMode policy for fitting content into the target. Defaults to
     *     [ContentMode.AspectFit].
     * @throws IllegalArgumentException if [widthPx] or [heightPx] is not positive.
     */
    public class TargetSize(
        @param:IntRange(from = 1) @get:IntRange(from = 1) public val widthPx: Int,
        @param:IntRange(from = 1) @get:IntRange(from = 1) public val heightPx: Int,
        public val contentMode: ContentMode = ContentMode.AspectFit,
    ) : OutputSize {
        init {
            require(widthPx > 0) { "widthPx must be positive" }
            require(heightPx > 0) { "heightPx must be positive" }
        }

        public override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is TargetSize) return false

            return (widthPx == other.widthPx) && (heightPx == other.heightPx) && (contentMode == other.contentMode)
        }

        public override fun hashCode(): Int {
            var result: Int = widthPx.hashCode()
            result = (31 * result) + heightPx.hashCode()
            result = (31 * result) + contentMode.hashCode()
            return result
        }

        public override fun toString(): String =
            "TargetSize(widthPx=$widthPx, heightPx=$heightPx, contentMode=$contentMode)"
    }

    /** Policy for deriving final image dimensions from [TargetSize] bounds. */
    public enum class ContentMode {
        /** Uses the exact target width and height, allowing aspect-ratio distortion. */
        Stretch,

        /**
         * Fits the oriented image inside the requested bounds using one scale and no padding.
         *
         * The non-limiting dimension rounds to the nearest pixel with half-pixel ties up and a minimum
         * of one pixel. Pixel rounding can change the final aspect ratio.
         */
        AspectFit,
    }
}

/**
 * Clockwise rotation applied after source selection and crop.
 *
 * @property degrees clockwise angle in degrees: 0, 90, 180, or 270.
 */
public enum class Rotation(public val degrees: Int) {
    /** No rotation. */
    Degrees0(0),

    /** A 90-degree clockwise rotation; exchanges oriented width and height. */
    Degrees90(90),

    /** A 180-degree clockwise rotation. */
    Degrees180(180),

    /** A 270-degree clockwise rotation; exchanges oriented width and height. */
    Degrees270(270),
}

/** Reflection applied in the coordinate space of the already-rotated image. */
public enum class Mirror {
    /** No reflection. */
    None,

    /** Reflects left and right in the rotated image. */
    Horizontal,

    /** Reflects top and bottom in the rotated image. */
    Vertical,
}

/**
 * Color conversion applied after source handling and output sizing. The opaque, top-down capture
 * RGBA image uses a nominal SDR/sRGB interpretation. An
 * explicitly observed Display P3 source is rejected on API 33 and later; other gamut and HDR
 * detection or conversion is outside this contract.
 *
 * Shader precision can affect the resulting channel values.
 */
public enum class ColorMode {
    /** Keeps the sampled RGB channels. */
    Color,

    /**
     * Applies opaque gamma-coded grayscale to the capture image.
     *
     * For quantized capture channels `R`, `G`, and `B`, the reference grayscale RGB value is
     * `(77 * R + 150 * G + 29 * B + 128) shr 8`.
     */
    Grayscale,
}
