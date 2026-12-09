package io.screenstream.capture.internal.session.topology

import android.os.Build
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.screenstream.capture.CaptureGeometry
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
import io.screenstream.capture.internal.capture.CaptureTargetMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

internal class SessionPlanResolutionGeometryTest {
    // Verification: SES-04
    // Verification: TGT-03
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

        val provisionalResult = SessionPlanResolution.resolve(
            requestedParameters = parameters,
            sourceWidthPx = 10,
            sourceHeightPx = 6,
            densityDpi = 320,
            platformSdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            sourceDimensionsAreAuthoritative = false,
        )
        val provisional = assertIs<SessionPlanResolution.Provisional>(provisionalResult)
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
        )
        assertTarget(authoritative, CaptureTargetMode.Full, widthPx = 10, heightPx = 6)
        assertEquals(parameters, authoritative.outputInfo.parameters)
        assertEquals(64, authoritative.capturePlan.rgbaLayout.widthPx)
        assertEquals(32, authoritative.capturePlan.rgbaLayout.heightPx)
    }

    // Verification: SES-04
    // Verification: TGT-03
    @Test
    fun rotatedDownscaledMinimumCoversEachAxisAtTheSmallestMultiple() {
        val parameters = ScreenCaptureParameters(
            rotation = Rotation.Degrees90,
            outputSize = OutputSize.ScaleFactor(0.55),
        )
        val landscapeSource = resolvePlan(
            parameters,
            widthPx = 12,
            heightPx = 8,
            platformSdkInt = Build.VERSION_CODES.S_V2,
        )
        assertEquals(ImageSize.create(4, 7), landscapeSource.outputInfo.finalImageSize)
        assertTarget(landscapeSource, CaptureTargetMode.Downscaled, widthPx = 9, heightPx = 6)

        val portraitSource = resolvePlan(
            parameters,
            widthPx = 8,
            heightPx = 12,
            platformSdkInt = Build.VERSION_CODES.S_V2,
        )
        assertEquals(ImageSize.create(7, 4), portraitSource.outputInfo.finalImageSize)
        assertTarget(portraitSource, CaptureTargetMode.Downscaled, widthPx = 6, heightPx = 9)
    }

    // Verification: TGT-03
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

    // Verification: TGT-03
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
            ScreenCaptureParameters(
                outputSize = OutputSize.TargetSize(5, 3, OutputSize.ContentMode.AspectFit),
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
            mirror = Mirror.Horizontal,
            outputSize = OutputSize.ScaleFactor(1.5),
        )

        val retainedRect = ImageRect.create(2, 1, 4, 4)
        for (densityDpi in listOf(320, 480)) {
            val resolved = resolvePlan(parameters, widthPx = 5, heightPx = 4, densityDpi = densityDpi)

            assertEquals(CaptureGeometry.create(5, 4, densityDpi), resolved.outputInfo.captureGeometry)
            assertEquals(retainedRect, resolved.outputInfo.appliedSourceRect)
            assertEquals(retainedRect, resolved.capturePlan.appliedSourceRect)
            assertSame(Mirror.Horizontal, resolved.capturePlan.mirror)
            assertEquals(ImageSize.create(5, 3), resolved.outputInfo.finalImageSize)
            assertSame(CaptureTargetMode.Full, resolved.capturePlan.targetMode)
        }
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

        assertOutputSize(resolved, widthPx = 2, heightPx = 2)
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

        assertOutputSize(resolved, widthPx = 6, heightPx = 3)
    }

    // Verification: SES-04
    @Test
    fun heightBoundAspectFitRoundsHalfUpWithoutPadding() {
        val resolved = resolvePlan(
            parameters = ScreenCaptureParameters(
                outputSize = OutputSize.TargetSize(5, 2, OutputSize.ContentMode.AspectFit),
            ),
            widthPx = 5,
            heightPx = 4,
        )

        assertOutputSize(resolved, widthPx = 3, heightPx = 2)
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

        assertOutputSize(resolved, widthPx = 1, heightPx = 1)
    }

    // Verification: SES-04
    @Test
    fun scaleFactorDistinguishesDimensionAndRgbaLimits() {
        val finiteScale = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(Int.MAX_VALUE.toDouble()))
        val overflowingScale = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(Double.MAX_VALUE))

        val unrepresentable = resolveAuthoritativePlan(finiteScale, widthPx = 2, heightPx = 1)
        assertIs<SessionPlanResolution.Rejected>(unrepresentable)
        assertSame(ScreenCaptureProblem.InvalidRequest, unrepresentable.problem)

        val unaddressable = resolveAuthoritativePlan(finiteScale, widthPx = 1, heightPx = 1)
        assertIs<SessionPlanResolution.Rejected>(unaddressable)
        assertSame(ScreenCaptureProblem.ResourceExhausted, unaddressable.problem)

        val nonfinite = resolveAuthoritativePlan(overflowingScale, widthPx = 2, heightPx = 1)
        assertIs<SessionPlanResolution.Rejected>(nonfinite)
        assertSame(ScreenCaptureProblem.InvalidRequest, nonfinite.problem)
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
    fun cropsThatEmptyAnAxisRejectEvenWhenInsetsWouldOverflow() {
        val tinyOutput = ScreenCaptureParameters(outputSize = OutputSize.TargetSize(1, 1, OutputSize.ContentMode.Stretch))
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
    fun cropCanRetainOnePixelAlongEitherAxis() {
        val column = resolvePlan(
            ScreenCaptureParameters(crop = CropInsetsPx(left = 1, top = 0, right = 1, bottom = 0)),
            widthPx = 3,
            heightPx = 3,
        )
        assertEquals(ImageRect.create(1, 0, 2, 3), column.outputInfo.appliedSourceRect)

        val row = resolvePlan(
            ScreenCaptureParameters(crop = CropInsetsPx(left = 0, top = 1, right = 0, bottom = 1)),
            widthPx = 3,
            heightPx = 3,
        )
        assertEquals(ImageRect.create(0, 1, 3, 2), row.outputInfo.appliedSourceRect)
    }

    // Verification: SES-04
    @Test
    fun representableDimensionsWithUnaddressableRgbaAreResourceExhausted() {
        val largestAddressableRowWidth = Int.MAX_VALUE / 4
        val unaddressableSizes = listOf(
            (largestAddressableRowWidth + 1) to 1,
            largestAddressableRowWidth to 2,
        )
        for ((widthPx, heightPx) in unaddressableSizes) {
            val parameters = ScreenCaptureParameters(
                outputSize = OutputSize.TargetSize(widthPx, heightPx, OutputSize.ContentMode.Stretch),
            )
            val result = resolveAuthoritativePlan(parameters, widthPx = 1, heightPx = 1)

            assertIs<SessionPlanResolution.Rejected>(result)
            assertSame(ScreenCaptureProblem.ResourceExhausted, result.problem)
        }
    }

    // Verification: SES-04
    @Test
    fun layoutArithmeticFailureKeepsItsOriginalCause() {
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.TargetSize(2, 3, OutputSize.ContentMode.Stretch))
        val injected = ArithmeticException()

        mockkObject(Rgba8888Layout.Companion)
        try {
            every { Rgba8888Layout.create(widthPx = 2, heightPx = 3) } throws injected

            val result = resolveAuthoritativePlan(parameters, widthPx = 1, heightPx = 1)

            assertIs<SessionPlanResolution.Rejected>(result)
            assertSame(ScreenCaptureProblem.ResourceExhausted, result.problem)
            assertSame(injected, result.cause)
        } finally {
            unmockkObject(Rgba8888Layout.Companion)
        }
    }

    private fun assertInvalidGeometry(parameters: ScreenCaptureParameters, widthPx: Int, heightPx: Int) {
        val result = resolveAuthoritativePlan(parameters, widthPx, heightPx)
        assertIs<SessionPlanResolution.Rejected>(result)
        assertSame(ScreenCaptureProblem.InvalidRequest, result.problem)
    }

    private fun resolvePlan(
        parameters: ScreenCaptureParameters,
        widthPx: Int = 6,
        heightPx: Int = 4,
        densityDpi: Int = 320,
        platformSdkInt: Int = Build.VERSION_CODES.R,
    ): SessionPlanResolution.Definitive {
        val result = resolveAuthoritativePlan(parameters, widthPx, heightPx, densityDpi, platformSdkInt)
        return assertIs<SessionPlanResolution.Definitive>(result)
    }

    private fun resolveAuthoritativePlan(
        parameters: ScreenCaptureParameters,
        widthPx: Int,
        heightPx: Int,
        densityDpi: Int = 320,
        platformSdkInt: Int = Build.VERSION_CODES.R,
    ): SessionPlanResolution =
        SessionPlanResolution.resolve(
            requestedParameters = parameters,
            sourceWidthPx = widthPx,
            sourceHeightPx = heightPx,
            densityDpi = densityDpi,
            platformSdkInt = platformSdkInt,
            sourceDimensionsAreAuthoritative = true,
        )

    private fun assertOutputSize(resolved: SessionPlanResolution.Definitive, widthPx: Int, heightPx: Int) {
        assertEquals(ImageSize.create(widthPx, heightPx), resolved.outputInfo.finalImageSize)
        assertEquals(widthPx, resolved.rgbaLayout.widthPx)
        assertEquals(heightPx, resolved.rgbaLayout.heightPx)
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
