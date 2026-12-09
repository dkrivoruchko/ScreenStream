package io.screenstream.capture.device

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.screenstream.capture.ScreenCaptureState
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.test.Test

@RunWith(AndroidJUnit4::class)
internal class ScreenCaptureProjectionSingleAppTest {
    // Verification: IMG-03
    @Test
    fun singleAppCaptureFollowsSelectedTaskAndVisibility() {
        assumeTrue("App-window capture requires API 34+", Build.VERSION.SDK_INT >= 34)
        ProjectionCaptureFixture.history("single-app-visibility", listOf("selected-task", "restored-task")) {
            startSingleApp()
            checkpoint("selected-task")
            verifyVisibleTask()
            val initialFrame = checkNotNull(lastFrame()) { "No selected-task frame after the first checkpoint" }
            val selected = selectedTaskReference()
            val covering = coveringSceneReference
            val width = selected.outputWidthPx
            val height = selected.outputHeightPx
            val coveringPatches = covering.basePatchesInFrame(width, height)
            val patches = distinguishingPatches(coveringPatches, selected)
            check(patches.isNotEmpty()) { "The qualified scenes have no distinguishable guarded patches" }
            val coveringReference = coveringReferenceFrame(coveringPatches, width, height)
            check(patches.any { it.matches(coveringReference) }) {
                "The covering reference did not trigger the leak check"
            }
            var offending: Pair<OwnedProjectionFrame, String>? = null
            val history = runCatching {
                inspectFramesDuringCover(
                    inspect = { frame ->
                        if (offending == null) {
                            val size = frame.outputInfo.finalImageSize
                            val problem = if (size.widthPx != width || size.heightPx != height) {
                                "App-window frame extent changed to $size"
                            } else {
                                patches.firstOrNull { it.matches(frame.rgba) }?.let { "Covering task leaked at ${it.label}" }
                            }
                            if (problem != null) offending = frame.copy(rgba = frame.rgba.copyOf()) to problem
                        }
                    },
                ) {
                    val actualCover = coverScene()
                    check(actualCover.display == covering.display && actualCover.basePatches() == covering.basePatches()) {
                        "Covering-task base patches changed from the qualified reference"
                    }
                    verifyTaskVisibility(false)
                    evidenceText("covering-task", "scene=$actualCover\nstate=${captureSession.state.value}\n")
                    bringSceneToFront()
                    checkpoint("restored-task")
                    verifyVisibleTask()
                    checkNotNull(lastFrame(initialFrame.sequence)) { "No new submitted frame after restoring the selected task" }
                }
            }
            offending?.let { (frame, problem) ->
                val failure = AssertionError("$problem in app-window frame ${frame.sequence}", history.exceptionOrNull())
                try {
                    evidenceFailedFrame("covering-task-offending-frame", frame)
                } catch (diagnosticFailure: Exception) {
                    failure.addSuppressed(diagnosticFailure)
                }
                throw failure
            }
            history.getOrThrow()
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
            it is ScreenCaptureState.Failed || it is ScreenCaptureState.Stopped ||
                    (it is ScreenCaptureState.Active && it.isCapturedContentVisible == visible)
        }
        check(state is ScreenCaptureState.Active && state.isCapturedContentVisible == visible) {
            "Expected active app-window capture with visibility=$visible, got $state"
        }
        return state
    }

    private fun ProjectionScene.basePatches(): List<ScenePatch> = patches.filterNot { it.epoch }

    private fun ProjectionScene.basePatchesInFrame(width: Int, height: Int): List<ScenePatch> {
        val source = PixelRect(0, 0, display.width, display.height)
        return basePatches().map { it.copy(rect = it.rect.inFrame(source, width, height)) }
    }

