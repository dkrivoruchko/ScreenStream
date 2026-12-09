package io.screenstream.capture.internal.session.topology

import android.os.Build.VERSION_CODES
import io.screenstream.capture.CaptureGeometry
import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.ColorMode
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.ImageRect
import io.screenstream.capture.ImageSize
import io.screenstream.capture.Mirror
import io.screenstream.capture.OutputSize
import io.screenstream.capture.Rotation
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.SourceRegion
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.internal.capture.CapturePlan
import io.screenstream.capture.internal.capture.CaptureTargetMode
import kotlin.math.floor

/**
 * Resolves the selected and cropped rectangle before rotation and the final RGBA layout. The target minimum can
 * differ from the output extent, and Capture can retain a larger eligible target.
 *
 * Provisional source dimensions allow opening a full-source target with neutral 1 × 1 output. Requested
 * transforms, final output sizing, and Active wait for authoritative dimensions.
 *
 * On API 32+, authoritative uncut full-source geometry with a scale factor below one is eligible for a downscaled
 * target. The plan chooses the smallest integer multiple of the GCD-reduced aspect ratio that covers the
 * rotation-adjusted output. A multiple that reaches the source extent keeps the full target.
 */
internal sealed interface SessionPlanResolution {
    sealed class Resolved(
        internal val capturePlan: CapturePlan,
    ) : SessionPlanResolution

    class Provisional(capturePlan: CapturePlan) : Resolved(capturePlan)

    class Definitive(
        capturePlan: CapturePlan,
        internal val outputInfo: CaptureOutputInfo,
    ) : Resolved(capturePlan) {
        /** The exact layout shared by the Capture plan and encoder input layout reconciliation. */
        internal val rgbaLayout: Rgba8888Layout
            get() = capturePlan.rgbaLayout
    }

    class Rejected(
        internal val problem: ScreenCaptureProblem,
        internal val cause: Throwable?,
    ) : SessionPlanResolution

