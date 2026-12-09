package io.screenstream.capture.device

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureParameters
import org.junit.runner.RunWith
import kotlin.test.Test

@RunWith(AndroidJUnit4::class)
internal class ScreenCaptureProjectionSizingTest {
    // Verification: IMG-03
    @Test
    fun defaultsPreserveWholeDisplayAndFreshContent() = ProjectionCaptureFixture.history(
        "untouched-defaults", listOf("scene-a", "scene-b"),
    ) {
        start()
        checkpoint("scene-a")
        checkpoint("scene-b")
    }

    // Verification: IMG-03
    @Test
    fun explicitHalfSizeStretchPreservesWholeDisplayAndFreshContent() = ProjectionCaptureFixture.history(
        "equal-output-full-input-control", listOf("scene-a", "scene-b"),
    ) {
        val parameters = explicitHalfSizeStretchParameters()
        start(parameters)
        checkpoint("scene-a", parameters)
        checkpoint("scene-b", parameters)
    }

    // Verification: IMG-03
    @Test
    fun liveScaleRoundTripPreservesMapping() = ProjectionCaptureFixture.history(
        "live-full-downscale-full", listOf("full-before", "half", "full-after"),
    ) {
        val full = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        start(full)
        checkpoint("full-before", full)
        updateAndCheckpoint("half", ProjectionCaptureFixture.EXPECTED_DEFAULT_PARAMETERS)
        updateAndCheckpoint("full-after", full)
    }

    // Verification: IMG-03
    @Test
    fun liveScaleSequencePreservesWholeDisplayAndFreshContent() = ProjectionCaptureFixture.history(
        "shrink-regrowth-growth", listOf("half-before", "quarter", "three-eighths", "three-quarters", "half-after"),
    ) {
        start()
        checkpoint("half-before")
        for ((name, factor) in listOf("quarter" to 0.25, "three-eighths" to 0.375, "three-quarters" to 0.75, "half-after" to 0.5)) {
            updateAndCheckpoint(name, ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(factor)))
        }
        // Check applied geometry and submitted RGBA content at each size. A compatible larger Engine target may serve
        // multiple sizes.
    }
}
