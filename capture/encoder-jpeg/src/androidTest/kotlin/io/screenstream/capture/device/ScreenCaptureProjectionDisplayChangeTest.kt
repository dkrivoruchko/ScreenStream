package io.screenstream.capture.device

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureParameters
import org.junit.runner.RunWith
import kotlin.test.Test

/** Exercises actual default-display rotation on a qualified phone with a fixed capture request in each history. */
@RunWith(AndroidJUnit4::class)
internal class ScreenCaptureProjectionDisplayChangeTest {
    // Verification: IMG-02
    @Test
    fun rotationAtFullScalePreservesMapping() = ProjectionCaptureFixture.history(
        "actual-rotation-full", listOf("initial", "rotated-platform", "rotated", "restored-platform", "restored"),
    ) {
        val full = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        start(full)
        checkpoint("initial", full)
        rotateDisplayAndCheckpoint("rotated", full)
        restoreDisplayRotationAndCheckpoint("restored", full)
    }

    // Verification: IMG-02
    @Test
    fun rotationAtDefaultScalePreservesMapping() = ProjectionCaptureFixture.history(
        "actual-rotation-default", listOf("initial", "rotated-platform", "rotated", "restored-platform", "restored"),
    ) {
        val expected = ProjectionCaptureFixture.EXPECTED_DEFAULT_PARAMETERS
        start()
        checkpoint("initial", expected)
        rotateDisplayAndCheckpoint("rotated", expected)
        restoreDisplayRotationAndCheckpoint("restored", expected)
    }
}
