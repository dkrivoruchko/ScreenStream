package io.screenstream.capture.internal.capture

import io.screenstream.capture.ColorMode
import io.screenstream.capture.Mirror
import io.screenstream.capture.OutputSize
import io.screenstream.capture.Rotation
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.SourceRegion
import kotlin.math.floor

/**
 * Independent CPU reference for the fixture's known identity-grid input. [Case] supplies the logical source dimensions.
 * [expected] resolves the retained rectangle and output dimensions. It maps each output pixel to crop-relative
 * source pixels, adds the crop origin, and normalizes by the logical source dimensions before sampling the target.
 * The result is top-down opaque RGBA. The downscaled case supplies pixels from a producer already at target size.
 */
internal object RawPixelOracle {
    internal enum class TargetMode { Full, Downscaled, }

    internal class Case(
        internal val name: String,
        internal val parameters: ScreenCaptureParameters,
        internal val logicalWidthPx: Int,
        internal val logicalHeightPx: Int,
        internal val targetImage: TargetImage,
        internal val expectedTargetMode: TargetMode,
        internal val expectedTargetWidthPx: Int,
        internal val expectedTargetHeightPx: Int,
        internal val expectedOutputWidthPx: Int,
        internal val expectedOutputHeightPx: Int,
    )

    internal class TargetImage private constructor(
        internal val widthPx: Int,
        internal val heightPx: Int,
        pixels: IntArray,
    ) {
        private val topDownArgbPixels: IntArray = pixels.copyOf()

        init {
            require(topDownArgbPixels.size == (widthPx * heightPx))
        }

        internal fun copyTopDownArgbPixels(): IntArray = topDownArgbPixels.copyOf()

        internal fun rgbChannelAt(x: Int, y: Int, channel: Int): Int {
            val pixel = topDownArgbPixels[(y * widthPx) + x]
            return when (channel) {
                0 -> (pixel ushr 16) and 0xFF
                1 -> (pixel ushr 8) and 0xFF
                2 -> pixel and 0xFF
                else -> error("RGB channel must be 0, 1, or 2")
            }
        }

        internal companion object {
            internal fun create(widthPx: Int, heightPx: Int, pixels: IntArray): TargetImage =
                TargetImage(widthPx, heightPx, pixels)
        }
    }

    internal class ExpectedImage(
        internal val widthPx: Int,
        internal val heightPx: Int,
        pixels: ByteArray,
    ) {
        private val topDownRgbaPixels: ByteArray = pixels.copyOf()

        init {
            require(topDownRgbaPixels.size == widthPx * heightPx * RGBA_CHANNEL_COUNT)
        }

        internal fun channelAt(x: Int, y: Int, channel: Int): Int =
            topDownRgbaPixels[(((y * widthPx) + x) * RGBA_CHANNEL_COUNT) + channel].toInt() and 0xFF
    }

    internal val fiveByThreeTarget: TargetImage = TargetImage.create(
        widthPx = 5,
        heightPx = 3,
        pixels = intArrayOf(
            0xFFFF0000.toInt(), 0xFFB34D26.toInt(), 0xFF000000.toInt(), 0xFF00FFFF.toInt(), 0xFF00FF00.toInt(),
            0xFFFF00FF.toInt(), 0xFF404040.toInt(), 0xFF808080.toInt(), 0xFFC0C0C0.toInt(), 0xFFFFFFFF.toInt(),
            0xFF0000FF.toInt(), 0xFF7030B0.toInt(), 0xFF26994D.toInt(), 0xFF008080.toInt(), 0xFFFFFF00.toInt(),
        ),
    )

    internal val expandedTenBySixTarget: TargetImage = expandTwoByTwo(fiveByThreeTarget)

