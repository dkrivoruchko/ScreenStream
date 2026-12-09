package io.screenstream.capture

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

internal class CaptureOutputInfoTest {
    @Test
    fun captureMetricsRequirePositiveDimensionsAndDensity() {
        assertEquals(Int.MAX_VALUE, CaptureMetrics(1, Int.MAX_VALUE, 1).heightPx)
        for (invalid in listOf(0, -1)) {
            assertFailsWith<IllegalArgumentException> { CaptureMetrics(invalid, 1, 1) }
            assertFailsWith<IllegalArgumentException> { CaptureMetrics(1, invalid, 1) }
            assertFailsWith<IllegalArgumentException> { CaptureMetrics(1, 1, invalid) }
        }
        assertStructuralEquality(
            { CaptureMetrics(1920, 1080, 420) },
            CaptureMetrics(1921, 1080, 420), CaptureMetrics(1920, 1081, 420), CaptureMetrics(1920, 1080, 421),
        )
    }

    @Test
    fun captureGeometryRequiresPositiveDimensionsAndDensity() {
        for (invalid in listOf(0, -1)) {
            assertFailsWith<IllegalArgumentException> { CaptureGeometry.create(invalid, 1, 1) }
            assertFailsWith<IllegalArgumentException> { CaptureGeometry.create(1, invalid, 1) }
            assertFailsWith<IllegalArgumentException> { CaptureGeometry.create(1, 1, invalid) }
        }
        assertStructuralEquality(
            { CaptureGeometry.create(1280, 720, 320) },
            CaptureGeometry.create(1281, 720, 320), CaptureGeometry.create(1280, 721, 320), CaptureGeometry.create(1280, 720, 321),
        )
    }

    @Test
    fun imageSizeRequiresTwoPositiveDimensions() {
        assertEquals(Int.MAX_VALUE, ImageSize.create(1, Int.MAX_VALUE).heightPx)
        for (invalid in listOf(0, -1)) {
            assertFailsWith<IllegalArgumentException> { ImageSize.create(invalid, 1) }
            assertFailsWith<IllegalArgumentException> { ImageSize.create(1, invalid) }
        }
        assertStructuralEquality({ ImageSize.create(640, 360) }, ImageSize.create(641, 360), ImageSize.create(640, 361))
    }

    @Test
    fun imageRectRequiresANonnegativeOriginAndOrderedNonemptyEdges() {
        assertEquals(Int.MAX_VALUE, ImageRect.create(0, 0, 1, Int.MAX_VALUE).bottomPx)
        assertFailsWith<IllegalArgumentException> { ImageRect.create(-1, 0, 1, 1) }
        assertFailsWith<IllegalArgumentException> { ImageRect.create(0, -1, 1, 1) }
        assertFailsWith<IllegalArgumentException> { ImageRect.create(0, 0, 0, 1) }
        assertFailsWith<IllegalArgumentException> { ImageRect.create(1, 0, 1, 1) }
        assertFailsWith<IllegalArgumentException> { ImageRect.create(0, 0, 1, 0) }
        assertFailsWith<IllegalArgumentException> { ImageRect.create(0, 1, 1, 1) }
        assertFailsWith<IllegalArgumentException> { ImageRect.create(2, 0, 1, 1) }
        assertFailsWith<IllegalArgumentException> { ImageRect.create(0, 2, 1, 1) }
        assertStructuralEquality(
            { ImageRect.create(1, 2, 7, 8) },
            ImageRect.create(2, 2, 7, 8), ImageRect.create(1, 3, 7, 8), ImageRect.create(1, 2, 8, 8), ImageRect.create(1, 2, 7, 9),
        )
    }

