package io.screenstream.vnc

import io.screenstream.capture.ColorMode
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.FrameRate
import io.screenstream.capture.Mirror
import io.screenstream.capture.OutputSize
import io.screenstream.capture.Rotation
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.SourceRegion
import io.screenstream.capture.vnc.FramebufferSize
import io.screenstream.vnc.settings.ImageSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

internal class VncCaptureImageTest {
    @Test
    fun captureUsesTheSelectedOutputAndIgnoresDisabledCropInsets() {
        val target = OutputSize.TargetSize(40, 60)
        val insets = CropInsetsPx(1, 2, 3, 4)
        val settings = ImageSettings(
            sourceRegion = SourceRegion.RightHalf,
            cropInsets = insets,
            scalePercent = 62.5,
            targetSize = target,
            rotation = Rotation.Degrees270,
            mirror = Mirror.Horizontal,
            colorMode = ColorMode.Grayscale,
            frameRate = FrameRate.MaxFps(17),
        )
        val scaled = ScreenCaptureParameters(
            sourceRegion = SourceRegion.RightHalf,
            crop = CropInsetsPx.ZERO,
            outputSize = OutputSize.ScaleFactor(0.625),
            rotation = Rotation.Degrees270,
            mirror = Mirror.Horizontal,
            colorMode = ColorMode.Grayscale,
            frameRate = FrameRate.MaxFps(17),
        )
        assertEquals(scaled, VncCaptureImage(settings).parameters)

        val cropped = settings.copy(cropEnabled = true, outputSelection = ImageSettings.OutputSelection.TargetSize)
        assertEquals(scaled.copy(crop = insets, outputSize = target), VncCaptureImage(cropped).parameters)
    }

    @Test
    fun rightHalfKeepsTheOddColumnBeforeCroppingAndRotation() {
        val right = ImageSettings(
            sourceRegion = SourceRegion.RightHalf,
            cropEnabled = true,
            cropInsets = CropInsetsPx(1, 2, 1, 1),
            rotation = Rotation.Degrees270,
            scalePercent = 50.0,
        )
        val left = right.copy(sourceRegion = SourceRegion.LeftHalf, rotation = Rotation.Degrees90)
        val uncropped = right.copy(cropEnabled = false, scalePercent = 62.5)

        // The two crops are 5×8 and 4×8 before rotation.
        assertEquals(FramebufferSize(4, 3), VncCaptureImage(right).estimateSize(13, 11))
        assertEquals(FramebufferSize(4, 2), VncCaptureImage(left).estimateSize(13, 11))
        assertEquals(FramebufferSize(7, 4), VncCaptureImage(uncropped).estimateSize(13, 11))
    }

    @Test
    fun aspectFitUsesTheRotatedCrop() {
        val image = VncCaptureImage(
            ImageSettings(
                cropEnabled = true,
                cropInsets = CropInsetsPx(1, 2, 3, 4),
                rotation = Rotation.Degrees90,
                outputSelection = ImageSettings.OutputSelection.TargetSize,
                targetSize = OutputSize.TargetSize(9, 14),
            ),
        )

        // A 20×10 crop rotates to 10×20. Only the temporary stretch fills both axes.
        val stretch = OutputSize.TargetSize(9, 14, OutputSize.ContentMode.Stretch)
        assertEquals(FramebufferSize(9, 14), image.estimateSize(24, 16, stretch))
        assertEquals(FramebufferSize(7, 14), image.estimateSize(24, 16))
    }

    @Test
    fun aspectFitRoundsHalfPixelsUpAndKeepsBothAxesVisible() {
        val target = OutputSize.TargetSize(15, 15)
        val image = VncCaptureImage(ImageSettings(outputSelection = ImageSettings.OutputSelection.TargetSize, targetSize = target))

        // A floating-point scale would turn the exact tie into 7.499999999999999.
        assertEquals(FramebufferSize(15, 8), image.estimateSize(22, 11))
        assertEquals(FramebufferSize(8, 15), image.estimateSize(11, 22))
        assertEquals(FramebufferSize(1, 15), image.estimateSize(1, 1000))
        assertEquals(FramebufferSize(15, 1), image.estimateSize(1000, 1))
    }

    @Test
    fun minimumScaleKeepsOnePixelOnlyWhenTheSelectionHasContent() {
        val right = ImageSettings(sourceRegion = SourceRegion.RightHalf, scalePercent = 0.01)
        val left = right.copy(sourceRegion = SourceRegion.LeftHalf)
        val cropped = VncCaptureImage(right.copy(cropEnabled = true, cropInsets = CropInsetsPx(1, 0, 1, 0)))

        assertNull(VncCaptureImage(left).estimateSize(1, 10))
        assertNull(VncCaptureImage(right).estimateSize(1, 10))
        assertEquals(FramebufferSize(1, 1), VncCaptureImage(right).estimateSize(2, 1))
        assertNull(cropped.estimateSize(4, 7))
        assertEquals(FramebufferSize(1, 1), cropped.estimateSize(5, 7))
    }

    @Test
    fun emptySourceHasNoPreviewEvenWithAStretchTarget() {
        val stretch = OutputSize.TargetSize(2, 2, OutputSize.ContentMode.Stretch)
        val image = VncCaptureImage(ImageSettings())
        assertNull(image.estimateSize(0, 10, stretch))
        assertNull(image.estimateSize(10, 0, stretch))

        val max = Int.MAX_VALUE
        for (insets in listOf(CropInsetsPx(max, 0, max, 0), CropInsetsPx(0, max, 0, max))) {
            val cropped = VncCaptureImage(ImageSettings(cropEnabled = true, cropInsets = insets))
            assertNull(cropped.estimateSize(10, 10, stretch))
        }
    }

    @Test
    fun scaledFramebufferMustFitRfbCoordinatesAndPackedRgbaStorage() {
        val image = VncCaptureImage(ImageSettings(scalePercent = 100.0))
        assertEquals(FramebufferSize(65535, 1), image.estimateSize(65535, 1))
        assertNull(image.estimateSize(65536, 1))
        assertNull(image.estimateSize(1, 65536))
        assertEquals(FramebufferSize(32768, 16383), image.estimateSize(32768, 16383))
        assertNull(image.estimateSize(32768, 16384))
        assertEquals(FramebufferSize(32768, 8192), image.estimateSize(65536, 16384, OutputSize.ScaleFactor(0.5)))
    }
}
