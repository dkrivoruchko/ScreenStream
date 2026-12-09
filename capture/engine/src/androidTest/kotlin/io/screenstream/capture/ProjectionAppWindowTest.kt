package io.screenstream.capture

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith
import kotlin.test.Test

@RunWith(AndroidJUnit4::class)
internal class ProjectionAppWindowTest {
    @Test
    fun coveringSelectedTaskChangesVisibilityWithoutCapturingCoverPixels() {
        assumeTrue("App-window capture requires API 34+", Build.VERSION.SDK_INT >= 34)
        ProjectionCaptureFixture.history("single-app-visibility", listOf("selected-task", "restored-task")) {
            startAppWindowCapture()
            checkpoint("selected-task")
            verifyVisibleTask()
            val initialSequence = checkNotNull(latestFrameSequence()) { "No selected-task frame after the first checkpoint" }
            val cover = CoveringTaskOracle(lastCheckpointExpectation(), coveringSceneReference)
            val result = runCatching {
                inspectFramesDuringCover(cover::inspect) {
                    val actualCover = coverScene()
                    cover.verifyReference(actualCover)
                    verifyTaskVisibility(false)
                    evidence.text("covering-task", "scene=$actualCover\nstate=${captureSession.state.value}\n")
                    bringSceneToFront()
                    checkpoint("restored-task")
                    verifyVisibleTask()
                    checkNotNull(latestFrameSequence(initialSequence)) { "No newer frame after restoring the selected task" }
                }
            }
            cover.verifyFrames(evidence, result)
        }
    }

    private suspend fun ProjectionCaptureFixture.verifyVisibleTask() {
        val active = verifyTaskVisibility(true)
        val geometry = active.outputInfo.captureGeometry
        val bounds = sceneTaskBounds()
        check(geometry.widthPx == bounds.width && geometry.heightPx == bounds.height) {
            "App-window capture is ${geometry.widthPx}x${geometry.heightPx}, expected ${bounds.width}x${bounds.height} from $bounds"
        }
    }

    private suspend fun ProjectionCaptureFixture.verifyTaskVisibility(visible: Boolean): ScreenCaptureState.Active {
        val state = awaitSessionState("captured task visibility becomes $visible") {
            it is ScreenCaptureState.Terminal ||
                    (it is ScreenCaptureState.Active && it.isCapturedContentVisible == visible)
        }
        check(state is ScreenCaptureState.Active && state.isCapturedContentVisible == visible) {
            "Expected active app-window capture with visibility=$visible, got $state"
        }
        check(lastCheckpointExpectation().matches(state.outputInfo)) {
            "Visibility changed the selected output at visible=$visible: $state"
        }
        return state
    }
}
