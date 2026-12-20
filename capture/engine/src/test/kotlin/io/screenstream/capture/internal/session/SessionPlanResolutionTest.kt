package io.screenstream.capture.internal.session

import android.os.Build
import io.screenstream.capture.ColorMode
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.ImageRect
import io.screenstream.capture.Mirror
import io.screenstream.capture.OutputSize
import io.screenstream.capture.Rotation
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.SourceRegion
import io.screenstream.capture.internal.capture.CaptureTargetMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

internal class SessionPlanResolutionTest {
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
        assertMinimumTarget(provisional, CaptureTargetMode.Full, widthPx = 10, heightPx = 6)
        assertEquals(ImageRect.create(0, 0, 10, 6), provisional.capturePlan.appliedSourceRect)
        assertSame(Rotation.Degrees0, provisional.capturePlan.rotation)
        assertSame(Mirror.None, provisional.capturePlan.mirror)
        assertSame(ColorMode.Color, provisional.capturePlan.colorMode)
        assertEquals(1, provisional.capturePlan.rgbaLayout.widthPx)
        assertEquals(1, provisional.capturePlan.rgbaLayout.heightPx)
        assertEquals(4, provisional.capturePlan.rgbaLayout.rowByteCount)
        assertEquals(4, provisional.capturePlan.rgbaLayout.byteCount)

