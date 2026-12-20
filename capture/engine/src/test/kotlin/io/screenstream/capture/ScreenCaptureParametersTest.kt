package io.screenstream.capture

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

internal class ScreenCaptureParametersTest {
    @Test
    fun defaultRequestUsesTheEntireSourceAtHalfSizeAndAutomaticRate() {
        val defaults = ScreenCaptureParameters()
        assertEquals(SourceRegion.Full, defaults.sourceRegion)
        assertEquals(CropInsetsPx(0, 0, 0, 0), CropInsetsPx.ZERO)
        assertEquals(CropInsetsPx.ZERO, defaults.crop)
        assertEquals(OutputSize.ScaleFactor(0.5), defaults.outputSize)
        assertEquals(Rotation.Degrees0, defaults.rotation)
        assertEquals(Mirror.None, defaults.mirror)
        assertEquals(ColorMode.Color, defaults.colorMode)
        assertEquals(FrameRate.Auto, defaults.frameRate)
    }

    @Test
    fun rotationDegreesMatchTheClockwiseAngle() {
        assertEquals(
            listOf(0, 90, 180, 270),
            listOf(Rotation.Degrees0, Rotation.Degrees90, Rotation.Degrees180, Rotation.Degrees270).map { it.degrees },
        )
    }

    @Test
    fun copyReplacesOnlyTheSpecifiedSettingAndPreservesTheOriginal() {
        val original = nonDefaultParameters()
        val copy = original.copy()
        assertNotSame(original, copy)
        assertEqualWithHashCode(original, copy)

        fun assertCopy(expected: ScreenCaptureParameters, actual: ScreenCaptureParameters) {
            assertNotEquals(original, actual)
            assertEqualWithHashCode(expected, actual)
            assertEquals(nonDefaultParameters(), original)
        }

        assertCopy(nonDefaultParameters(region = SourceRegion.LeftHalf), original.copy(sourceRegion = SourceRegion.LeftHalf))
        assertCopy(nonDefaultParameters(crop = CropInsetsPx.ZERO), original.copy(crop = CropInsetsPx.ZERO))
        assertCopy(nonDefaultParameters(size = OutputSize.ScaleFactor(1.0)), original.copy(outputSize = OutputSize.ScaleFactor(1.0)))
        assertCopy(nonDefaultParameters(rotation = Rotation.Degrees180), original.copy(rotation = Rotation.Degrees180))
        assertCopy(nonDefaultParameters(mirror = Mirror.Horizontal), original.copy(mirror = Mirror.Horizontal))
        assertCopy(nonDefaultParameters(color = ColorMode.Color), original.copy(colorMode = ColorMode.Color))
        assertCopy(nonDefaultParameters(rate = FrameRate.MaxFps(60)), original.copy(frameRate = FrameRate.MaxFps(60)))
    }

    @Test
    fun maxFpsAcceptsBothBoundsAndRejectsAdjacentValues() {
        assertEquals(1..120, FrameRate.MAX_FPS_RANGE)
        for (fps in listOf(1, 120)) assertEquals(fps, FrameRate.MaxFps(fps).fps)
        for (fps in listOf(0, 121)) assertFailsWith<IllegalArgumentException>("fps=$fps") { FrameRate.MaxFps(fps) }
        assertStructuralEquality({ FrameRate.MaxFps(60) }, FrameRate.MaxFps(61))
    }

    @Test
    fun samplingIntervalEnforcesInclusiveBoundsAtNanosecondPrecision() {
        assertEquals(1.seconds..3_600.seconds, FrameRate.SAMPLING_INTERVAL_RANGE)
        for (interval in listOf(1.seconds, 1.seconds + 1.nanoseconds, 3_600.seconds)) {
            assertEquals(interval, FrameRate.SamplingInterval(interval).interval)
        }
        for (interval in listOf(
            999.milliseconds, 1.seconds - 1.nanoseconds, 3_600.seconds + 1.nanoseconds, 3_600_001.milliseconds, Duration.INFINITE,
        )) {
            assertFailsWith<IllegalArgumentException>("interval=$interval") { FrameRate.SamplingInterval(interval) }
        }
        assertStructuralEquality({ FrameRate.SamplingInterval(1_500.milliseconds) }, FrameRate.SamplingInterval(1_501.milliseconds))
    }

    @Test
    fun scaleFactorAcceptsOnlyFinitePositiveValues() {
        for (factor in listOf(Double.MIN_VALUE, 1.0, Double.MAX_VALUE)) {
            assertEquals(factor, OutputSize.ScaleFactor(factor).factor, 0.0)
        }
        for (factor in listOf(0.0, -0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            assertFailsWith<IllegalArgumentException>("factor=$factor") { OutputSize.ScaleFactor(factor) }
        }
        assertStructuralEquality({ OutputSize.ScaleFactor(0.75) }, OutputSize.ScaleFactor(0.76))
    }

    @Test
    fun targetSizeRequiresPositiveBoundsAndDefaultsToAspectFit() {
        assertEquals(OutputSize.ContentMode.AspectFit, OutputSize.TargetSize(1920, 1080).contentMode)
        val largest = OutputSize.TargetSize(1, Int.MAX_VALUE)
        assertEquals(1, largest.widthPx)
        assertEquals(Int.MAX_VALUE, largest.heightPx)
        for (invalid in listOf(0, -1)) {
            assertFailsWith<IllegalArgumentException> { OutputSize.TargetSize(invalid, 1) }
            assertFailsWith<IllegalArgumentException> { OutputSize.TargetSize(1, invalid) }
        }
        val stretch = OutputSize.ContentMode.Stretch
        assertStructuralEquality(
            { OutputSize.TargetSize(1280, 720, stretch) },
            OutputSize.TargetSize(1281, 720, stretch), OutputSize.TargetSize(1280, 721, stretch), OutputSize.TargetSize(1280, 720),
        )
    }

    @Test
    fun eachCropEdgeIsNonnegativeAndPartOfTheValue() {
        assertFailsWith<IllegalArgumentException> { CropInsetsPx(-1, 0, 0, 0) }
        assertFailsWith<IllegalArgumentException> { CropInsetsPx(0, -1, 0, 0) }
        assertFailsWith<IllegalArgumentException> { CropInsetsPx(0, 0, -1, 0) }
        assertFailsWith<IllegalArgumentException> { CropInsetsPx(0, 0, 0, -1) }
        assertStructuralEquality(
            { CropInsetsPx(1, 2, 3, 4) },
            CropInsetsPx(2, 2, 3, 4), CropInsetsPx(1, 3, 3, 4), CropInsetsPx(1, 2, 4, 4), CropInsetsPx(1, 2, 3, 5),
        )
    }
}
