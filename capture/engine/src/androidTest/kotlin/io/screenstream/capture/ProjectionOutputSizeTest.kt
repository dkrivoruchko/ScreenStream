package io.screenstream.capture

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.runner.RunWith
import kotlin.test.Test

@RunWith(AndroidJUnit4::class)
internal class ProjectionOutputSizeTest {
    @Test
    fun defaultStartCapturesFreshHalfScaleFrames() = ProjectionCaptureFixture.history(
        "untouched-defaults", listOf("scene-a", "scene-b"),
    ) {
        start()
        checkpoint("scene-a")
        checkpoint("scene-b")
    }

    @Test
    fun explicitHalfSizeStretchCapturesFreshWholeDisplayFrames() = ProjectionCaptureFixture.history(
        "explicit-half-stretch", listOf("scene-a", "scene-b"),
    ) {
        val parameters = halfDisplayStretch()
        start(parameters)
        checkpoint("scene-a", parameters)
        checkpoint("scene-b", parameters)
    }

    @Test
    fun switchingBetweenFitAndStretchPreservesWholeDisplayMapping() = ProjectionCaptureFixture.history(
        "target-size-round-trip", listOf("full-before", "fit", "stretch", "regrowth", "full-after"),
    ) {
        val fullScale = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        val halfStretch = halfDisplayStretch()
        val fit = fullScale.copy(outputSize = OutputSize.TargetSize((display.width + 1) / 2, display.height))
        val stretch = fullScale.copy(outputSize = OutputSize.TargetSize(display.width / 3, display.height / 4, OutputSize.ContentMode.Stretch))
        requireSizingCoverage(stretch)
        start(fullScale)
        checkpoint("full-before", fullScale)
        updateAndCheckpoint("fit", fit)
        updateAndCheckpoint("stretch", stretch)
        updateAndCheckpoint("regrowth", halfStretch)
        updateAndCheckpoint("full-after", fullScale)
    }

    @Test
    fun fullToHalfScaleAndBackPreservesFreshPixels() = ProjectionCaptureFixture.history(
        "live-full-downscale-full", listOf("full-before", "half", "full-after"),
    ) {
        val fullScale = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        start(fullScale)
        checkpoint("full-before", fullScale)
        updateAndCheckpoint("half", ProjectionCaptureFixture.expectedDefaults)
        updateAndCheckpoint("full-after", fullScale)
    }

    @Test
    fun shrinkingThenGrowingPastInitialScalePreservesWholeDisplayMapping() = ProjectionCaptureFixture.history(
        "shrink-regrowth-growth", listOf("half-before", "quarter", "three-eighths", "three-quarters", "half-after"),
    ) {
        val quarter = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(0.25))
        requireSizingCoverage(quarter)
        start()
        checkpoint("half-before")
        updateAndCheckpoint("quarter", quarter)
        for ((name, factor) in listOf("three-eighths" to 0.375, "three-quarters" to 0.75, "half-after" to 0.5)) {
            updateAndCheckpoint(name, ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(factor)))
        }
    }
}
