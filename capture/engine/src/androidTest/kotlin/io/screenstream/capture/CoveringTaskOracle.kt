package io.screenstream.capture

import io.screenstream.capture.sink.RecordedProjectionFrame
import kotlin.math.abs

/** Examines every active submission, including those replaced before the restored-task checkpoint. */
internal class CoveringTaskOracle(selected: ProjectionExpectation, private val covering: ProjectionScene) {
    private val width = selected.outputWidthPx
    private val height = selected.outputHeightPx
    private val patches: List<CoverPatch>
    private var offending: Pair<RecordedProjectionFrame, String>? = null
    private var lastObservedSequence = 0L

    init {
        val coveringPatches = covering.basePatchesInFrame(width, height)
        patches = distinguishingPatches(coveringPatches, selected)
        check(patches.isNotEmpty()) { "The qualified scenes have no distinguishable guarded patches" }
        val reference = coveringReferenceFrame(coveringPatches, width, height)
        check(patches.any { it.matches(reference) }) { "The covering reference did not trigger the leak check" }
    }

    fun verifyReference(actual: ProjectionScene) {
        check(actual.display == covering.display && actual.basePatches() == covering.basePatches()) {
            "Covering-task base patches changed from the qualified reference"
        }
    }

    fun inspect(frame: RecordedProjectionFrame) {
        lastObservedSequence = frame.sequence
        if (offending != null) return
        val size = frame.outputInfo.finalImageSize
        val problem = if (size.widthPx != width || size.heightPx != height) {
            "App-window frame extent changed to $size"
        } else {
            patches.firstOrNull { it.matches(frame.rgba) }?.let { "Covering task leaked at ${it.label}" }
        }
        if (problem != null) offending = frame.copyPixels() to problem
    }

    /** Called after detaching the observer under the recorder lock. A detected leak takes priority over later failures. */
    fun verifyFrames(evidence: ProjectionEvidence, restoredSequence: Result<Long>) {
        offending?.let { (frame, problem) ->
            val failure = AssertionError("$problem in app-window frame ${frame.sequence}", restoredSequence.exceptionOrNull())
            try {
                evidence.failedFrame("covering-task-offending-frame", frame)
            } catch (diagnosticFailure: Exception) {
                failure.addSuppressed(diagnosticFailure)
            }
            throw failure
        }
        val restored = restoredSequence.getOrThrow()
        check(lastObservedSequence >= restored) {
            "Observer stopped at frame $lastObservedSequence before restored frame $restored"
        }
    }

    private fun ProjectionScene.basePatches(): List<ScenePatch> = patches.filterNot { it.isEpochMarker }

    private fun ProjectionScene.basePatchesInFrame(width: Int, height: Int): List<ScenePatch> {
        val source = PixelRect(0, 0, display.width, display.height)
        return basePatches().map { it.copy(rect = it.rect.inFrame(source, width, height)) }
    }

    private fun coveringReferenceFrame(patches: List<ScenePatch>, width: Int, height: Int): ByteArray {
        val rgba = ByteArray(width * height * 4)
        for (offset in 3 until rgba.size step 4) rgba[offset] = 0xFF.toByte()
        for ((rect, color) in patches) {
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
