package io.screenstream.capture.internal.session

import android.os.Build.VERSION_CODES
import io.screenstream.capture.CaptureGeometry
import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.ColorMode
import io.screenstream.capture.ImageRect
import io.screenstream.capture.ImageSize
import io.screenstream.capture.Mirror
import io.screenstream.capture.OutputSize
import io.screenstream.capture.Rotation
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.SourceRegion
import io.screenstream.capture.internal.capture.CapturePlan
import io.screenstream.capture.internal.capture.CaptureTargetMode
import io.screenstream.capture.sink.Rgba8888Layout
import kotlin.math.floor

/**
 * Resolves the selected and cropped rectangle before rotation and the final RGBA layout. The target minimum can
 * differ from the output extent, and Capture can retain a larger eligible target.
 *
 * Provisional source dimensions allow opening a full-source target with neutral 1 × 1 output. Requested
 * transforms, final output sizing, and Active wait for authoritative dimensions.
 *
 * On API 32+, a reduction on both axes can use a smaller target. Preserve the source aspect ratio,
 * align all applied edges to target pixel boundaries and cover the output with the selected area.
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
        /** The exact layout shared by the Capture plan and sink preparation. */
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
            if ((sourceWidthPx <= 0) || (sourceHeightPx <= 0) || (densityDpi <= 0)) {
                return Rejected(
                    problem = ScreenCaptureProblem.InvalidRequest,
                    cause = IllegalArgumentException("capture geometry must be positive"),
                )
            }
            if (!sourceDimensionsAreAuthoritative) {
                return resolveProvisional(sourceWidthPx, sourceHeightPx, densityDpi)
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

            return try {
                val geometry = CaptureGeometry.create(sourceWidthPx, sourceHeightPx, densityDpi)
                val appliedSourceRect = ImageRect.create(sourceLeftPx, sourceTopPx, sourceRightPx, sourceBottomPx)
                val minimumDownscaledSize = resolveMinimumDownscaledTargetSize(
                    geometry, appliedSourceRect, orientedWidthPx, orientedHeightPx, finalImageSize, platformSdkInt,
                )
                Definitive(
                    capturePlan = CapturePlan(
                        appliedSourceRect = appliedSourceRect,
                        rotation = requestedParameters.rotation,
                        mirror = requestedParameters.mirror,
                        colorMode = requestedParameters.colorMode,
                        sourceWidthPx = sourceWidthPx,
                        sourceHeightPx = sourceHeightPx,
                        densityDpi = densityDpi,
                        targetMode = if (minimumDownscaledSize == null) CaptureTargetMode.Full else CaptureTargetMode.Downscaled,
                        minimumTargetWidthPx = minimumDownscaledSize?.widthPx ?: sourceWidthPx,
                        minimumTargetHeightPx = minimumDownscaledSize?.heightPx ?: sourceHeightPx,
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

        /** Returns null when the full source is required. Capture checks any retained extent separately. */
        private fun resolveMinimumDownscaledTargetSize(
            geometry: CaptureGeometry,
            appliedSourceRect: ImageRect,
            orientedWidthPx: Int,
            orientedHeightPx: Int,
            finalImageSize: ImageSize,
            platformSdkInt: Int,
        ): ImageSize? {
            if ((platformSdkInt < VERSION_CODES.S_V2) ||
                (finalImageSize.widthPx >= orientedWidthPx) || (finalImageSize.heightPx >= orientedHeightPx)
            ) {
                return null
            }

            // Every scale mapping the whole source and all four edges to integers is a multiple of 1 / scaleDenominator.
            val scaleDenominator = gcd(
                gcd(geometry.widthPx, gcd(appliedSourceRect.leftPx, appliedSourceRect.rightPx)),
                gcd(geometry.heightPx, gcd(appliedSourceRect.topPx, appliedSourceRect.bottomPx)),
            )
            val widthStepPx = orientedWidthPx / scaleDenominator
            val heightStepPx = orientedHeightPx / scaleDenominator
            val scaleNumerator = maxOf(
                (finalImageSize.widthPx.toLong() + widthStepPx - 1) / widthStepPx,
                (finalImageSize.heightPx.toLong() + heightStepPx - 1) / heightStepPx,
            )
            // Both axes shrink, so scaleNumerator cannot exceed scaleDenominator.
            if (scaleNumerator == scaleDenominator.toLong()) return null
            return ImageSize.create(
                (geometry.widthPx / scaleDenominator * scaleNumerator).toInt(),
                (geometry.heightPx / scaleDenominator * scaleNumerator).toInt(),
            )
        }

        private tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)

        private fun resolveProvisional(widthPx: Int, heightPx: Int, densityDpi: Int): SessionPlanResolution {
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
                    val scaledWidthPx = orientedWidthPx.toDouble() * outputSize.factor
                    val scaledHeightPx = orientedHeightPx.toDouble() * outputSize.factor
                    val roundedWidthPx = floor(scaledWidthPx + 0.5)
                    val roundedHeightPx = floor(scaledHeightPx + 0.5)
                    if (!scaledWidthPx.isFinite() || !scaledHeightPx.isFinite() ||
                        !roundedWidthPx.isFinite() || !roundedHeightPx.isFinite() ||
                        (roundedWidthPx !in (0.0..Int.MAX_VALUE.toDouble())) ||
                        (roundedHeightPx !in (0.0..Int.MAX_VALUE.toDouble()))
                    ) {
                        null
                    } else {
                        ImageSize.create(maxOf(1, roundedWidthPx.toInt()), maxOf(1, roundedHeightPx.toInt()))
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

/**
 * Horizontal source interval in pixels before applying crop insets. Left is inclusive and right is exclusive.
 * The right half owns the spare column when the source width is odd. A half selection requires at least two columns.
 */
private class SourceRegionBounds private constructor(
    val leftPx: Int,
    val rightPx: Int,
) {
    val widthPx: Int
        get() = rightPx - leftPx

    companion object {
        private const val MIN_SOURCE_WIDTH_FOR_HALF_REGION_PX: Int = 2

        fun resolve(sourceRegion: SourceRegion, sourceWidthPx: Int): SourceRegionBounds? {
            if ((sourceRegion != SourceRegion.Full) && (sourceWidthPx < MIN_SOURCE_WIDTH_FOR_HALF_REGION_PX)) return null

            val midpointPx = sourceWidthPx / 2
            return when (sourceRegion) {
                SourceRegion.Full -> SourceRegionBounds(leftPx = 0, rightPx = sourceWidthPx)
                SourceRegion.LeftHalf -> SourceRegionBounds(leftPx = 0, rightPx = midpointPx)
                SourceRegion.RightHalf -> SourceRegionBounds(leftPx = midpointPx, rightPx = sourceWidthPx)
            }
        }
    }
}
