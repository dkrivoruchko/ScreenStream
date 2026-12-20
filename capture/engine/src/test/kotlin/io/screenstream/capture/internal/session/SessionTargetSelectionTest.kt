package io.screenstream.capture.internal.session

import android.os.Build
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.ImageRect
import io.screenstream.capture.OutputSize
import io.screenstream.capture.Rotation
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.SourceRegion
import io.screenstream.capture.internal.capture.CaptureTargetMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

internal class SessionTargetSelectionTest {
    @Test
    fun downscaledTargetIsEligibleStartingAtApi32() {
        for (size in listOf(OutputSize.ScaleFactor(0.5), OutputSize.TargetSize(5, 8), OutputSize.TargetSize(5, 3, OutputSize.ContentMode.Stretch))) {
            val parameters = ScreenCaptureParameters(outputSize = size)
            val api31 = resolveDefinitivePlan(parameters, widthPx = 10, heightPx = 6, platformSdkInt = Build.VERSION_CODES.S)
            assertMinimumTarget(api31, CaptureTargetMode.Full, widthPx = 10, heightPx = 6)

            val api32 = resolveDefinitivePlan(parameters, widthPx = 10, heightPx = 6, platformSdkInt = Build.VERSION_CODES.S_V2)
            assertMinimumTarget(api32, CaptureTargetMode.Downscaled, widthPx = 5, heightPx = 3)
            assertImageSize(api32, 5, 3)
            assertEquals(api31.outputInfo, api32.outputInfo)
        }
    }

    @Test
    fun rotatedTargetSizesCoverResolvedOutputOnBothAxes() {
        val fit = ScreenCaptureParameters(rotation = Rotation.Degrees270, outputSize = OutputSize.TargetSize(Int.MAX_VALUE, 7))
        val fitted = resolveDefinitivePlan(fit, 12, 8, platformSdkInt = Build.VERSION_CODES.S_V2)
        assertImageSize(fitted, 5, 7)
        assertMinimumTarget(fitted, CaptureTargetMode.Downscaled, 9, 6)

        val stretch = fit.copy(rotation = Rotation.Degrees90, outputSize = OutputSize.TargetSize(5, 2, OutputSize.ContentMode.Stretch))
        val stretched = resolveDefinitivePlan(stretch, 12, 8, platformSdkInt = Build.VERSION_CODES.S_V2)
        assertImageSize(stretched, 5, 2)
        assertMinimumTarget(stretched, CaptureTargetMode.Downscaled, 9, 6)
    }

    @Test
    fun targetReductionWaitsForAuthoritativeDimensions() {
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.TargetSize(1, 1))
        val provisional = SessionPlanResolution.resolve(
            requestedParameters = parameters,
            sourceWidthPx = 10,
            sourceHeightPx = 6,
            densityDpi = 320,
            platformSdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            sourceDimensionsAreAuthoritative = false,
        )
        assertMinimumTarget(assertIs<SessionPlanResolution.Provisional>(provisional), CaptureTargetMode.Full, 10, 6)
        val authoritative = resolveDefinitivePlan(parameters, 10, 6, platformSdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        assertImageSize(authoritative, 1, 1)
        assertMinimumTarget(authoritative, CaptureTargetMode.Downscaled, 5, 3)
    }

