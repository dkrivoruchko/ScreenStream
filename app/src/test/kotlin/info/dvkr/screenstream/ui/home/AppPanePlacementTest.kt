package info.dvkr.screenstream.ui.home

import androidx.compose.material3.adaptive.HingeInfo
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import org.junit.Test
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class AppPanePlacementTest {
    private val density = Density(2.625f)

    @Test
    fun firstEligibleHingeUsesViewportCoordinatesAndExcludesTheOccludedStrip() {
        val hinges = listOf(
            HingeInfo(Rect(700f, 0f, 700f, 1400f), isFlat = true, isVertical = true, isSeparating = false, isOccluding = false),
            HingeInfo(Rect(0f, 40f, 3240f, 40f), isFlat = false, isVertical = false, isSeparating = true, isOccluding = false),
            HingeInfo(Rect(840f, 0f, 880f, 1400f), isFlat = true, isVertical = true, isSeparating = true, isOccluding = true),
            HingeInfo(Rect(0f, 700f, 3240f, 700f), isFlat = false, isVertical = false, isSeparating = true, isOccluding = false),
        )
        val placement = Density(2f).calculateAppPanePlacement(
            viewportSizePx = IntSize(3200, 1300),
            viewportOriginPx = Offset(40f, 80f),
            hinges = hinges,
            allowWidthBasedSplit = true,
        )

        assertEquals(
            AppPanePlacement(
                primaryBounds = DpRect(0.dp, 0.dp, 400.dp, 650.dp),
                secondaryBounds = DpRect(420.dp, 0.dp, 1600.dp, 650.dp),
                usesHingeBounds = true,
            ),
            placement,
        )
    }

    @Test
    fun secondaryPaneNeedsAtLeast280DpToTheRightOfTheFold() {
        val foldLeftPx = 875
        val fold = HingeInfo(
            Rect(foldLeftPx.toFloat(), 0f, foldLeftPx.toFloat(), 1800f),
            isFlat = false,
            isVertical = true,
            isSeparating = true,
            isOccluding = false,
        )

        fun placementAtWidth(viewportWidthPx: Int) = density.calculateAppPanePlacement(
            viewportSizePx = IntSize(viewportWidthPx, 1800),
            viewportOriginPx = Offset.Zero,
            hinges = listOf(fold),
            allowWidthBasedSplit = false,
        )

        // At this density 280 dp occupies exactly 735 px.
        val minimumViewportWidthPx = foldLeftPx + 735
        val belowMinimum = placementAtWidth(minimumViewportWidthPx - 1)
        assertNull(belowMinimum.secondaryBounds)
        assertEquals(foldLeftPx, with(density) { belowMinimum.primaryBounds.right.roundToPx() })
        assertTrue(belowMinimum.usesHingeBounds)

        val atMinimum = placementAtWidth(minimumViewportWidthPx)
        assertEquals(foldLeftPx, with(density) { assertNotNull(atMinimum.secondaryBounds).left.roundToPx() })
        assertNotNull(atMinimum.dividerBounds)

        assertNotNull(placementAtWidth(minimumViewportWidthPx + 1).secondaryBounds)
    }

    @Test
    fun lowerPaneNeedsAtLeast120DpBelowTheFoldEvenInAWideWindow() {
        val foldTopPx = 1085
        val fold = HingeInfo(
            Rect(0f, foldTopPx.toFloat(), 2400f, foldTopPx.toFloat()),
            isFlat = false,
            isVertical = false,
            isSeparating = true,
            isOccluding = false,
        )

        fun placementAtHeight(viewportHeightPx: Int) = density.calculateAppPanePlacement(
            viewportSizePx = IntSize(2400, viewportHeightPx),
            viewportOriginPx = Offset.Zero,
            hinges = listOf(fold),
            allowWidthBasedSplit = true,
        )

        // At this density 120 dp occupies exactly 315 px.
        val minimumViewportHeightPx = foldTopPx + 315
        val belowMinimum = placementAtHeight(minimumViewportHeightPx - 1)
        assertNull(belowMinimum.lowerBounds)
        assertNull(belowMinimum.secondaryBounds)
        assertEquals(foldTopPx, with(density) { belowMinimum.primaryBounds.bottom.roundToPx() })

        val atMinimum = placementAtHeight(minimumViewportHeightPx)
        assertEquals(foldTopPx, with(density) { assertNotNull(atMinimum.lowerBounds).top.roundToPx() })
        assertNull(atMinimum.secondaryBounds)

        assertNotNull(placementAtHeight(minimumViewportHeightPx + 1).lowerBounds)
    }

    @Test
    fun widthBasedSplitFillsUpTo1440DpAndStaysCentered() = with(density) {
        fun assertSplit(viewportWidth: Dp, expectedSplitWidth: Dp) {
            val placement = calculateAppPanePlacement(
                viewportSizePx = IntSize(viewportWidth.roundToPx(), 800.dp.roundToPx()),
                viewportOriginPx = Offset.Zero,
                hinges = emptyList(),
                allowWidthBasedSplit = true,
            )
            val primaryBounds = placement.primaryBounds
            val secondaryBounds = assertNotNull(placement.secondaryBounds)
            val dividerBounds = assertNotNull(placement.dividerBounds)
            assertEquals(expectedSplitWidth, secondaryBounds.right - primaryBounds.left)
            assertEquals(primaryBounds.left, viewportWidth - secondaryBounds.right)
            assertEquals(primaryBounds.right, dividerBounds.left)
            assertEquals(secondaryBounds.left, dividerBounds.right)
            assertTrue(abs(primaryBounds.width.roundToPx() - secondaryBounds.width.roundToPx()) <= 1)
        }

        assertSplit(viewportWidth = 1280.dp, expectedSplitWidth = 1280.dp)
        assertSplit(viewportWidth = 1920.dp, expectedSplitWidth = 1440.dp)
    }
}
