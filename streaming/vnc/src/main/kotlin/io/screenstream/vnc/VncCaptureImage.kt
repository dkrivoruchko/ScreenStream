package io.screenstream.vnc

import io.screenstream.capture.OutputSize
import io.screenstream.capture.Rotation
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.SourceRegion
import io.screenstream.capture.vnc.FramebufferSize
import io.screenstream.vnc.settings.ImageSettings
import kotlin.math.floor

/** One transform drives capture, the ServerInit size estimate and the size editor. */
internal class VncCaptureImage(settings: ImageSettings) {
    val parameters: ScreenCaptureParameters = ScreenCaptureParameters(
        sourceRegion = settings.sourceRegion,
        crop = settings.effectiveCropInsets,
        outputSize = when (settings.outputSelection) {
            ImageSettings.OutputSelection.Scale -> OutputSize.ScaleFactor(settings.scalePercent / 100.0)
            ImageSettings.OutputSelection.TargetSize -> checkNotNull(settings.targetSize)
        },
        rotation = settings.rotation,
        mirror = settings.mirror,
        colorMode = settings.colorMode,
        frameRate = settings.frameRate,
    )

    /** Returns null if the settings do not fit this geometry or the result is unsupported. */
    fun estimateSize(width: Int, height: Int, output: OutputSize = parameters.outputSize): FramebufferSize? {
        if (width < 1 || height < 1 || (width < 2 && parameters.sourceRegion != SourceRegion.Full)) return null
        val selectedWidth = when (parameters.sourceRegion) {
            SourceRegion.Full -> width
            SourceRegion.LeftHalf -> width / 2
            SourceRegion.RightHalf -> width - width / 2
        }
        val crop = parameters.crop
        // Insets are validated individually. Their sum can overflow Int.
        val croppedWidth = selectedWidth.toLong() - crop.left - crop.right
        val croppedHeight = height.toLong() - crop.top - crop.bottom
        if (croppedWidth <= 0 || croppedHeight <= 0) return null

        val swapAxes = parameters.rotation == Rotation.Degrees90 || parameters.rotation == Rotation.Degrees270
        val orientedWidth = if (swapAxes) croppedHeight else croppedWidth
        val orientedHeight = if (swapAxes) croppedWidth else croppedHeight
        val size = when (output) {
            is OutputSize.ScaleFactor -> FramebufferSize(
                floor(orientedWidth * output.factor + 0.5).toInt().coerceAtLeast(1),
                floor(orientedHeight * output.factor + 0.5).toInt().coerceAtLeast(1),
            )

            is OutputSize.TargetSize -> when (output.contentMode) {
                OutputSize.ContentMode.Stretch -> FramebufferSize(output.widthPx, output.heightPx)
                OutputSize.ContentMode.AspectFit -> output.aspectFit(orientedWidth, orientedHeight)
            }
        }
        return size.takeIf { it.isSupported }
    }

    private fun OutputSize.TargetSize.aspectFit(orientedWidth: Long, orientedHeight: Long): FramebufferSize {
        // Match Engine's integer half-up rounding even when a floating-point scale loses a tie.
        val widthProduct = widthPx * orientedHeight
        val heightProduct = heightPx * orientedWidth
        return if (widthProduct <= heightProduct) {
            val fittedHeight = (widthProduct + orientedWidth / 2) / orientedWidth
            FramebufferSize(widthPx, fittedHeight.toInt().coerceIn(1, heightPx))
        } else {
            val fittedWidth = (heightProduct + orientedHeight / 2) / orientedHeight
            FramebufferSize(fittedWidth.toInt().coerceIn(1, widthPx), heightPx)
        }
    }
}