    @Test
    fun coprimeSourceDimensionsRequireAFullTarget() {
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.TargetSize(1, 1))
        val coprime = resolveDefinitivePlan(parameters, 11, 6, platformSdkInt = Build.VERSION_CODES.S_V2)
        assertMinimumTarget(coprime, CaptureTargetMode.Full, 11, 6)
    }

    @Test
    fun outputLargerThanTheLastSmallerAlignedTargetRequiresFullResolution() {
        for (size in listOf(
            OutputSize.TargetSize(6, 4),
            OutputSize.TargetSize(5, 4, OutputSize.ContentMode.Stretch),
            OutputSize.TargetSize(10, 1, OutputSize.ContentMode.Stretch),
            OutputSize.TargetSize(1, 7, OutputSize.ContentMode.Stretch),
            OutputSize.TargetSize(20, 12),
        )) {
            val plan = resolveDefinitivePlan(ScreenCaptureParameters(outputSize = size), 10, 6, platformSdkInt = Build.VERSION_CODES.S_V2)
            assertMinimumTarget(plan, CaptureTargetMode.Full, 10, 6)
        }
    }

    @Test
    fun rotatedScaleUsesTheSmallestTargetCoveringBothAxes() {
        val parameters = ScreenCaptureParameters(
            rotation = Rotation.Degrees90,
            outputSize = OutputSize.ScaleFactor(0.55),
        )
        val landscapeSource = resolveDefinitivePlan(
            parameters,
            widthPx = 12,
            heightPx = 8,
            platformSdkInt = Build.VERSION_CODES.S_V2,
        )
        assertImageSize(landscapeSource, 4, 7)
        assertMinimumTarget(landscapeSource, CaptureTargetMode.Downscaled, widthPx = 9, heightPx = 6)

        val portraitSource = resolveDefinitivePlan(
            parameters,
            widthPx = 8,
            heightPx = 12,
            platformSdkInt = Build.VERSION_CODES.S_V2,
        )
        assertImageSize(portraitSource, 7, 4)
        assertMinimumTarget(portraitSource, CaptureTargetMode.Downscaled, widthPx = 6, heightPx = 9)
    }

    @Test
    fun scaleRequiringTheFullAspectMultipleUsesFullTarget() {
        val resolved = resolveDefinitivePlan(
            parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(0.7)),
            widthPx = 6,
            heightPx = 4,
            platformSdkInt = Build.VERSION_CODES.S_V2,
        )

        assertImageSize(resolved, widthPx = 4, heightPx = 3)
        assertMinimumTarget(resolved, CaptureTargetMode.Full, widthPx = 6, heightPx = 4)
    }

    @Test
    fun unalignedCropAndHalfEdgesKeepTheFullTarget() {
        // A 5 × 3 target has room for 4 × 2 even after either cut, but the cut lands at row 0.5 or 2.5.
        val stretch = ScreenCaptureParameters(outputSize = OutputSize.TargetSize(4, 2, OutputSize.ContentMode.Stretch))
        val uncut = resolveDefinitivePlan(stretch, 10, 6, platformSdkInt = Build.VERSION_CODES.S_V2)
        assertImageSize(uncut, 4, 2)
        assertMinimumTarget(uncut, CaptureTargetMode.Downscaled, 5, 3)
        for ((crop, rect) in listOf(
            CropInsetsPx(0, 1, 0, 0) to ImageRect.create(0, 1, 10, 6),
            CropInsetsPx(0, 0, 0, 1) to ImageRect.create(0, 0, 10, 5),
        )) {
            val cut = resolveDefinitivePlan(stretch.copy(crop = crop), 10, 6, platformSdkInt = Build.VERSION_CODES.S_V2)
            assertEquals(rect, cut.outputInfo.appliedSourceRect)
            assertImageSize(cut, 4, 2)
            assertMinimumTarget(cut, CaptureTargetMode.Full, 10, 6)
        }

        val unalignedRequests = listOf(
            ScreenCaptureParameters(crop = CropInsetsPx(0, 1, 0, 0)),
            ScreenCaptureParameters(crop = CropInsetsPx(0, 0, 1, 0)),
            ScreenCaptureParameters(
                sourceRegion = SourceRegion.LeftHalf,
                outputSize = OutputSize.ScaleFactor(0.5),
            ),
            ScreenCaptureParameters(
                crop = CropInsetsPx(left = 1, top = 0, right = 0, bottom = 0),
                outputSize = OutputSize.ScaleFactor(0.5),
            ),
            ScreenCaptureParameters(
                sourceRegion = SourceRegion.RightHalf,
                outputSize = OutputSize.TargetSize(4, 3, OutputSize.ContentMode.Stretch),
            ),
            ScreenCaptureParameters(
                crop = CropInsetsPx(left = 0, top = 0, right = 0, bottom = 1),
                outputSize = OutputSize.TargetSize(5, 3, OutputSize.ContentMode.AspectFit),
            ),
        )

        unalignedRequests.forEach { parameters ->
            val resolved = resolveDefinitivePlan(parameters, widthPx = 10, heightPx = 6, platformSdkInt = Build.VERSION_CODES.S_V2)
            assertMinimumTarget(resolved, CaptureTargetMode.Full, widthPx = 10, heightPx = 6)
        }
        for (region in listOf(SourceRegion.LeftHalf, SourceRegion.RightHalf)) {
            val odd = resolveDefinitivePlan(ScreenCaptureParameters(sourceRegion = region), 15, 9, platformSdkInt = Build.VERSION_CODES.S_V2)
            assertMinimumTarget(odd, CaptureTargetMode.Full, 15, 9)
        }
    }

    @Test
    fun alignedHalvesReduceTheWholeTargetWithoutChangingOutputGeometry() {
        for (region in listOf(SourceRegion.LeftHalf, SourceRegion.RightHalf)) {
            val parameters = ScreenCaptureParameters(sourceRegion = region)
            val api31 = resolveDefinitivePlan(parameters, 1080, 2400, platformSdkInt = Build.VERSION_CODES.S)
            val api32 = resolveDefinitivePlan(parameters, 1080, 2400, platformSdkInt = Build.VERSION_CODES.S_V2)
            assertMinimumTarget(api31, CaptureTargetMode.Full, 1080, 2400)
            assertMinimumTarget(api32, CaptureTargetMode.Downscaled, 540, 1200)
            assertImageSize(api32, 270, 1200)
            assertEquals(api31.outputInfo, api32.outputInfo)

            val sameWidth = parameters.copy(outputSize = OutputSize.TargetSize(540, 1200, OutputSize.ContentMode.Stretch))
            val fullWidth = resolveDefinitivePlan(sameWidth, 1080, 2400, platformSdkInt = Build.VERSION_CODES.S_V2)
            assertMinimumTarget(fullWidth, CaptureTargetMode.Full, 1080, 2400)
        }
    }

    @Test
    fun targetCoversTheRotatedCropAndAlignsItsEdges() {
        val parameters = ScreenCaptureParameters(
            crop = CropInsetsPx(left = 4, top = 4, right = 8, bottom = 4),
            rotation = Rotation.Degrees90,
            outputSize = OutputSize.TargetSize(3, 7, OutputSize.ContentMode.Stretch),
        )
        val rotated = resolveDefinitivePlan(parameters, 24, 16, platformSdkInt = Build.VERSION_CODES.S_V2)
        assertImageSize(rotated, 3, 7)
        // A 15 × 10 target covers the output but would place the left and top edges at 2.5.
        assertMinimumTarget(rotated, CaptureTargetMode.Downscaled, 18, 12)
    }

    @Test
    fun croppingARightHalfCanRealignTheCutAndAllowDownscaling() {
        val realigned = ScreenCaptureParameters(
            sourceRegion = SourceRegion.RightHalf,
            crop = CropInsetsPx(left = 1, top = 0, right = 0, bottom = 2),
            outputSize = OutputSize.TargetSize(2, 8),
        )
        val fitted = resolveDefinitivePlan(realigned, 10, 6, platformSdkInt = Build.VERSION_CODES.S_V2)
        assertEquals(ImageRect.create(6, 0, 10, 4), fitted.outputInfo.appliedSourceRect)
        assertImageSize(fitted, 2, 2)
        assertMinimumTarget(fitted, CaptureTargetMode.Downscaled, 5, 3)
    }
}