    internal fun expected(case: Case): ExpectedImage {
        val parameters = case.parameters
        val selectedLeftPx: Int
        val selectedRightPx: Int
        when (parameters.sourceRegion) {
            SourceRegion.Full -> {
                selectedLeftPx = 0
                selectedRightPx = case.logicalWidthPx
            }

            SourceRegion.LeftHalf -> {
                selectedLeftPx = 0
                selectedRightPx = case.logicalWidthPx / 2
            }

            SourceRegion.RightHalf -> {
                selectedLeftPx = case.logicalWidthPx / 2
                selectedRightPx = case.logicalWidthPx
            }
        }

        val crop = parameters.crop
        val sourceLeftPx = selectedLeftPx + crop.left
        val sourceTopPx = crop.top
        val sourceRightPx = selectedRightPx - crop.right
        val sourceBottomPx = case.logicalHeightPx - crop.bottom
        val croppedWidthPx = sourceRightPx - sourceLeftPx
        val croppedHeightPx = sourceBottomPx - sourceTopPx
        require(croppedWidthPx > 0 && croppedHeightPx > 0)

        val swapsAxes = (parameters.rotation == Rotation.Degrees90) || (parameters.rotation == Rotation.Degrees270)
        val orientedWidthPx = if (swapsAxes) croppedHeightPx else croppedWidthPx
        val orientedHeightPx = if (swapsAxes) croppedWidthPx else croppedHeightPx
        val outputDimensionsPx = resolveOutputDimensions(parameters.outputSize, orientedWidthPx, orientedHeightPx)
        check(outputDimensionsPx[0] == case.expectedOutputWidthPx) {
            "${case.name}: independently resolved width ${outputDimensionsPx[0]}, expected literal ${case.expectedOutputWidthPx}"
        }
        check(outputDimensionsPx[1] == case.expectedOutputHeightPx) {
            "${case.name}: independently resolved height ${outputDimensionsPx[1]}, expected literal ${case.expectedOutputHeightPx}"
        }
        check(case.targetImage.widthPx == case.expectedTargetWidthPx)
        check(case.targetImage.heightPx == case.expectedTargetHeightPx)
        when (case.expectedTargetMode) {
            TargetMode.Full -> {
                check(case.expectedTargetWidthPx == case.logicalWidthPx)
                check(case.expectedTargetHeightPx == case.logicalHeightPx)
            }

            TargetMode.Downscaled -> {
                check(case.expectedTargetWidthPx <= case.logicalWidthPx)
                check(case.expectedTargetHeightPx <= case.logicalHeightPx)
            }
        }

        val (outputWidth, outputHeight) = outputDimensionsPx
        val target = case.targetImage
        val fullTarget = case.expectedTargetMode == TargetMode.Full
        val retainedX = if (fullTarget) sourceLeftPx until sourceRightPx else 0 until target.widthPx
        val retainedY = if (fullTarget) sourceTopPx until sourceBottomPx else 0 until target.heightPx
        val pixels = ByteArray(outputWidth * outputHeight * RGBA_CHANNEL_COUNT)
        for (outputY in 0 until outputHeight) {
            for (outputX in 0 until outputWidth) {
                var orientedX = Coordinate((2L * outputX + 1) * orientedWidthPx, 2L * outputWidth)
                var orientedY = Coordinate((2L * outputY + 1) * orientedHeightPx, 2L * outputHeight)
                when (parameters.mirror) {
                    Mirror.None -> Unit
                    Mirror.Horizontal -> orientedX = orientedX.reflectedIn(orientedWidthPx)
                    Mirror.Vertical -> orientedY = orientedY.reflectedIn(orientedHeightPx)
                }

                val cropRelativeX: Coordinate
                val cropRelativeY: Coordinate
                when (parameters.rotation) {
                    Rotation.Degrees0 -> {
                        cropRelativeX = orientedX
                        cropRelativeY = orientedY
                    }

                    Rotation.Degrees90 -> {
                        cropRelativeX = orientedY
                        cropRelativeY = orientedX.reflectedIn(croppedHeightPx)
                    }

                    Rotation.Degrees180 -> {
                        cropRelativeX = orientedX.reflectedIn(croppedWidthPx)
                        cropRelativeY = orientedY.reflectedIn(croppedHeightPx)
                    }

                    Rotation.Degrees270 -> {
                        cropRelativeX = orientedY.reflectedIn(croppedWidthPx)
                        cropRelativeY = orientedX
                    }
                }

                val x = texelWeights(cropRelativeX, sourceLeftPx, case.logicalWidthPx, target.widthPx, retainedX)
                val y = texelWeights(cropRelativeY, sourceTopPx, case.logicalHeightPx, target.heightPx, retainedY)
                val quantized = IntArray(RGB_CHANNEL_COUNT) { channel ->
                    sampleBilinear(target, x, y, channel)
                }
                if (parameters.colorMode == ColorMode.Grayscale) {
                    val gray = ((77 * quantized[0]) + (150 * quantized[1]) + (29 * quantized[2]) + 128) shr 8
                    quantized.fill(gray)
                }
                val outputOffset = ((outputY * outputWidth) + outputX) * RGBA_CHANNEL_COUNT
                for (channel in 0 until RGB_CHANNEL_COUNT) {
                    pixels[outputOffset + channel] = quantized[channel].toByte()
                }
                pixels[outputOffset + ALPHA_CHANNEL] = 0xFF.toByte()
            }
        }
        return ExpectedImage(outputWidth, outputHeight, pixels)
    }

