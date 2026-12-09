package io.screenstream.capture.internal.capture

import io.screenstream.capture.ColorMode
import io.screenstream.capture.ImageRect
import io.screenstream.capture.Mirror
import io.screenstream.capture.Rotation
import io.screenstream.capture.sink.Rgba8888Layout

internal enum class CaptureTargetMode { Full, Downscaled, }

/**
 * One physical capture configuration. [sourceWidthPx] and [sourceHeightPx] define logical crop space.
 * [minimumTargetWidthPx] and [minimumTargetHeightPx] specify the required producer surface extent, while
 * [rgbaLayout] specifies the final readback range. On compatible reuse the virtual display uses the retained
 * target extent, which may be larger than the plan minimum. Actual producer-buffer dimensions are unmeasured.
 * [hasSameCaptureConfigurationAs] checks physical equivalence. Requests still correlate by exact plan instance.
 */
internal class CapturePlan(
    internal val appliedSourceRect: ImageRect,
    internal val rotation: Rotation,
    internal val mirror: Mirror,
    internal val colorMode: ColorMode,
    internal val sourceWidthPx: Int,
    internal val sourceHeightPx: Int,
    internal val densityDpi: Int,
    internal val targetMode: CaptureTargetMode,
    internal val minimumTargetWidthPx: Int,
    internal val minimumTargetHeightPx: Int,
    internal val rgbaLayout: Rgba8888Layout,
) {
    internal val outputWidthPx: Int
        get() = rgbaLayout.widthPx

    internal val outputHeightPx: Int
        get() = rgbaLayout.heightPx

    /** Physical compatibility only. The owner verifies graph health before reusing the target. */
    internal fun canReuseTarget(
        installedPlan: CapturePlan,
        retainedMode: CaptureTargetMode,
        retainedWidthPx: Int,
        retainedHeightPx: Int,
    ): Boolean {
        return !((sourceWidthPx != installedPlan.sourceWidthPx) || (sourceHeightPx != installedPlan.sourceHeightPx) ||
                (targetMode != retainedMode)) && when (targetMode) {
            CaptureTargetMode.Full -> true
            CaptureTargetMode.Downscaled -> (retainedWidthPx >= minimumTargetWidthPx) && (retainedHeightPx >= minimumTargetHeightPx) &&
                    isSourceRectAlignedToTarget(retainedWidthPx, retainedHeightPx)
        }
    }

    /** A larger retained target can place a cut between pixel boundaries even when the minimum aligns it. */
    private fun isSourceRectAlignedToTarget(targetWidthPx: Int, targetHeightPx: Int): Boolean =
        (appliedSourceRect.leftPx.toLong() * targetWidthPx % sourceWidthPx == 0L) &&
                (appliedSourceRect.rightPx.toLong() * targetWidthPx % sourceWidthPx == 0L) &&
                (appliedSourceRect.topPx.toLong() * targetHeightPx % sourceHeightPx == 0L) &&
                (appliedSourceRect.bottomPx.toLong() * targetHeightPx % sourceHeightPx == 0L)

    internal fun hasSameCaptureConfigurationAs(other: CapturePlan): Boolean =
        this === other || (appliedSourceRect == other.appliedSourceRect) &&
                (rotation == other.rotation) && (mirror == other.mirror) && (colorMode == other.colorMode) &&
                (sourceWidthPx == other.sourceWidthPx) && (sourceHeightPx == other.sourceHeightPx) &&
                (densityDpi == other.densityDpi) && (targetMode == other.targetMode) &&
                (minimumTargetWidthPx == other.minimumTargetWidthPx) && (minimumTargetHeightPx == other.minimumTargetHeightPx) &&
                rgbaLayout.hasSameDimensionsAs(other.rgbaLayout)

    init {
        require(sourceWidthPx > 0)
        require(sourceHeightPx > 0)
        require(densityDpi > 0)
        require(minimumTargetWidthPx > 0)
        require(minimumTargetHeightPx > 0)
    }
}
