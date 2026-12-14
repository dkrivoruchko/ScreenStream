package io.screenstream.capture.jpeg.projection

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureParameters
import org.junit.runner.RunWith
import kotlin.test.Test

@RunWith(AndroidJUnit4::class)
internal class ScreenCaptureProjectionSizingTest {
    @Test
    fun liveScaleRoundTripPreservesMapping() = ProjectionCaptureFixture.history(
        "live-full-downscale-full", listOf("full-before", "half", "full-after"),
    ) {
        val full = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        start(full, checkJpegBounds = true)
        checkpoint("full-before", full)
        updateAndCheckpoint("half", ProjectionCaptureFixture.EXPECTED_DEFAULT_PARAMETERS)
        updateAndCheckpoint("full-after", full)
    }
}