    companion object {
        internal fun resolve(
            requestedParameters: ScreenCaptureParameters,
            sourceWidthPx: Int,
            sourceHeightPx: Int,
            densityDpi: Int,
            platformSdkInt: Int,
            sourceDimensionsAreAuthoritative: Boolean,
        ): SessionPlanResolution {
            if (!sourceDimensionsAreAuthoritative) {
                return resolveProvisional(sourceWidthPx, sourceHeightPx, densityDpi)
            }
            if ((sourceWidthPx <= 0) || (sourceHeightPx <= 0) || (densityDpi <= 0)) {
                return Rejected(
                    problem = ScreenCaptureProblem.InvalidRequest,
                    cause = IllegalArgumentException("capture geometry must be positive"),
                )
            }

            val sourceRegionBounds = SourceRegionBounds.resolve(requestedParameters.sourceRegion, sourceWidthPx)
                ?: return Rejected(
                    problem = ScreenCaptureProblem.InvalidRequest,
                    cause = IllegalArgumentException("a half-region requires capture width of at least two"),
                )

            val crop = requestedParameters.crop
            val regionWidthPx = sourceRegionBounds.widthPx
            if ((crop.left >= regionWidthPx) || (crop.right >= (regionWidthPx - crop.left)) ||
                (crop.top >= sourceHeightPx) || (crop.bottom >= (sourceHeightPx - crop.top))
            ) {
                return Rejected(
                    problem = ScreenCaptureProblem.InvalidRequest,
                    cause = IllegalArgumentException("crop leaves no capture content"),
                )
            }

            val sourceLeftPx = sourceRegionBounds.leftPx + crop.left
            val sourceTopPx = crop.top
            val sourceRightPx = sourceRegionBounds.rightPx - crop.right
            val sourceBottomPx = sourceHeightPx - crop.bottom
            val croppedWidthPx = sourceRightPx - sourceLeftPx
            val croppedHeightPx = sourceBottomPx - sourceTopPx
            val orientedWidthPx: Int
            val orientedHeightPx: Int
            when (requestedParameters.rotation) {
                Rotation.Degrees0, Rotation.Degrees180 -> {
                    orientedWidthPx = croppedWidthPx
                    orientedHeightPx = croppedHeightPx
                }

                Rotation.Degrees90, Rotation.Degrees270 -> {
                    orientedWidthPx = croppedHeightPx
                    orientedHeightPx = croppedWidthPx
                }
            }

            val finalImageSize = resolveFinalImageSize(requestedParameters.outputSize, orientedWidthPx, orientedHeightPx)
                ?: return Rejected(
                    problem = ScreenCaptureProblem.InvalidRequest,
                    cause = IllegalArgumentException("output dimensions cannot be represented"),
                )
            val rgbaLayout = try {
                Rgba8888Layout.create(finalImageSize.widthPx, finalImageSize.heightPx)
            } catch (failure: ArithmeticException) {
                return Rejected(ScreenCaptureProblem.ResourceExhausted, failure)
            }

            val targetMode: CaptureTargetMode
            val minimumTargetWidthPx: Int
            val minimumTargetHeightPx: Int
            val scaleFactor = requestedParameters.outputSize as? OutputSize.ScaleFactor
            val isDownscaledTargetEligible = (platformSdkInt >= VERSION_CODES.S_V2) &&
                    (requestedParameters.sourceRegion == SourceRegion.Full) && (crop == CropInsetsPx.ZERO) && (scaleFactor != null) && (scaleFactor.factor < 1.0)
            if (isDownscaledTargetEligible) {
                val width = sourceWidthPx.toLong()
                val height = sourceHeightPx.toLong()
                var gcdCandidate = width
                var gcdRemainder = height
                while (gcdRemainder != 0L) {
                    val remainder = gcdCandidate % gcdRemainder
                    gcdCandidate = gcdRemainder
                    gcdRemainder = remainder
                }
                val greatestCommonDivisor = gcdCandidate
                val reducedWidth = width / greatestCommonDivisor
                val reducedHeight = height / greatestCommonDivisor
                val minTargetWidthPx: Long
                val minTargetHeightPx: Long
                when (requestedParameters.rotation) {
                    Rotation.Degrees0, Rotation.Degrees180 -> {
                        minTargetWidthPx = finalImageSize.widthPx.toLong()
                        minTargetHeightPx = finalImageSize.heightPx.toLong()
                    }

                    Rotation.Degrees90, Rotation.Degrees270 -> {
                        minTargetWidthPx = finalImageSize.heightPx.toLong()
                        minTargetHeightPx = finalImageSize.widthPx.toLong()
                    }
                }
                val minMultipleForWidth = minTargetWidthPx / reducedWidth +
                        if ((minTargetWidthPx % reducedWidth) == 0L) 0L else 1L
                val minMultipleForHeight = minTargetHeightPx / reducedHeight +
                        if ((minTargetHeightPx % reducedHeight) == 0L) 0L else 1L
                val aspectRatioMultiple = minOf(
                    greatestCommonDivisor,
                    maxOf(
                        1L,
                        maxOf(minMultipleForWidth, minMultipleForHeight),
                    ),
                )
                if (aspectRatioMultiple < greatestCommonDivisor) {
                    val downscaledWidth = reducedWidth * aspectRatioMultiple
                    val downscaledHeight = reducedHeight * aspectRatioMultiple
                    targetMode = CaptureTargetMode.Downscaled
                    minimumTargetWidthPx = downscaledWidth.toInt()
                    minimumTargetHeightPx = downscaledHeight.toInt()
                } else {
                    targetMode = CaptureTargetMode.Full
                    minimumTargetWidthPx = sourceWidthPx
                    minimumTargetHeightPx = sourceHeightPx
                }
            } else {
                targetMode = CaptureTargetMode.Full
                minimumTargetWidthPx = sourceWidthPx
                minimumTargetHeightPx = sourceHeightPx
            }
            return try {
                val geometry = CaptureGeometry.create(sourceWidthPx, sourceHeightPx, densityDpi)
                val appliedSourceRect = ImageRect.create(sourceLeftPx, sourceTopPx, sourceRightPx, sourceBottomPx)
                Definitive(
                    capturePlan = CapturePlan(
                        appliedSourceRect = appliedSourceRect,
                        rotation = requestedParameters.rotation,
                        mirror = requestedParameters.mirror,
                        colorMode = requestedParameters.colorMode,
                        sourceWidthPx = sourceWidthPx,
                        sourceHeightPx = sourceHeightPx,
                        densityDpi = densityDpi,
                        targetMode = targetMode,
                        minimumTargetWidthPx = minimumTargetWidthPx,
                        minimumTargetHeightPx = minimumTargetHeightPx,
                        rgbaLayout = rgbaLayout,
                    ),
                    outputInfo = CaptureOutputInfo.create(
                        parameters = requestedParameters,
                        captureGeometry = geometry,
                        appliedSourceRect = appliedSourceRect,
                        finalImageSize = finalImageSize,
                    ),
                )
            } catch (failure: Exception) {
                Rejected(ScreenCaptureProblem.InternalFailure, failure)
            }
        }

        private fun resolveProvisional(widthPx: Int, heightPx: Int, densityDpi: Int): SessionPlanResolution {
            if ((widthPx <= 0) || (heightPx <= 0) || (densityDpi <= 0)) {
                return Rejected(
                    problem = ScreenCaptureProblem.InvalidRequest,
                    cause = IllegalArgumentException("capture geometry must be positive"),
                )
            }
            return try {
                Provisional(
                    capturePlan = CapturePlan(
                        appliedSourceRect = ImageRect.create(0, 0, widthPx, heightPx),
                        rotation = Rotation.Degrees0,
                        mirror = Mirror.None,
                        colorMode = ColorMode.Color,
                        sourceWidthPx = widthPx,
                        sourceHeightPx = heightPx,
                        densityDpi = densityDpi,
                        targetMode = CaptureTargetMode.Full,
                        minimumTargetWidthPx = widthPx,
                        minimumTargetHeightPx = heightPx,
                        rgbaLayout = Rgba8888Layout.create(PROVISIONAL_OUTPUT_DIMENSION_PX, PROVISIONAL_OUTPUT_DIMENSION_PX),
                    ),
                )
            } catch (failure: Exception) {
                Rejected(ScreenCaptureProblem.InternalFailure, failure)
            }
        }

        private fun resolveFinalImageSize(outputSize: OutputSize, orientedWidthPx: Int, orientedHeightPx: Int): ImageSize? =
            when (outputSize) {
                is OutputSize.ScaleFactor -> {
                    val scaledWidth = orientedWidthPx.toDouble() * outputSize.factor
                    val scaledHeight = orientedHeightPx.toDouble() * outputSize.factor
                    val roundedWidth = floor(scaledWidth + 0.5)
                    val roundedHeight = floor(scaledHeight + 0.5)
                    if (!scaledWidth.isFinite() || !scaledHeight.isFinite() ||
                        !roundedWidth.isFinite() || !roundedHeight.isFinite() ||
                        (roundedWidth !in (0.0..Int.MAX_VALUE.toDouble())) ||
                        (roundedHeight !in (0.0..Int.MAX_VALUE.toDouble()))
                    ) {
                        null
                    } else {
                        ImageSize.create(maxOf(1, roundedWidth.toInt()), maxOf(1, roundedHeight.toInt()))
                    }
                }

                is OutputSize.TargetSize -> when (outputSize.contentMode) {
                    OutputSize.ContentMode.Stretch -> ImageSize.create(outputSize.widthPx, outputSize.heightPx)
                    OutputSize.ContentMode.AspectFit -> {
                        val widthProduct = outputSize.widthPx.toLong() * orientedHeightPx.toLong()
                        val heightProduct = outputSize.heightPx.toLong() * orientedWidthPx.toLong()
                        if (widthProduct <= heightProduct) {
                            ImageSize.create(
                                outputSize.widthPx,
                                minOf(
                                    outputSize.heightPx.toLong(),
                                    maxOf(
                                        1L,
                                        (widthProduct + orientedWidthPx / 2L) / orientedWidthPx.toLong(),
                                    ),
                                ).toInt(),
                            )
                        } else {
                            ImageSize.create(
                                minOf(
                                    outputSize.widthPx.toLong(),
                                    maxOf(
                                        1L,
                                        (heightProduct + orientedHeightPx / 2L) / orientedHeightPx.toLong(),
                                    ),
                                ).toInt(),
                                outputSize.heightPx,
                            )
                        }
                    }
                }
            }

        private const val PROVISIONAL_OUTPUT_DIMENSION_PX: Int = 1
    }
}
