package io.screenstream.capture

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.runner.RunWith
import kotlin.test.Test

@RunWith(AndroidJUnit4::class)
internal class ProjectionRegionAndCropTest {
    @Test
    fun regionAndCropRoundTripsKeepFixedOutputSizeAndRemapPixels() = ProjectionCaptureFixture.history(
        "fixed-output-restriction-crop", listOf("full-before", "right-half", "full-middle", "asymmetric-crop", "full-after"),
    ) {
        val wholeDisplay = halfDisplayStretch()
        val cropped = wholeDisplay.copy(crop = CropInsetsPx(display.width / 8, display.height / 10, display.width / 5, display.height / 7))
        start(wholeDisplay)
        checkpoint("full-before", wholeDisplay)
        updateAndCheckpoint("right-half", wholeDisplay.copy(sourceRegion = SourceRegion.RightHalf))
        updateAndCheckpoint("full-middle", wholeDisplay)
        updateAndCheckpoint("asymmetric-crop", cropped)
        updateAndCheckpoint("full-after", wholeDisplay)
    }

    @Test
    fun halfScaleRegionAndCropChangesResizeAndRemapFreshPixels() = ProjectionCaptureFixture.history(
        "half-scale-region-crop", listOf("full-before", "right-half", "crop", "full-after"),
    ) {
        val wholeDisplay = ProjectionCaptureFixture.expectedDefaults
        val rightHalf = wholeDisplay.copy(sourceRegion = SourceRegion.RightHalf)
        val cropped = wholeDisplay.copy(crop = CropInsetsPx(display.width / 10, display.height / 10, display.width / 5, display.height / 5))
        requireSizingCoverage(rightHalf)
        requireSizingCoverage(cropped)
        start(wholeDisplay)
        checkpoint("full-before", wholeDisplay)
        updateAndCheckpoint("right-half", rightHalf)
        updateAndCheckpoint("crop", cropped)
        updateAndCheckpoint("full-after", wholeDisplay)
    }

    @Test
    fun invalidCropRetainsLastOutputUntilValidUpdateRestoresFreshPixels() = ProjectionCaptureFixture.history(
        "invalid-crop-recovery", listOf("valid-before", "invalid-crop", "recovered"),
    ) {
        val wholeDisplay = halfDisplayStretch()
        start(wholeDisplay)
        checkpoint("valid-before", wholeDisplay)
        invalidCropAndRecover("invalid-crop", wholeDisplay.copy(crop = CropInsetsPx(Int.MAX_VALUE, 0, 0, 0)), wholeDisplay)
    }
}
