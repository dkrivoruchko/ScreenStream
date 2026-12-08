package io.screenstream.capture.internal.session.topology

import android.os.Build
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
import io.screenstream.capture.internal.capture.CaptureTargetMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class SessionPlanResolutionGeometryTest {
    // Verification: SES-04
    @Test
    fun downscaledTargetIsEligibleStartingAtApi32() {
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(0.5))

        val api31 = resolvePlan(parameters, widthPx = 10, heightPx = 6, platformSdkInt = Build.VERSION_CODES.S)
        assertTarget(api31, CaptureTargetMode.Full, widthPx = 10, heightPx = 6)

        val api32 = resolvePlan(parameters, widthPx = 10, heightPx = 6, platformSdkInt = Build.VERSION_CODES.S_V2)
        assertTarget(api32, CaptureTargetMode.Downscaled, widthPx = 5, heightPx = 3)
        assertEquals(api31.outputInfo, api32.outputInfo)
    }

    // Verification: SES-04
    @Test
    fun provisionalPlanUsesNeutralTransformsAndOnePixelOutput() {
        val parameters = ScreenCaptureParameters(
            sourceRegion = SourceRegion.LeftHalf,
            crop = CropInsetsPx(left = 2, top = 1, right = 1, bottom = 0),
            rotation = Rotation.Degrees90,
            mirror = Mirror.Horizontal,
            colorMode = ColorMode.Grayscale,
            outputSize = OutputSize.TargetSize(64, 32, OutputSize.ContentMode.Stretch),
        )

        val provisional = resolvePlan(
            parameters,
            widthPx = 10,
            heightPx = 6,
            platformSdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            sourceDimensionsAreAuthoritative = false,
        )
        assertTrue(provisional.isProvisional)
        assertTarget(provisional, CaptureTargetMode.Full, widthPx = 10, heightPx = 6)
        assertEquals(ImageRect.create(0, 0, 10, 6), provisional.capturePlan.appliedSourceRect)
        assertSame(Rotation.Degrees0, provisional.capturePlan.rotation)
        assertSame(Mirror.None, provisional.capturePlan.mirror)
        assertSame(ColorMode.Color, provisional.capturePlan.colorMode)
        assertEquals(1, provisional.capturePlan.rgbaLayout.widthPx)
        assertEquals(1, provisional.capturePlan.rgbaLayout.heightPx)
        assertEquals(4, provisional.capturePlan.rgbaLayout.byteCount)

        val authoritative = resolvePlan(
            parameters,
            widthPx = 10,
            heightPx = 6,
            platformSdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            sourceDimensionsAreAuthoritative = true,
        )
        assertFalse(authoritative.isProvisional)
        assertTarget(authoritative, CaptureTargetMode.Full, widthPx = 10, heightPx = 6)
        assertEquals(parameters, authoritative.outputInfo.parameters)
        assertEquals(64, authoritative.capturePlan.rgbaLayout.widthPx)
        assertEquals(32, authoritative.capturePlan.rgbaLayout.heightPx)
    }

    // Verification: SES-04
    @Test
    fun rotatedOddDimensionsUseRotationAwareSourceRequirements() {
        val resolved = resolvePlan(
            parameters = ScreenCaptureParameters(
                rotation = Rotation.Degrees90,
                outputSize = OutputSize.ScaleFactor(0.5),
            ),
            widthPx = 15,
            heightPx = 9,
            platformSdkInt = Build.VERSION_CODES.S_V2,
        )

        assertEquals(5, resolved.outputInfo.finalImageSize.widthPx)
        assertEquals(8, resolved.outputInfo.finalImageSize.heightPx)
        assertTarget(resolved, CaptureTargetMode.Downscaled, widthPx = 10, heightPx = 6)
    }

    // Verification: SES-04
    @Test
    fun scaleRequiringTheFullAspectMultipleUsesFullTarget() {
        val resolved = resolvePlan(
            parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(0.9)),
            widthPx = 6,
            heightPx = 4,
            platformSdkInt = Build.VERSION_CODES.S_V2,
        )

        assertTarget(resolved, CaptureTargetMode.Full, widthPx = 6, heightPx = 4)
    }

    // Verification: SES-04
    @Test
    fun partialRegionCropAndTargetSizeEachRequireFullTarget() {
        val ineligibleParameters = listOf(
            ScreenCaptureParameters(
                sourceRegion = SourceRegion.LeftHalf,
                outputSize = OutputSize.ScaleFactor(0.5),
            ),
            ScreenCaptureParameters(
                crop = CropInsetsPx(left = 1, top = 0, right = 0, bottom = 0),
                outputSize = OutputSize.ScaleFactor(0.5),
            ),
            ScreenCaptureParameters(
                outputSize = OutputSize.TargetSize(5, 3, OutputSize.ContentMode.Stretch),
            ),
        )

        ineligibleParameters.forEach { parameters ->
            val resolved = resolvePlan(parameters, widthPx = 10, heightPx = 6, platformSdkInt = Build.VERSION_CODES.S_V2)
            assertTarget(resolved, CaptureTargetMode.Full, widthPx = 10, heightPx = 6)
        }
    }

    // Verification: SES-04
    @Test
    fun oddRightHalfCropRotationAndScaleUseProductRoundingOrder() {
        val parameters = ScreenCaptureParameters(
            sourceRegion = SourceRegion.RightHalf,
            crop = CropInsetsPx(left = 0, top = 1, right = 1, bottom = 0),
            rotation = Rotation.Degrees90,
            outputSize = OutputSize.ScaleFactor(1.5),
        )

        val result = SessionPlanResolution.resolve(
            requestedParameters = parameters,
            sourceWidthPx = 5,
            sourceHeightPx = 4,
            densityDpi = 320,
            platformSdkInt = Build.VERSION_CODES.R,
            sourceDimensionsAreAuthoritative = true,
        )
        val resolved = assertIs<SessionPlanResolution.Resolved>(result)

        assertEquals(2, resolved.outputInfo.appliedSourceRect.leftPx)
        assertEquals(1, resolved.outputInfo.appliedSourceRect.topPx)
        assertEquals(4, resolved.outputInfo.appliedSourceRect.rightPx)
        assertEquals(4, resolved.outputInfo.appliedSourceRect.bottomPx)
        assertEquals(5, resolved.outputInfo.finalImageSize.widthPx)
        assertEquals(3, resolved.outputInfo.finalImageSize.heightPx)
        assertSame(CaptureTargetMode.Full, resolved.capturePlan.targetMode)
        assertEquals(resolved.capturePlan.appliedSourceRect, resolved.outputInfo.appliedSourceRect)
    }

    // Verification: SES-04
    @Test
    fun equalResolvedRectFromDifferentRawRequestsHasTheSameCaptureConfiguration() {
        val fullCropped = resolvePlan(
            parameters = ScreenCaptureParameters(
                sourceRegion = SourceRegion.Full,
                crop = CropInsetsPx(left = 3, top = 0, right = 0, bottom = 0),
                outputSize = OutputSize.TargetSize(3, 4, OutputSize.ContentMode.Stretch),
            ),
        )
        val rightHalf = resolvePlan(
            parameters = ScreenCaptureParameters(
                sourceRegion = SourceRegion.RightHalf,
                outputSize = OutputSize.TargetSize(3, 4, OutputSize.ContentMode.Stretch),
            ),
        )

        assertEquals(fullCropped.capturePlan.appliedSourceRect, rightHalf.capturePlan.appliedSourceRect)
        assertTrue(fullCropped.capturePlan.hasSameCaptureConfigurationAs(rightHalf.capturePlan))
    }

    // Verification: SES-04
    @Test
    fun captureConfigurationComparisonRejectsRepresentativeFieldAndBoundsChanges() {
        val outputSize = OutputSize.TargetSize(3, 2, OutputSize.ContentMode.Stretch)
        val baseline = resolvePlan(parameters = ScreenCaptureParameters(outputSize = outputSize))
        val mirrored = resolvePlan(parameters = ScreenCaptureParameters(mirror = Mirror.Horizontal, outputSize = outputSize))
        val differentBounds = resolvePlan(
            parameters = ScreenCaptureParameters(
                crop = CropInsetsPx(left = 1, top = 0, right = 0, bottom = 0),
                outputSize = outputSize,
            ),
        )

        assertFalse(baseline.capturePlan.hasSameCaptureConfigurationAs(mirrored.capturePlan))
        assertFalse(baseline.capturePlan.hasSameCaptureConfigurationAs(differentBounds.capturePlan))
    }

    // Verification: SES-04
    @Test
    fun widthBoundAspectFitRoundsHalfUpWithoutPadding() {
        val resolved = resolvePlan(
            parameters = ScreenCaptureParameters(
                outputSize = OutputSize.TargetSize(2, 5, OutputSize.ContentMode.AspectFit),
            ),
            widthPx = 4,
            heightPx = 3,
        )

        assertEquals(ImageSize.create(2, 2), resolved.outputInfo.finalImageSize)
        assertEquals(16, resolved.rgbaLayout.byteCount)
    }

    // Verification: SES-04
    @Test
    fun heightBoundAspectFitComparesCrossProductsBeyondIntRange() {
        val resolved = resolvePlan(
            parameters = ScreenCaptureParameters(
                outputSize = OutputSize.TargetSize(50_001, 3, OutputSize.ContentMode.AspectFit),
            ),
            widthPx = 100_000,
            heightPx = 50_000,
        )

        assertEquals(ImageSize.create(6, 3), resolved.outputInfo.finalImageSize)
        assertEquals(24, resolved.rgbaLayout.rowByteCount)
        assertEquals(72, resolved.rgbaLayout.byteCount)
    }

    // Verification: SES-04
    @Test
    fun aspectFitClampsRoundedNonfixedDimensionToOnePixel() {
        val resolved = resolvePlan(
            parameters = ScreenCaptureParameters(
                outputSize = OutputSize.TargetSize(2, 2, OutputSize.ContentMode.AspectFit),
            ),
            widthPx = 5,
            heightPx = 1,
        )

        assertEquals(2, resolved.outputInfo.finalImageSize.widthPx)
        assertEquals(1, resolved.outputInfo.finalImageSize.heightPx)
    }

    // Verification: SES-04
    @Test
    fun stretchUsesExactTargetDimensions() {
        val resolved = resolvePlan(
            parameters = ScreenCaptureParameters(
                outputSize = OutputSize.TargetSize(8, 2, OutputSize.ContentMode.Stretch),
            ),
            widthPx = 5,
            heightPx = 3,
        )

        assertEquals(8, resolved.outputInfo.finalImageSize.widthPx)
        assertEquals(2, resolved.outputInfo.finalImageSize.heightPx)
    }

    // Verification: SES-04
    @Test
    fun tinyPositiveScaleClampsFinalImageAndEncoderLayoutToOnePixel() {
        val resolved = resolvePlan(
            parameters = ScreenCaptureParameters(
                outputSize = OutputSize.ScaleFactor(Double.MIN_VALUE),
            ),
            widthPx = 6,
            heightPx = 4,
        )

        assertEquals(1, resolved.outputInfo.finalImageSize.widthPx)
        assertEquals(1, resolved.outputInfo.finalImageSize.heightPx)
        assertEquals(1, resolved.rgbaLayout.widthPx)
        assertEquals(1, resolved.rgbaLayout.heightPx)
        assertEquals(4, resolved.rgbaLayout.rowByteCount)
        assertEquals(4, resolved.rgbaLayout.byteCount)
    }

    // Verification: SES-04
    @Test
    fun oversizedScaleFactorIsInvalidRequest() {
        val result = SessionPlanResolution.resolve(
            requestedParameters = ScreenCaptureParameters(
                outputSize = OutputSize.ScaleFactor(Int.MAX_VALUE.toDouble()),
            ),
            sourceWidthPx = 2,
            sourceHeightPx = 1,
            densityDpi = 320,
            platformSdkInt = Build.VERSION_CODES.R,
            sourceDimensionsAreAuthoritative = true,
        )

        assertIs<SessionPlanResolution.Rejected>(result)
        assertSame(ScreenCaptureProblem.InvalidRequest, result.problem)
    }

    // Verification: SES-04
    @Test
    fun halfSelectionRequiresTwoColumnsAndPartitionsThatMinimumWidth() {
        val oneColumn = resolvePlan(ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0)), widthPx = 1)
        assertEquals(ImageRect.create(0, 0, 1, 4), oneColumn.outputInfo.appliedSourceRect)
        assertEquals(ImageSize.create(1, 4), oneColumn.outputInfo.finalImageSize)

        val halves = listOf(
            SourceRegion.LeftHalf to ImageRect.create(0, 0, 1, 4),
            SourceRegion.RightHalf to ImageRect.create(1, 0, 2, 4),
        )
        halves.forEach { (region, expectedRect) ->
            val request = ScreenCaptureParameters(sourceRegion = region, outputSize = OutputSize.ScaleFactor(1.0))
            val resolved = resolvePlan(request, widthPx = 2)
            assertEquals(expectedRect, resolved.outputInfo.appliedSourceRect)
            assertEquals(ImageSize.create(1, 4), resolved.outputInfo.finalImageSize)
            assertInvalidGeometry(request, widthPx = 1, heightPx = 4)
        }
    }

    // Verification: SES-04
    @Test
    fun invalidSourceAndCropsRejectBeforeSizingEvenWhenInsetsWouldOverflow() {
        val tinyOutput = ScreenCaptureParameters(outputSize = OutputSize.TargetSize(1, 1, OutputSize.ContentMode.Stretch))
        assertInvalidGeometry(tinyOutput, widthPx = 0, heightPx = 3)
        assertInvalidGeometry(tinyOutput, widthPx = -1, heightPx = 3)
        assertInvalidGeometry(
            tinyOutput.copy(crop = CropInsetsPx(left = 1_500_000_000, top = 0, right = 1_500_000_000, bottom = 0)),
            widthPx = Int.MAX_VALUE,
            heightPx = 3,
        )
        assertInvalidGeometry(
            tinyOutput.copy(crop = CropInsetsPx(left = 2, top = 0, right = 1, bottom = 0)),
            widthPx = 3,
            heightPx = 3,
        )
        assertInvalidGeometry(
            tinyOutput.copy(crop = CropInsetsPx(left = 0, top = 2, right = 0, bottom = 1)),
            widthPx = 3,
            heightPx = 3,
        )
    }

    // Verification: SES-04
    @Test
    fun representableDimensionsWithUnaddressableRgbaAreResourceExhausted() {
        val exhausted = SessionPlanResolution.resolve(
            requestedParameters = ScreenCaptureParameters(
                outputSize = OutputSize.TargetSize(
                    widthPx = Int.MAX_VALUE,
                    heightPx = 1,
                    contentMode = OutputSize.ContentMode.Stretch,
                ),
            ),
            sourceWidthPx = 1,
            sourceHeightPx = 1,
            densityDpi = 320,
            platformSdkInt = Build.VERSION_CODES.R,
            sourceDimensionsAreAuthoritative = true,
        )
        assertIs<SessionPlanResolution.Rejected>(exhausted)
        assertSame(ScreenCaptureProblem.ResourceExhausted, exhausted.problem)
    }

    private fun assertInvalidGeometry(parameters: ScreenCaptureParameters, widthPx: Int, heightPx: Int) {
        val result = SessionPlanResolution.resolve(
            requestedParameters = parameters,
            sourceWidthPx = widthPx,
            sourceHeightPx = heightPx,
            densityDpi = 320,
            platformSdkInt = Build.VERSION_CODES.R,
            sourceDimensionsAreAuthoritative = true,
        )
        assertIs<SessionPlanResolution.Rejected>(result)
        assertSame(ScreenCaptureProblem.InvalidRequest, result.problem)
    }

    private fun resolvePlan(
        parameters: ScreenCaptureParameters,
        widthPx: Int = 6,
        heightPx: Int = 4,
        densityDpi: Int = 320,
        platformSdkInt: Int = Build.VERSION_CODES.R,
        sourceDimensionsAreAuthoritative: Boolean = true,
    ): SessionPlanResolution.Resolved {
        val result = SessionPlanResolution.resolve(
            requestedParameters = parameters,
            sourceWidthPx = widthPx,
            sourceHeightPx = heightPx,
            densityDpi = densityDpi,
            platformSdkInt = platformSdkInt,
            sourceDimensionsAreAuthoritative = sourceDimensionsAreAuthoritative,
        )
        return assertIs<SessionPlanResolution.Resolved>(result)
    }

    private fun assertTarget(
        resolved: SessionPlanResolution.Resolved,
        targetMode: CaptureTargetMode,
        widthPx: Int,
        heightPx: Int,
    ) {
        assertSame(targetMode, resolved.capturePlan.targetMode)
        assertEquals(widthPx, resolved.capturePlan.minimumTargetWidthPx)
        assertEquals(heightPx, resolved.capturePlan.minimumTargetHeightPx)
    }
}
