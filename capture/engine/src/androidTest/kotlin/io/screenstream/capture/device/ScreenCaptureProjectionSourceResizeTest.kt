package io.screenstream.capture.device

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.runner.RunWith
import kotlin.test.Test

@RunWith(AndroidJUnit4::class)
internal class ScreenCaptureProjectionSourceResizeTest {
    // Verification: IMG-03
    @Test
    fun sourceAspectShrinkRoundTripPreservesMapping() {
        ProjectionCaptureFixture.history(
            "source-aspect-shrink",
            listOf("source-resize-eligibility", "initial", "shrunk-platform", "shrunk", "restored-platform", "restored"),
            edgeToEdgeScene = true,
        ) {
            sourceAspectResize()
        }
    }
}
