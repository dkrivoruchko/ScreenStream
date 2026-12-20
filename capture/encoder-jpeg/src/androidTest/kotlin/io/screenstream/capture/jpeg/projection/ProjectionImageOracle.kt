package io.screenstream.capture.jpeg.projection

import android.graphics.Bitmap
import android.graphics.BitmapFactory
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

internal class OwnedProjectionFrame(
    val runId: String,
    val jpeg: ByteArray,
    val sequence: Long,
    val readGrantTimeNs: Long,
    val outputInfo: CaptureOutputInfo,
    val quality: Int,
)

/**
 * Computes expected source and output geometry from public parameters and the measured scene independently of Engine geometry.
 */
internal class ProjectionExpectation(
    val scene: ProjectionScene,
    val parameters: ScreenCaptureParameters,
    val quality: Int,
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

    val coverage = ProjectionImageOracle.qualifyOutput(this)

    fun matches(info: CaptureOutputInfo): Boolean = info.parameters == parameters &&
            info.captureGeometry.widthPx == scene.display.width && info.captureGeometry.heightPx == scene.display.height &&
            info.captureGeometry.densityDpi == scene.display.density &&
            info.appliedSourceRect.leftPx == sourceRect.left && info.appliedSourceRect.topPx == sourceRect.top &&
            info.appliedSourceRect.rightPx == sourceRect.right && info.appliedSourceRect.bottomPx == sourceRect.bottom &&
            info.finalImageSize.widthPx == outputWidthPx && info.finalImageSize.heightPx == outputHeightPx

    fun matches(frame: OwnedProjectionFrame): Boolean = frame.quality == quality && matches(frame.outputInfo)

    override fun toString(): String =
        "quality=$quality source=$sourceRect output=${outputWidthPx}x$outputHeightPx display=${scene.display} parameters=$parameters"
}

internal class GuardedCoverage(val patches: List<ScenePatch>, val summary: String)

internal data class ProjectionImageVerdict(val errors: List<String>, val measurements: String) {
    val passed: Boolean get() = errors.isEmpty()
}

internal object ProjectionImageOracle {
    private const val PATCH_GUARD_PX = 4
    private const val MIN_PATCH_INTERIOR_PX = 8

    /** Qualifies the displayed source scene from its screenshot before comparing JPEG content. */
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
            sample(bitmap, rect, color, 2.0, 6.0, label, errors, measurements)
        }
        return ProjectionImageVerdict(errors, measurements.toString())
    }

    /** The scene must support a verdict before any decoded pixels are judged. */
    fun qualifyOutput(expected: ProjectionExpectation): GuardedCoverage {
        val source = expected.sourceRect
        val retained = ArrayList<ScenePatch>()
        val rows = HashSet<String>()
        val columns = HashSet<String>()
        for (patch in expected.scene.patches) {
            val (label, patchRect) = patch
            val clipped = PixelRect(
                max(patchRect.left, source.left), max(patchRect.top, source.top),
                min(patchRect.right, source.right), min(patchRect.bottom, source.bottom)
            )
            if (clipped.width <= 0 || clipped.height <= 0) continue
            val mapped = PixelRect(
                ceil((clipped.left - source.left).toDouble() * expected.outputWidthPx / source.width).toInt(),
                ceil((clipped.top - source.top).toDouble() * expected.outputHeightPx / source.height).toInt(),
                floor((clipped.right - source.left).toDouble() * expected.outputWidthPx / source.width).toInt(),
                floor((clipped.bottom - source.top).toDouble() * expected.outputHeightPx / source.height).toInt(),
            )
            val rect = interior(mapped) ?: continue
            rows += label.substringAfter("-r").substringBefore("-c")
            columns += label.substringAfter("-c")
            retained += patch.copy(rect = rect)
        }
        val markers = retained.count { it.epoch }
        val bases = retained.size - markers
        val summary = "bases=$bases epochs=$markers rows=$rows columns=$columns"
        check(bases >= 4 && markers >= 4 && rows.size >= 2 && columns.size >= 2) {
            "Unqualified output geometry: insufficient guarded coverage $summary for $expected"
        }
        return GuardedCoverage(retained, summary)
    }

    /** Checks decoded JPEG geometry and the guarded scene patches that remain after source restriction and cropping. */
    fun inspectJpeg(frame: OwnedProjectionFrame, expected: ProjectionExpectation): ProjectionImageVerdict {
        val errors = ArrayList<String>()
        val options = BitmapFactory.Options()
        val bitmap = BitmapFactory.decodeByteArray(frame.jpeg, 0, frame.jpeg.size, options)
            ?: return ProjectionImageVerdict(listOf("BitmapFactory rejected JPEG"), "bytes=${frame.jpeg.size}")
        try {
            if (options.outMimeType != "image/jpeg") errors += "Decoded MIME=${options.outMimeType}"
            if (bitmap.width != expected.outputWidthPx || bitmap.height != expected.outputHeightPx) {
                errors += "Decoded ${bitmap.width}x${bitmap.height}; expected ${expected.outputWidthPx}x${expected.outputHeightPx}"
                return ProjectionImageVerdict(errors, "Geometry failure")
            }
            if (bitmap.hasAlpha()) errors += "JPEG decoder reported alpha-bearing output"
            val measurements = StringBuilder()
            val retainedGrayMeans = ArrayList<Pair<Int, Double>>()
            for ((label, rect, color, isEpochMarker) in expected.coverage.patches) {
                val means = sample(bitmap, rect, color, 24.0, 36.0, label, errors, measurements)
                val red = color shr 16 and 255
                if (!isEpochMarker && red == (color shr 8 and 255) && red == (color and 255)) {
                    retainedGrayMeans += red to means.average()
                }
            }
            for ((lower, upper) in retainedGrayMeans.sortedBy { it.first }.zipWithNext()) {
                if (upper.second - lower.second < 32.0) {
                    errors += "Retained neutral levels $lower -> $upper have separation below32"
                }
            }
            measurements.appendLine("coverage: ${expected.coverage.summary}")
            return ProjectionImageVerdict(errors, measurements.toString())
        } finally {
            bitmap.recycle()
        }
    }

    private fun interior(rect: PixelRect): PixelRect? {
        val result = PixelRect(rect.left + PATCH_GUARD_PX, rect.top + PATCH_GUARD_PX, rect.right - PATCH_GUARD_PX, rect.bottom - PATCH_GUARD_PX)
        return result.takeIf { it.width >= MIN_PATCH_INTERIOR_PX && it.height >= MIN_PATCH_INTERIOR_PX }
    }

    private fun sample(
        bitmap: Bitmap,
        rect: PixelRect,
        color: Int,
        patchMaeLimit: Double,
        rowMaeLimit: Double,
        label: String,
        errors: MutableList<String>,
        measurements: StringBuilder,
    ): List<Double> {
        check(rect.left >= 0 && rect.top >= 0 && rect.right <= bitmap.width && rect.bottom <= bitmap.height)
        val expected = intArrayOf(color shr 16 and 255, color shr 8 and 255, color and 255)
        val totalErrors = LongArray(3)
        val sums = LongArray(3)
        val pixels = IntArray(rect.width)
        val rowErrors = LongArray(3)
        var badRows = 0
        var badAlpha = false
        for (y in rect.top until rect.bottom) {
            bitmap.getPixels(pixels, 0, rect.width, rect.left, y, rect.width, 1)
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
