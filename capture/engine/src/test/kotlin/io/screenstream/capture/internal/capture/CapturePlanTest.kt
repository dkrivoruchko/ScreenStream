package io.screenstream.capture.internal.capture

import io.screenstream.capture.ImageRect
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class CapturePlanTest {
    @Test
    fun changingEitherSourceDimensionRequiresReplacementEvenWhenTheTargetFits() {
        val installed = capturePlan(8, 8, CaptureTargetMode.Downscaled, 4, 4)
        val narrower = capturePlan(4, 8, CaptureTargetMode.Downscaled, 2, 4)
        val shorter = capturePlan(8, 4, CaptureTargetMode.Downscaled, 4, 2)
        val smallerMinimum = capturePlan(8, 8, CaptureTargetMode.Downscaled, 2, 2)

        assertTrue(smallerMinimum.canReuseTarget(installed, CaptureTargetMode.Downscaled, 4, 4))
        assertFalse(narrower.canReuseTarget(installed, CaptureTargetMode.Downscaled, 4, 4))
        assertFalse(shorter.canReuseTarget(installed, CaptureTargetMode.Downscaled, 4, 4))
    }

    @Test
    fun retainedExtentMustAlignCutsAlongBothAxesOfANonSquareSource() {
        // A retained 16 x 8 target bisects evenly but cannot cut one third of the width.
        // An 18 x 9 target does the opposite. Both cover the last installed minimum of 12 x 6.
        val installed = capturePlan(24, 12, CaptureTargetMode.Downscaled, 12, 6)
        val widthCut = capturePlan(
            24, 12, CaptureTargetMode.Downscaled, 12, 6,
            appliedSourceRect = ImageRect.create(8, 0, 24, 12), outputWidthPx = 8,
        )
        val heightCut = capturePlan(
            24, 12, CaptureTargetMode.Downscaled, 12, 6,
            appliedSourceRect = ImageRect.create(0, 0, 24, 6), outputHeightPx = 3,
        )

        assertFalse(widthCut.canReuseTarget(installed, CaptureTargetMode.Downscaled, 16, 8))
        assertTrue(widthCut.canReuseTarget(installed, CaptureTargetMode.Downscaled, 18, 9))
        assertTrue(heightCut.canReuseTarget(installed, CaptureTargetMode.Downscaled, 16, 8))
        assertFalse(heightCut.canReuseTarget(installed, CaptureTargetMode.Downscaled, 18, 9))
    }
}
