package io.screenstream.mjpeg.ui.main

import android.content.Context
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.core.os.ConfigurationCompat
import io.screenstream.mjpeg.DEVICE_MODAL_CLOSE
import io.screenstream.mjpeg.R
import java.text.NumberFormat
import java.text.ParsePosition
import java.util.Locale

/** Reads native statistics by their localized labels; no controller or Engine state is supplied. */
internal class MjpegStatisticsUi(private val compose: ComposeTestRule, private val context: Context) {
    data class FrameTotals(val produced: Long, val encoded: Long)

    private val locale = ConfigurationCompat.getLocales(context.resources.configuration)[0] ?: Locale.getDefault()
    private val integerFormat = NumberFormat.getIntegerInstance(locale)
    private val numberFormat = NumberFormat.getNumberInstance(locale)
    private val frameRateLabel = context.getString(R.string.mjpeg_stats_frame_rate)
    private val numberMarker = "__current_number__"
    private val chartTemplate = context.getString(
        R.string.mjpeg_stats_chart_title,
        frameRateLabel,
        context.getString(R.string.mjpeg_stats_fps_value, numberMarker),
    )
    private val chartPrefix = chartTemplate.substringBefore(numberMarker)
    private val chartSuffix = chartTemplate.substringAfter(numberMarker)
    private val unavailable = context.getString(
        R.string.mjpeg_stats_chart_title, frameRateLabel, context.getString(R.string.mjpeg_pref_image_size_estimate_unavailable),
    )
    private val fpsChartMatcher = SemanticsMatcher("localized frame-rate chart title") { node ->
        node.singleText()?.let { it.startsWith(chartPrefix) || it.startsWith(unavailable) } == true
    }

    fun expand() {
        val title = context.getString(R.string.mjpeg_stats_title)
        scrollSectionsTo(hasText(title, substring = true))
        compose.onNodeWithText(title, substring = true).performClick()
    }

    // Read only the current metric. The recorded range can remain numeric after Stop.
    fun readCurrentFps(): Double? {
        scrollSectionsTo(fpsChartMatcher)
        val title = checkNotNull(compose.onNode(fpsChartMatcher).assertIsDisplayed().fetchSemanticsNode().singleText())
        if (title.startsWith(unavailable)) return null
        val position = ParsePosition(chartPrefix.length)
        val value = checkNotNull(numberFormat.parse(title, position)) { "No current numeric FPS in: $title" }.toDouble()
        check(title.substring(position.index).startsWith(chartSuffix)) { "Invalid current FPS unit in: $title" }
        check(value.isFinite() && value >= 0.0) { "Invalid current FPS in: $title" }
        // Only the current value is parsed; numeric recorded-history ranges cannot satisfy this oracle.
        return value
    }

    fun readFrameTotals(): FrameTotals {
        val title = context.getString(R.string.mjpeg_stats_engine_title)
        scrollSectionsTo(hasText(title))
        compose.onNodeWithText(title).assertIsDisplayed().performClick()
        val close = compose.onNodeWithTag(DEVICE_MODAL_CLOSE)
        return AutoCloseable { close.performClick() }.use {
            close.assertIsDisplayed()
            FrameTotals(
                produced = readCount(R.string.mjpeg_stats_produced),
                encoded = readCount(R.string.mjpeg_stats_encoded),
            )
        }
    }

    private fun readCount(labelResource: Int): Long {
        // StatisticsRow exposes one localized label/value pair via clearAndSetSemantics.
        val label = context.getString(labelResource)
        val template = context.getString(R.string.mjpeg_stats_chart_title, label, numberMarker)
        val prefix = template.substringBefore(numberMarker)
        val suffix = template.substringAfter(numberMarker)
        val row = SemanticsMatcher("count for $label") { node ->
            node.singleText()?.let { it.startsWith(prefix) && it.endsWith(suffix) } == true
        }
        val text = checkNotNull(
            compose.onNode(row and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed().fetchSemanticsNode().singleText()
        )
        val position = ParsePosition(prefix.length)
        val count = checkNotNull(integerFormat.parse(text, position)) { "Missing count in $text" }.toLong()
        check(position.index == text.length - suffix.length && count >= 0) { "Unexpected count in $text" }
        return count
    }

    private fun scrollSectionsTo(matcher: SemanticsMatcher) {
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(matcher)
    }

    private fun SemanticsNode.singleText(): String? = config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text
}
