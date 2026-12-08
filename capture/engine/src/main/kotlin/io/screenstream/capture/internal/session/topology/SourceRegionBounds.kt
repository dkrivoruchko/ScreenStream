package io.screenstream.capture.internal.session.topology

import io.screenstream.capture.SourceRegion

/**
 * Horizontal source interval in pixels before applying crop insets. Left is inclusive and right is exclusive.
 * The right half owns the spare column when the source width is odd. A half selection requires at least two columns.
 */
internal class SourceRegionBounds private constructor(
    internal val leftPx: Int,
    internal val rightPx: Int,
) {
    internal val widthPx: Int
        get() = rightPx - leftPx

    internal companion object {
        internal const val MIN_SOURCE_WIDTH_FOR_HALF_REGION_PX: Int = 2

        internal fun resolve(sourceRegion: SourceRegion, sourceWidthPx: Int): SourceRegionBounds? {
            if (sourceWidthPx <= 0) return null
            if ((sourceRegion != SourceRegion.Full) && (sourceWidthPx < MIN_SOURCE_WIDTH_FOR_HALF_REGION_PX)) return null

            val midpointPx = sourceWidthPx / 2
            return when (sourceRegion) {
                SourceRegion.Full -> SourceRegionBounds(leftPx = 0, rightPx = sourceWidthPx)
                SourceRegion.LeftHalf -> SourceRegionBounds(leftPx = 0, rightPx = midpointPx)
                SourceRegion.RightHalf -> SourceRegionBounds(leftPx = midpointPx, rightPx = sourceWidthPx)
            }
        }
    }
}
