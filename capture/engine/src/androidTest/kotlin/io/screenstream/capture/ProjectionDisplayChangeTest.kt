package io.screenstream.capture

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.runner.RunWith
import kotlin.test.Test

@RunWith(AndroidJUnit4::class)
internal class ProjectionDisplayChangeTest {
    @Test
    fun rotatingAtFullScaleKeepsFreshPixelsAligned() = verifyRotation(
        "actual-rotation-full", ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0)),
    )

    @Test
    fun rotatingAtDefaultScaleKeepsFreshPixelsAligned() = verifyRotation("actual-rotation-default")

    private fun verifyRotation(history: String, request: ScreenCaptureParameters? = null) = ProjectionCaptureFixture.history(
        history, listOf("initial", "rotated-platform", "rotated", "restored-platform", "restored"),
    ) {
        start(request)
        val expected = request ?: ProjectionCaptureFixture.expectedDefaults
        checkpoint("initial", expected)
        rotateDisplayAndCheckpoint("rotated", expected)
        restoreDisplayRotationAndCheckpoint("restored", expected)
    }

    @Test
    fun shrinkingAndRestoringDisplayAspectRatioKeepsFreshPixelsAligned() = ProjectionCaptureFixture.history(
        "source-aspect-shrink",
        listOf("source-resize-eligibility", "initial", "shrunk-platform", "shrunk", "restored-platform", "restored"),
        edgeToEdgeScene = true,
    ) {
        shrinkAndRestoreDisplay()
    }
}