    private fun expandTwoByTwo(source: TargetImage): TargetImage {
        val expandedWidthPx = source.widthPx * 2
        val expandedHeightPx = source.heightPx * 2
        val expanded = IntArray(expandedWidthPx * expandedHeightPx)
        val sourcePixels = source.copyTopDownArgbPixels()
        for (sourceY in 0 until source.heightPx) {
            for (sourceX in 0 until source.widthPx) {
                val pixel = sourcePixels[(sourceY * source.widthPx) + sourceX]
                val expandedX = sourceX * 2
                val expandedY = sourceY * 2
                expanded[(expandedY * expandedWidthPx) + expandedX] = pixel
                expanded[(expandedY * expandedWidthPx) + expandedX + 1] = pixel
                expanded[((expandedY + 1) * expandedWidthPx) + expandedX] = pixel
                expanded[((expandedY + 1) * expandedWidthPx) + expandedX + 1] = pixel
            }
        }
        return TargetImage.create(expandedWidthPx, expandedHeightPx, expanded)
    }

    private fun resolveOutputDimensions(outputSize: OutputSize, orientedWidthPx: Int, orientedHeightPx: Int): IntArray =
        when (outputSize) {
            is OutputSize.ScaleFactor -> intArrayOf(
                maxOf(1, floor((orientedWidthPx * outputSize.factor) + 0.5).toInt()),
                maxOf(1, floor((orientedHeightPx * outputSize.factor) + 0.5).toInt()),
            )

            is OutputSize.TargetSize -> when (outputSize.contentMode) {
                OutputSize.ContentMode.Stretch -> intArrayOf(outputSize.widthPx, outputSize.heightPx)
                OutputSize.ContentMode.AspectFit -> {
                    val widthProduct = outputSize.widthPx.toLong() * orientedHeightPx.toLong()
                    val heightProduct = outputSize.heightPx.toLong() * orientedWidthPx.toLong()
                    if (widthProduct <= heightProduct) {
                        intArrayOf(
                            outputSize.widthPx,
                            ((widthProduct + (orientedWidthPx / 2L)) / orientedWidthPx.toLong())
                                .coerceIn(1L, outputSize.heightPx.toLong()).toInt(),
                        )
                    } else {
                        intArrayOf(
                            ((heightProduct + (orientedHeightPx / 2L)) / orientedHeightPx.toLong())
                                .coerceIn(1L, outputSize.widthPx.toLong()).toInt(),
                            outputSize.heightPx,
                        )
                    }
                }
            }
        }

    private class Coordinate(val numerator: Long, val denominator: Long) {
        fun reflectedIn(extentPx: Int): Coordinate = Coordinate(extentPx * denominator - numerator, denominator)
    }

    private class TexelWeights(
        val lower: Int,
        val upper: Int,
        val upperWeight: Long,
        val denominator: Long,
    ) {
        val lowerWeight: Long = denominator - upperWeight
    }

    private fun texelWeights(
        coordinate: Coordinate,
        cropOrigin: Int,
        logicalExtent: Int,
        targetExtent: Int,
        retained: IntRange,
    ): TexelWeights {
        // Express ((origin + coordinate) / logicalExtent) * targetExtent - 1/2 as a ratio.
        val normalizedDenominator = coordinate.denominator * logicalExtent
        val sourceNumerator = cropOrigin * coordinate.denominator + coordinate.numerator
        val denominator = 2 * normalizedDenominator
        val numerator = 2 * sourceNumerator * targetExtent - normalizedDenominator
        val lower = Math.floorDiv(numerator, denominator)
        // Clamp fetches to the retained rectangle while keeping the original interpolation weights.
        return TexelWeights(
            lower = lower.toInt().coerceIn(retained),
            upper = (lower.toInt() + 1).coerceIn(retained),
            upperWeight = numerator - lower * denominator,
            denominator = denominator,
        )
    }

    private fun sampleBilinear(target: TargetImage, x: TexelWeights, y: TexelWeights, channel: Int): Int {
        val top = target.rgbChannelAt(x.lower, y.lower, channel) * x.lowerWeight +
                target.rgbChannelAt(x.upper, y.lower, channel) * x.upperWeight
        val bottom = target.rgbChannelAt(x.lower, y.upper, channel) * x.lowerWeight +
                target.rgbChannelAt(x.upper, y.upper, channel) * x.upperWeight
        val numerator = top * y.lowerWeight + bottom * y.upperWeight
        val denominator = x.denominator * y.denominator
        return ((numerator + denominator / 2) / denominator).toInt()
    }

    private const val RGB_CHANNEL_COUNT = 3
    private const val RGBA_CHANNEL_COUNT = 4
    private const val ALPHA_CHANNEL = 3
}
