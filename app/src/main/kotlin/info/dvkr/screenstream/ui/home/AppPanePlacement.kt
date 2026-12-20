package info.dvkr.screenstream.ui.home

import androidx.compose.material3.DividerDefaults
import androidx.compose.material3.adaptive.HingeInfo
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

internal data class AppPanePlacement(
    val primaryBounds: DpRect,
    val lowerBounds: DpRect? = null,
    val secondaryBounds: DpRect? = null,
    val dividerBounds: DpRect? = null,
    val usesHingeBounds: Boolean = false,
)

internal fun Density.calculateAppPanePlacement(
    viewportSizePx: IntSize,
    viewportOriginPx: Offset,
    hinges: List<HingeInfo>,
    allowWidthBasedSplit: Boolean,
): AppPanePlacement {
    val viewportBounds = DpRect(0.dp, 0.dp, viewportSizePx.width.toDp(), viewportSizePx.height.toDp())
    // When the system reports several folds, lay out around the first eligible one.
    for (hinge in hinges) {
        if (!hinge.isSeparating && !hinge.isOccluding) continue

        val hingeBoundsPx = hinge.bounds.translate(-viewportOriginPx)
        val viewportLengthPx = if (hinge.isVertical) viewportSizePx.width else viewportSizePx.height
        val firstHingeEdgePx = if (hinge.isVertical) hingeBoundsPx.left else hingeBoundsPx.top
        val secondHingeEdgePx = if (hinge.isVertical) hingeBoundsPx.right else hingeBoundsPx.bottom
        // Subtract in pixels so rounding two dp coordinates cannot reject an exact minimum size.
        val secondPaneSizePx = viewportLengthPx - secondHingeEdgePx
        // A partly cropped hinge can still leave a usable pane on one side.
        val largestPaneSizePx = maxOf(firstHingeEdgePx, secondPaneSizePx)
        if (largestPaneSizePx <= 0f || largestPaneSizePx >= viewportLengthPx) continue

        val minimumPaneSize = if (hinge.isVertical) 280.dp else 120.dp
        val firstHingeEdge = firstHingeEdgePx.toDp()
        val secondHingeEdge = secondHingeEdgePx.toDp()
        val firstPaneBounds = if (hinge.isVertical) viewportBounds.copy(right = firstHingeEdge) else viewportBounds.copy(bottom = firstHingeEdge)
        val secondPaneBounds = if (hinge.isVertical) viewportBounds.copy(left = secondHingeEdge) else viewportBounds.copy(top = secondHingeEdge)
        if (minOf(firstHingeEdgePx, secondPaneSizePx).toDp() < minimumPaneSize) {
            return AppPanePlacement(
                primaryBounds = if (firstHingeEdgePx >= secondPaneSizePx) firstPaneBounds else secondPaneBounds,
                usesHingeBounds = true,
            )
        }

        return if (hinge.isVertical) {
            AppPanePlacement(
                primaryBounds = firstPaneBounds,
                secondaryBounds = secondPaneBounds,
                dividerBounds =
                    if (hinge.isOccluding) null else secondPaneBounds.copy(right = secondPaneBounds.left + DividerDefaults.Thickness),
                usesHingeBounds = true,
            )
        } else {
            AppPanePlacement(primaryBounds = firstPaneBounds, lowerBounds = secondPaneBounds, usesHingeBounds = true)
        }
    }

    if (!allowWidthBasedSplit) return AppPanePlacement(primaryBounds = viewportBounds)

    val splitWidthPx = viewportSizePx.width.coerceAtMost(1440.dp.roundToPx())
    val splitLeftPx = (viewportSizePx.width - splitWidthPx) / 2
    val dividerWidthPx = DividerDefaults.Thickness.roundToPx().coerceAtMost(splitWidthPx)
    // Match the equal-weight Row: the settings pane gets the extra pixel on odd splits.
    val dividerLeftPx = splitLeftPx + (splitWidthPx - dividerWidthPx) / 2
    val dividerLeft = dividerLeftPx.toDp()
    val dividerRight = (dividerLeftPx + dividerWidthPx).toDp()
    return AppPanePlacement(
        primaryBounds = viewportBounds.copy(left = splitLeftPx.toDp(), right = dividerLeft),
        secondaryBounds = viewportBounds.copy(left = dividerRight, right = (splitLeftPx + splitWidthPx).toDp()),
        dividerBounds = viewportBounds.copy(left = dividerLeft, right = dividerRight),
    )
}
