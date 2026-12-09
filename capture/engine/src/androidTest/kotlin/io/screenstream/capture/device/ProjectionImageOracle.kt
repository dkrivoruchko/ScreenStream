package io.screenstream.capture.device

import android.graphics.Bitmap
import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.ColorMode
import io.screenstream.capture.Mirror
import io.screenstream.capture.OutputSize
import io.screenstream.capture.Rotation
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.SourceRegion
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Computes expected source and output geometry from public parameters and the measured scene independently of Engine geometry.
 */
internal class ProjectionExpectation(
    val scene: ProjectionScene,
    val parameters: ScreenCaptureParameters,
) {
    val sourceRect: PixelRect
    val outputWidthPx: Int
    val outputHeightPx: Int

    init {
        check(
            (parameters.rotation == Rotation.Degrees0) &&
                    (parameters.mirror == Mirror.None) &&
                    (parameters.colorMode == ColorMode.Color),
        )
        val left = when (parameters.sourceRegion) {
            SourceRegion.Full, SourceRegion.LeftHalf -> 0
            SourceRegion.RightHalf -> scene.display.width / 2
        }
        val right = when (parameters.sourceRegion) {
            SourceRegion.Full, SourceRegion.RightHalf -> scene.display.width
            SourceRegion.LeftHalf -> scene.display.width / 2
        }
        sourceRect = PixelRect(
            left + parameters.crop.left, parameters.crop.top,
            right - parameters.crop.right, scene.display.height - parameters.crop.bottom,
        )
        check(sourceRect.width > 0 && sourceRect.height > 0)
        when (val size = parameters.outputSize) {
            is OutputSize.ScaleFactor -> {
                outputWidthPx = max(1, floor(sourceRect.width * size.factor + 0.5).toInt())
                outputHeightPx = max(1, floor(sourceRect.height * size.factor + 0.5).toInt())
            }

            is OutputSize.TargetSize -> {
                check(size.contentMode == OutputSize.ContentMode.Stretch)
                outputWidthPx = size.widthPx
                outputHeightPx = size.heightPx
            }
        }
    }

    fun matches(info: CaptureOutputInfo): Boolean = info.parameters == parameters &&
            info.captureGeometry.widthPx == scene.display.width && info.captureGeometry.heightPx == scene.display.height &&
            info.captureGeometry.densityDpi == scene.display.density &&
            info.appliedSourceRect.leftPx == sourceRect.left && info.appliedSourceRect.topPx == sourceRect.top &&
            info.appliedSourceRect.rightPx == sourceRect.right && info.appliedSourceRect.bottomPx == sourceRect.bottom &&
            info.finalImageSize.widthPx == outputWidthPx && info.finalImageSize.heightPx == outputHeightPx

    fun matches(frame: OwnedProjectionFrame): Boolean = matches(frame.outputInfo)

    override fun toString(): String =
        "source=$sourceRect output=${outputWidthPx}x$outputHeightPx display=${scene.display} parameters=$parameters"
}

internal data class ProjectionImageVerdict(val errors: List<String>, val measurements: String) {
    val passed: Boolean get() = errors.isEmpty()
}

internal object ProjectionImageOracle {
    private const val PATCH_GUARD_PX = 4
    private const val MIN_PATCH_INTERIOR_PX = 8

    /** Predicts guarded coverage from the full-window scene at the saved density and rotation. */
    fun predictedResizeCoverageFailure(
        scene: ProjectionScene,
        resized: ProjectionDisplay,
        parameters: ScreenCaptureParameters,
    ): String? {
        val insets = scene.insets.removeSurrounding("[", "]").split(",").map { it.trim().toIntOrNull() }
        if (insets.size != 4 || insets.any { it == null || it < 0 }) {
            return "Cannot read measured scene insets ${scene.insets}"
        }
        val (left, top, right, bottom) = insets.filterNotNull()
        val marginX = resized.width / 20
        val marginY = resized.height / 20
        val panel = PixelRect(
            left + marginX, top + marginY,
            resized.width - right - marginX, resized.height - bottom - marginY,
        )
        if (panel.width <= 0 || panel.height <= 0) return "No predicted scene panel after insets and margins: $panel"

        // Mirror ProjectionSceneView's tile layout. The prediction uses geometry only.
        val patches = buildList {
            for (row in 0 until 3) {
                for (column in 0 until 4) {
                    val tile = PixelRect(
                        panel.left + panel.width * column / 4, panel.top + panel.height * row / 3,
                        panel.left + panel.width * (column + 1) / 4, panel.top + panel.height * (row + 1) / 3,
                    )
                    val patchLeft = tile.left + tile.width / 4
                    val patchRight = tile.right - tile.width / 4
                    val base = PixelRect(patchLeft, tile.top + tile.height / 8, patchRight, tile.top + tile.height * 3 / 8)
                    val marker = PixelRect(patchLeft, tile.top + tile.height * 5 / 8, patchRight, tile.top + tile.height * 7 / 8)
                    add(ScenePatch("base-r$row-c$column", base, color = 0, epoch = false))
                    add(ScenePatch("epoch-r$row-c$column", marker, color = 0, epoch = true))
                }
            }
        }
        val tooSmall = patches.firstOrNull { interior(it.rect) == null }
        if (tooSmall != null) return "Predicted native patch too small: ${tooSmall.label} ${tooSmall.rect}"

        val expected = ProjectionExpectation(
            scene.copy(display = resized, view = PixelRect(0, 0, resized.width, resized.height), patches = patches),
            parameters,
        )
        val coverage = guardedCoverage(guardedOutputPatches(expected))
        return if (coverage.sufficient) null else "Insufficient predicted guarded RGBA coverage: $coverage"
    }

