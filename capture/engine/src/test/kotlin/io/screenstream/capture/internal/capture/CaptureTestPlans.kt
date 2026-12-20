package io.screenstream.capture.internal.capture

import io.screenstream.capture.ColorMode
import io.screenstream.capture.ImageRect
import io.screenstream.capture.Mirror
import io.screenstream.capture.Rotation
import io.screenstream.capture.sink.Rgba8888Layout

internal fun capturePlan(
    sourceWidthPx: Int,
    sourceHeightPx: Int,
    targetMode: CaptureTargetMode = CaptureTargetMode.Full,
    targetWidthPx: Int = sourceWidthPx,
    targetHeightPx: Int = sourceHeightPx,
    rotation: Rotation = Rotation.Degrees0,
    densityDpi: Int = 320,
    outputWidthPx: Int = targetWidthPx,
    outputHeightPx: Int = targetHeightPx,
    appliedSourceRect: ImageRect = ImageRect.create(0, 0, sourceWidthPx, sourceHeightPx),
): CapturePlan = CapturePlan(
    appliedSourceRect = appliedSourceRect,
    rotation = rotation,
    mirror = Mirror.None,
    colorMode = ColorMode.Color,
    sourceWidthPx = sourceWidthPx,
    sourceHeightPx = sourceHeightPx,
    densityDpi = densityDpi,
    targetMode = targetMode,
    minimumTargetWidthPx = targetWidthPx,
    minimumTargetHeightPx = targetHeightPx,
    rgbaLayout = Rgba8888Layout.create(widthPx = outputWidthPx, heightPx = outputHeightPx),
)