        val authoritative = resolveDefinitivePlan(
            parameters,
            widthPx = 10,
            heightPx = 6,
            platformSdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
        )
        assertMinimumTarget(authoritative, CaptureTargetMode.Full, widthPx = 10, heightPx = 6)
        assertEquals(ImageRect.create(2, 1, 4, 6), authoritative.outputInfo.appliedSourceRect)
        assertImageSize(authoritative, 64, 32)
    }

    @Test
    fun oddRightHalfIsCroppedBeforeRotationAndScaledWithHalfUpRounding() {
        val parameters = ScreenCaptureParameters(
            sourceRegion = SourceRegion.RightHalf,
            crop = CropInsetsPx(left = 0, top = 1, right = 1, bottom = 0),
            rotation = Rotation.Degrees90,
            mirror = Mirror.Horizontal,
            outputSize = OutputSize.ScaleFactor(1.5),
        )

        val retainedRect = ImageRect.create(2, 1, 4, 4)
        for (densityDpi in listOf(320, 480)) {
            val resolved = resolveDefinitivePlan(parameters, widthPx = 5, heightPx = 4, densityDpi = densityDpi)

            assertEquals(retainedRect, resolved.outputInfo.appliedSourceRect)
            assertImageSize(resolved, 5, 3)
            assertSame(CaptureTargetMode.Full, resolved.capturePlan.targetMode)
        }
    }

    @Test
    fun oddWidthGivesTheRightHalfTheExtraColumnAndHalfTurnKeepsBothAxes() {
        val left = ScreenCaptureParameters(
            sourceRegion = SourceRegion.LeftHalf,
            rotation = Rotation.Degrees180,
            outputSize = OutputSize.ScaleFactor(1.0),
        )
        val right = left.copy(sourceRegion = SourceRegion.RightHalf)
        val leftPlan = resolveDefinitivePlan(left, 5, 4)
        val rightPlan = resolveDefinitivePlan(right, 5, 4)

        assertEquals(ImageRect.create(0, 0, 2, 4), leftPlan.outputInfo.appliedSourceRect)
        assertEquals(ImageRect.create(2, 0, 5, 4), rightPlan.outputInfo.appliedSourceRect)
        assertImageSize(leftPlan, 2, 4)
        assertImageSize(rightPlan, 3, 4)
    }

    @Test
    fun aspectFitUpscalesWithoutPadding() {
        val fit = ScreenCaptureParameters(outputSize = OutputSize.TargetSize(8, 8))
        assertImageSize(resolveDefinitivePlan(fit, 5, 3), 8, 5)
        assertImageSize(resolveDefinitivePlan(fit, 3, 5), 5, 8)
    }

    @Test
    fun aspectFitRoundsHalfPixelsUpOnEitherUnconstrainedAxis() {
        val widthBound = ScreenCaptureParameters(outputSize = OutputSize.TargetSize(2, 5))
        val heightBound = ScreenCaptureParameters(outputSize = OutputSize.TargetSize(5, 2))
        assertImageSize(resolveDefinitivePlan(widthBound, 4, 3), 2, 2)
        assertImageSize(resolveDefinitivePlan(heightBound, 5, 4), 3, 2)
    }

    @Test
    fun aspectFitClampsTheShortAxisToOnePixel() {
        val fit = ScreenCaptureParameters(outputSize = OutputSize.TargetSize(8, 8))
        assertImageSize(resolveDefinitivePlan(fit, 1, 100), 1, 8)
        assertImageSize(resolveDefinitivePlan(fit, 100, 1), 8, 1)
        assertImageSize(resolveDefinitivePlan(fit.copy(outputSize = OutputSize.TargetSize(2, 2)), 5, 1), 2, 1)
    }

    @Test
    fun heightBoundAspectFitComparesCrossProductsBeyondIntRange() {
        val resolved = resolveDefinitivePlan(
            parameters = ScreenCaptureParameters(
                outputSize = OutputSize.TargetSize(50_001, 3, OutputSize.ContentMode.AspectFit),
            ),
            widthPx = 100_000,
            heightPx = 50_000,
        )

        assertImageSize(resolved, widthPx = 6, heightPx = 3)
    }

    @Test
    fun stretchUsesExactTargetDimensions() {
        val resolved = resolveDefinitivePlan(
            parameters = ScreenCaptureParameters(
                outputSize = OutputSize.TargetSize(8, 2, OutputSize.ContentMode.Stretch),
            ),
            widthPx = 5,
            heightPx = 3,
        )

        assertImageSize(resolved, 8, 2)
    }

    @Test
    fun tinyPositiveScaleClampsFinalImageAndSinkLayoutToOnePixel() {
        val resolved = resolveDefinitivePlan(
            parameters = ScreenCaptureParameters(
                outputSize = OutputSize.ScaleFactor(Double.MIN_VALUE),
            ),
            widthPx = 6,
            heightPx = 4,
        )

        assertImageSize(resolved, widthPx = 1, heightPx = 1)
    }

    @Test
    fun scaleFactorDistinguishesDimensionAndRgbaLimits() {
        val finiteScale = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(Int.MAX_VALUE.toDouble()))
        val overflowingScale = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(Double.MAX_VALUE))

        val unrepresentable = resolveWithAuthoritativeSize(finiteScale, widthPx = 2, heightPx = 1)
        assertIs<SessionPlanResolution.Rejected>(unrepresentable)
        assertSame(ScreenCaptureProblem.InvalidRequest, unrepresentable.problem)

        val unaddressable = resolveWithAuthoritativeSize(finiteScale, widthPx = 1, heightPx = 1)
        assertIs<SessionPlanResolution.Rejected>(unaddressable)
        assertSame(ScreenCaptureProblem.ResourceExhausted, unaddressable.problem)

        val nonfinite = resolveWithAuthoritativeSize(overflowingScale, widthPx = 2, heightPx = 1)
        assertIs<SessionPlanResolution.Rejected>(nonfinite)
        assertSame(ScreenCaptureProblem.InvalidRequest, nonfinite.problem)
    }

    @Test
    fun roundingPastTheLastRepresentableDimensionFailsBeforeLayoutValidation() {
        val boundary = Int.MAX_VALUE.toDouble() + 0.5
        val justBelow = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(Math.nextDown(boundary)))
        val lastDimension = assertIs<SessionPlanResolution.Rejected>(resolveWithAuthoritativeSize(justBelow, 1, 1))
        assertEquals(ScreenCaptureProblem.ResourceExhausted, lastDimension.problem)
        assertInvalidGeometry(ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(boundary)), 1, 1)
        // Width fits an Int. Height alone exceeds the limit, even before byte capacity is checked.
        assertInvalidGeometry(ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(Int.MAX_VALUE.toDouble())), 1, 2)
    }

    @Test
    fun nonpositiveSourceDimensionsOrDensityRejectBeforeProvisionalOrDefinitiveSetup() {
        for (authoritative in listOf(false, true)) {
            for ((width, height, density) in listOf(Triple(0, 2, 320), Triple(2, -1, 320), Triple(2, 2, 0))) {
                val result = SessionPlanResolution.resolve(
                    ScreenCaptureParameters(), width, height, density, Build.VERSION_CODES.UPSIDE_DOWN_CAKE, authoritative,
                )
                assertEquals(ScreenCaptureProblem.InvalidRequest, assertIs<SessionPlanResolution.Rejected>(result).problem)
            }
        }
    }

    @Test
    fun halfSelectionRequiresTwoColumnsAndPartitionsThatMinimumWidth() {
        val oneColumn = resolveDefinitivePlan(ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0)), widthPx = 1)
        assertEquals(ImageRect.create(0, 0, 1, 4), oneColumn.outputInfo.appliedSourceRect)
        assertImageSize(oneColumn, 1, 4)

        val halves = listOf(
            SourceRegion.LeftHalf to ImageRect.create(0, 0, 1, 4),
            SourceRegion.RightHalf to ImageRect.create(1, 0, 2, 4),
        )
        halves.forEach { (region, expectedRect) ->
            val request = ScreenCaptureParameters(sourceRegion = region, outputSize = OutputSize.ScaleFactor(1.0))
            val resolved = resolveDefinitivePlan(request, widthPx = 2)
            assertEquals(expectedRect, resolved.outputInfo.appliedSourceRect)
            assertImageSize(resolved, 1, 4)
            assertInvalidGeometry(request, widthPx = 1, heightPx = 4)
        }
    }

    @Test
    fun cropsThatEmptyAnAxisRejectEvenWhenInsetsWouldOverflow() {
        val tinyOutput = ScreenCaptureParameters(outputSize = OutputSize.TargetSize(1, 1, OutputSize.ContentMode.Stretch))
        assertInvalidGeometry(
            tinyOutput.copy(crop = CropInsetsPx(left = 1_500_000_000, top = 0, right = 1_500_000_000, bottom = 0)),
            widthPx = Int.MAX_VALUE,
            heightPx = 3,
        )
        assertInvalidGeometry(
            tinyOutput.copy(crop = CropInsetsPx(0, 1_500_000_000, 0, 1_500_000_000)),
            widthPx = 3,
            heightPx = Int.MAX_VALUE,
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

    @Test
    fun cropCanRetainOnePixelAlongEitherAxis() {
        val column = resolveDefinitivePlan(
            ScreenCaptureParameters(crop = CropInsetsPx(left = 1, top = 0, right = 1, bottom = 0)),
            widthPx = 3,
            heightPx = 3,
        )
        assertEquals(ImageRect.create(1, 0, 2, 3), column.outputInfo.appliedSourceRect)
        assertImageSize(column, 1, 2)

        val row = resolveDefinitivePlan(
            ScreenCaptureParameters(crop = CropInsetsPx(left = 0, top = 1, right = 0, bottom = 1)),
            widthPx = 3,
            heightPx = 3,
        )
        assertEquals(ImageRect.create(0, 1, 3, 2), row.outputInfo.appliedSourceRect)
        assertImageSize(row, 2, 1)
    }

    @Test
    fun representableDimensionsWithUnaddressableRgbaAreResourceExhausted() {
        val largestAddressableRowWidth = Int.MAX_VALUE / 4
        // Resolution computes layout metadata without allocating the carrier.
        val largestRow = OutputSize.TargetSize(largestAddressableRowWidth, 1, OutputSize.ContentMode.Stretch)
        val resolved = resolveDefinitivePlan(ScreenCaptureParameters(outputSize = largestRow), 1, 1)
        assertImageSize(resolved, 536_870_911, 1)
        assertEquals(2_147_483_644, resolved.rgbaLayout.byteCount)

        val unaddressableSizes = listOf(
            (largestAddressableRowWidth + 1) to 1,
            largestAddressableRowWidth to 2,
        )
        for ((widthPx, heightPx) in unaddressableSizes) {
            val parameters = ScreenCaptureParameters(
                outputSize = OutputSize.TargetSize(widthPx, heightPx, OutputSize.ContentMode.Stretch),
            )
            val result = resolveWithAuthoritativeSize(parameters, widthPx = 1, heightPx = 1)

            assertIs<SessionPlanResolution.Rejected>(result)
            assertSame(ScreenCaptureProblem.ResourceExhausted, result.problem)
            assertIs<ArithmeticException>(result.cause)
        }
    }

    private fun assertInvalidGeometry(parameters: ScreenCaptureParameters, widthPx: Int, heightPx: Int) {
        val result = resolveWithAuthoritativeSize(parameters, widthPx, heightPx)
        assertIs<SessionPlanResolution.Rejected>(result)
        assertSame(ScreenCaptureProblem.InvalidRequest, result.problem)
    }
}