    /** Qualifies the displayed source scene from its screenshot before comparing submitted pixels. */
    fun qualifySourceScreenshot(bitmap: Bitmap, scene: ProjectionScene): ProjectionImageVerdict {
        val errors = ArrayList<String>()
        if (bitmap.width != scene.display.width || bitmap.height != scene.display.height) {
            errors += "Native screenshot ${bitmap.width}x${bitmap.height} differs from measured display ${scene.display}"
            return ProjectionImageVerdict(errors, "Native coordinate system is unqualified")
        }
        val measurements = StringBuilder()
        for ((label, patchRect, color) in scene.patches) {
            val rect = interior(patchRect)
            if (rect == null) {
                errors += "Native patch too small: $label $patchRect"
                continue
            }
            sample(rect, color, 2.0, 6.0, label, errors, measurements) { y, row ->
                bitmap.getPixels(row, 0, row.size, rect.left, y, row.size, 1)
            }
        }
        return ProjectionImageVerdict(errors, measurements.toString())
    }

    /** Checks the packed RGBA layout, opaque alpha and guarded source patches in the transformed image. */
    fun inspectRgba(frame: OwnedProjectionFrame, expected: ProjectionExpectation): ProjectionImageVerdict {
        val errors = ArrayList<String>()
        val (width, height) = frame.outputInfo.finalImageSize.let { it.widthPx to it.heightPx }
        if (!expected.matches(frame) || frame.rgba.size.toLong() != width.toLong() * height * 4) {
            errors += "Unexpected RGBA payload: ${width}x$height, bytes=${frame.rgba.size}, output=${frame.outputInfo}"
            return ProjectionImageVerdict(errors, "Geometry or layout failure: $expected")
        }
        val firstNonopaque = (3 until frame.rgba.size step 4).firstOrNull { frame.rgba[it] != 0xFF.toByte() }
        if (firstNonopaque != null) errors += "Nonopaque alpha at pixel ${firstNonopaque / 4}"
        val measurements = StringBuilder()
        val retainedGrayMeans = ArrayList<Pair<Int, Double>>()
        val patches = guardedOutputPatches(expected)
        for ((label, rect, color, epoch) in patches) {
            val means = sample(rect, color, 24.0, 36.0, label, errors, measurements) { y, row ->
                var index = (y * width + rect.left) * 4
                for (x in row.indices) {
                    row[x] = pixel(frame.rgba, index)
                    index += 4
                }
            }
            val red = color shr 16 and 255
            if (!epoch && red == (color shr 8 and 255) && red == (color and 255)) {
                retainedGrayMeans += red to means.average()
            }
        }
        val coverage = guardedCoverage(patches)
        if (!coverage.sufficient) errors += "Insufficient guarded coverage: $coverage"
        for ((lower, upper) in retainedGrayMeans.sortedBy { it.first }.zipWithNext()) {
            if (upper.second - lower.second < 32.0) {
                errors += "Retained neutral levels $lower -> $upper have separation below32"
            }
        }
        measurements.appendLine("coverage: $coverage")
        return ProjectionImageVerdict(errors, measurements.toString())
    }