    private fun coveringReferenceFrame(patches: List<ScenePatch>, width: Int, height: Int): ByteArray {
        val rgba = ByteArray(width * height * 4)
        for (offset in 3 until rgba.size step 4) rgba[offset] = 0xFF.toByte()
        for ((_, rect, color) in patches) {
            val red = (color shr 16).toByte()
            val green = (color shr 8).toByte()
            val blue = color.toByte()
            for (y in rect.top until rect.bottom) {
                for (x in rect.left until rect.right) {
                    val offset = (y * width + x) * 4
                    rgba[offset] = red
                    rgba[offset + 1] = green
                    rgba[offset + 2] = blue
                }
            }
        }
        return rgba
    }

    /** Compares only interiors where the two qualified sources predict distinguishable colors. */
    private fun distinguishingPatches(
        coveringPatches: List<ScenePatch>,
        selected: ProjectionExpectation,
    ): List<CoverPatch> {
        val width = selected.outputWidthPx
        val height = selected.outputHeightPx
        val selectedPatches = selected.scene.basePatches().map {
            it.copy(rect = it.rect.inFrame(selected.sourceRect, width, height))
        }
        return buildList {
            for (cover in coveringPatches) {
                val rect = cover.rect
                for (reference in selectedPatches) {
                    if (colorDistance(cover.color, reference.color) <= 2 * COLOR_TOLERANCE) continue
                    if (!hasOppositeChannelOrder(cover.color, reference.color)) continue
                    val left = maxOf(rect.left, reference.rect.left) + PATCH_GUARD_PX
                    val top = maxOf(rect.top, reference.rect.top) + PATCH_GUARD_PX
                    val right = minOf(rect.right, reference.rect.right) - PATCH_GUARD_PX
                    val bottom = minOf(rect.bottom, reference.rect.bottom) - PATCH_GUARD_PX
                    if (right - left < 4 || bottom - top < 4) continue
                    val offsets = IntArray(9) { index ->
                        val x = left + (right - left) * (index % 3 + 1) / 4
                        val y = top + (bottom - top) * (index / 3 + 1) / 4
                        (y * width + x) * 4
                    }
                    add(CoverPatch(cover.label, cover.color, offsets))
                }
            }
        }
    }

    private fun PixelRect.inFrame(source: PixelRect, width: Int, height: Int): PixelRect = PixelRect(
        ceil((left - source.left).toDouble() * width / source.width).toInt().coerceIn(0, width),
        ceil((top - source.top).toDouble() * height / source.height).toInt().coerceIn(0, height),
        floor((right - source.left).toDouble() * width / source.width).toInt().coerceIn(0, width),
        floor((bottom - source.top).toDouble() * height / source.height).toInt().coerceIn(0, height),
    )

    private class CoverPatch(val label: String, private val color: Int, private val offsets: IntArray) {
        fun matches(rgba: ByteArray): Boolean = offsets.all {
            colorDistance(ProjectionImageOracle.pixel(rgba, it), color) <= COLOR_TOLERANCE
        }
    }

    private companion object {
        const val COLOR_TOLERANCE = 24
        const val PATCH_GUARD_PX = 4

        fun hasOppositeChannelOrder(first: Int, second: Int): Boolean {
            val minimumGap = 2 * COLOR_TOLERANCE
            for (firstShift in 16 downTo 8 step 8) {
                for (secondShift in firstShift - 8 downTo 0 step 8) {
                    val firstGap = (first shr firstShift and 255) - (first shr secondShift and 255)
                    val secondGap = (second shr firstShift and 255) - (second shr secondShift and 255)
                    val oppositeOrder = (firstGap > 0) != (secondGap > 0)
                    if (abs(firstGap) > minimumGap && abs(secondGap) > minimumGap && oppositeOrder) return true
                }
            }
            return false
        }

        fun colorDistance(first: Int, second: Int): Int = maxOf(
            abs((first shr 16 and 255) - (second shr 16 and 255)),
            abs((first shr 8 and 255) - (second shr 8 and 255)),
            abs((first and 255) - (second and 255)),
        )
    }
}