    @Test
    fun appliedRectMayReachButNeverExceedSourceBounds() {
        fun outputWithRect(rect: ImageRect) =
            CaptureOutputInfo.create(ScreenCaptureParameters(), CaptureGeometry.create(4, 3, 320), rect, ImageSize.create(2, 2))

        assertEquals(ImageRect.create(0, 0, 4, 3), outputWithRect(ImageRect.create(0, 0, 4, 3)).appliedSourceRect)
        assertFailsWith<IllegalArgumentException> { outputWithRect(ImageRect.create(0, 0, 5, 3)) }
        assertFailsWith<IllegalArgumentException> { outputWithRect(ImageRect.create(0, 0, 4, 4)) }
    }

    @Test
    fun imageComparisonIgnoresOnlyRateWhileOutputEqualityIncludesIt() {
        val baseline = sampleOutput()
        assertEqualWithHashCode(baseline, sampleOutput())
        assertTrue(baseline.hasSameImageConfigurationAs(sampleOutput()))
        for (rate in listOf(FrameRate.Auto, FrameRate.MaxFps(30), FrameRate.SamplingInterval(2.seconds))) {
            val changed = sampleOutput(nonDefaultParameters(rate = rate))
            assertNotEquals(baseline, changed)
            assertTrue(baseline.hasSameImageConfigurationAs(changed))
            assertTrue(changed.hasSameImageConfigurationAs(baseline))
        }
    }

    @Test
    fun imageComparisonIncludesRequestedSettingsEvenWithIdenticalResolvedGeometry() {
        // Hold every resolved field fixed to isolate the requested settings in the comparison.
        for (parameters in listOf(
            nonDefaultParameters(region = SourceRegion.Full),
            nonDefaultParameters(crop = CropInsetsPx(2, 2, 3, 4)),
            nonDefaultParameters(crop = CropInsetsPx(1, 3, 3, 4)),
            nonDefaultParameters(crop = CropInsetsPx(1, 2, 4, 4)),
            nonDefaultParameters(crop = CropInsetsPx(1, 2, 3, 5)),
            nonDefaultParameters(size = OutputSize.ScaleFactor(1.0)),
            nonDefaultParameters(size = OutputSize.TargetSize(640, 360)),
            nonDefaultParameters(size = OutputSize.TargetSize(641, 360, OutputSize.ContentMode.Stretch)),
            nonDefaultParameters(size = OutputSize.TargetSize(640, 361, OutputSize.ContentMode.Stretch)),
            nonDefaultParameters(rotation = Rotation.Degrees90),
            nonDefaultParameters(mirror = Mirror.Horizontal),
            nonDefaultParameters(color = ColorMode.Color),
        )) {
            assertDifferentImage(sampleOutput(parameters))
        }
    }

    @Test
    fun imageComparisonIncludesEveryResolvedGeometryField() {
        assertDifferentImage(sampleOutput(geometry = CaptureGeometry.create(1281, 720, 320)))
        assertDifferentImage(sampleOutput(geometry = CaptureGeometry.create(1280, 721, 320)))
        assertDifferentImage(sampleOutput(geometry = CaptureGeometry.create(1280, 720, 321)))
        assertDifferentImage(sampleOutput(rect = ImageRect.create(642, 2, 1277, 716)))
        assertDifferentImage(sampleOutput(rect = ImageRect.create(641, 3, 1277, 716)))
        assertDifferentImage(sampleOutput(rect = ImageRect.create(641, 2, 1278, 716)))
        assertDifferentImage(sampleOutput(rect = ImageRect.create(641, 2, 1277, 717)))
        assertDifferentImage(sampleOutput(size = ImageSize.create(641, 360)))
        assertDifferentImage(sampleOutput(size = ImageSize.create(640, 361)))
    }

    private fun assertDifferentImage(other: CaptureOutputInfo) {
        val baseline = sampleOutput()
        assertNotEquals(baseline, other)
        assertFalse(baseline.hasSameImageConfigurationAs(other), other.toString())
        assertFalse(other.hasSameImageConfigurationAs(baseline), other.toString())
    }
}