    private fun guardedOutputPatches(expected: ProjectionExpectation): List<ScenePatch> =
        expected.scene.patches.mapNotNull { patch ->
            val patchRect = patch.rect
            val clipped = PixelRect(
                max(patchRect.left, expected.sourceRect.left), max(patchRect.top, expected.sourceRect.top),
                min(patchRect.right, expected.sourceRect.right), min(patchRect.bottom, expected.sourceRect.bottom)
            )
            if (clipped.width <= 0 || clipped.height <= 0) return@mapNotNull null
            val mapped = PixelRect(
                ceil((clipped.left - expected.sourceRect.left).toDouble() * expected.outputWidthPx / expected.sourceRect.width).toInt(),
                ceil((clipped.top - expected.sourceRect.top).toDouble() * expected.outputHeightPx / expected.sourceRect.height).toInt(),
                floor((clipped.right - expected.sourceRect.left).toDouble() * expected.outputWidthPx / expected.sourceRect.width).toInt(),
                floor((clipped.bottom - expected.sourceRect.top).toDouble() * expected.outputHeightPx / expected.sourceRect.height).toInt(),
            )
            interior(mapped)?.let { patch.copy(rect = it) }
        }

    private fun guardedCoverage(patches: List<ScenePatch>): GuardedCoverage {
        var basePatchCount = 0
        var epochMarkerCount = 0
        val rows = HashSet<String>()
        val columns = HashSet<String>()
        for (patch in patches) {
            val label = patch.label
            val epoch = patch.epoch
            if (epoch) epochMarkerCount++ else basePatchCount++
            rows += label.substringAfter("-r").substringBefore("-c")
            columns += label.substringAfter("-c")
        }
        return GuardedCoverage(basePatchCount, epochMarkerCount, rows, columns)
    }

    private data class GuardedCoverage(val bases: Int, val epochs: Int, val rows: Set<String>, val columns: Set<String>) {
        // Even restricted-source stages must check distributed retained content and scene identity.
        val sufficient: Boolean get() = bases >= 4 && epochs >= 4 && rows.size >= 2 && columns.size >= 2

        override fun toString(): String = "bases=$bases epochs=$epochs rows=$rows columns=$columns"
    }

    /** Reads top-down packed RGBA into an Android ARGB color value. */
    fun pixel(bytes: ByteArray, index: Int): Int =
        ((bytes[index + 3].toInt() and 255) shl 24) or
                ((bytes[index].toInt() and 255) shl 16) or
                ((bytes[index + 1].toInt() and 255) shl 8) or (bytes[index + 2].toInt() and 255)

    private fun interior(rect: PixelRect): PixelRect? {
        val result = PixelRect(rect.left + PATCH_GUARD_PX, rect.top + PATCH_GUARD_PX, rect.right - PATCH_GUARD_PX, rect.bottom - PATCH_GUARD_PX)
        return result.takeIf { it.width >= MIN_PATCH_INTERIOR_PX && it.height >= MIN_PATCH_INTERIOR_PX }
    }

    private fun sample(
        rect: PixelRect,
        color: Int,
        patchMaeLimit: Double,
        rowMaeLimit: Double,
        label: String,
        errors: MutableList<String>,
        measurements: StringBuilder,
        readRow: (y: Int, pixels: IntArray) -> Unit,
    ): List<Double> {
        check(rect.left >= 0 && rect.top >= 0)
        val expected = intArrayOf(color shr 16 and 255, color shr 8 and 255, color and 255)
        val totalErrors = LongArray(3)
        val sums = LongArray(3)
        val pixels = IntArray(rect.width)
        val rowErrors = LongArray(3)
        var badRows = 0
        var badAlpha = false
        for (y in rect.top until rect.bottom) {
            readRow(y, pixels)
            rowErrors.fill(0)
            for (pixel in pixels) {
                if (pixel ushr 24 != 255) badAlpha = true
                for (channel in 0..2) {
                    val actual = pixel ushr (16 - channel * 8) and 255
                    val error = abs(actual - expected[channel]).toLong()
                    rowErrors[channel] += error
                    totalErrors[channel] += error
                    sums[channel] += actual
                }
            }
            if (rowErrors.any { it.toDouble() / rect.width > rowMaeLimit }) badRows++
        }
        val count = rect.width.toLong() * rect.height
        val mae = totalErrors.map { it.toDouble() / count }
        val means = sums.map { it.toDouble() / count }
        if (mae.any { it > patchMaeLimit }) errors += "$label interior MAE=$mae exceeds $patchMaeLimit"
        if (badRows > 0) errors += "$label $badRows interior rows exceed MAE $rowMaeLimit"
        if (badAlpha) errors += "$label nonopaque pixels"
        if (expected[0] == expected[1] && expected[1] == expected[2] && means.max() - means.min() > 8.0) {
            errors += "$label neutral channel spread=$means exceeds 8"
        }
        measurements.appendLine("$label rect=$rect expected=${Integer.toHexString(color)} mae=$mae means=$means badRows=$badRows")
        return means
    }
}
