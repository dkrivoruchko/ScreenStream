package io.screenstream.mjpeg.ui.main

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.screenstream.core.module.StreamingModule
import io.screenstream.mjpeg.MjpegStreamingModule
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.http.HttpDelivery
import io.screenstream.mjpeg.ui.MjpegTestTheme
import io.screenstream.mjpeg.ui.UiController
import io.screenstream.mjpeg.ui.UiController.HistoryPoint
import io.screenstream.mjpeg.ui.UiController.Statistics
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.uuid.Uuid

internal fun clientInfo(index: Int, active: Boolean) = HttpDelivery.ClientInfo(
    id = index.toLong(),
    ip = "192.168.1.$index",
    remotePort = 8000 + index,
    serverId = Uuid.parse("00000000-0000-0000-0000-000000000001"),
    format = HttpDelivery.MediaFormat.Mjpeg,
    isSlow = false,
    completedJpegBytes = 0,
    state = if (active) HttpDelivery.ClientInfo.State.Active else HttpDelivery.ClientInfo.State.Disconnected,
)

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class StreamStatisticsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val state = mutableStateOf(UiController.State(StreamingModule.InstanceId(MjpegStreamingModule().id), UiController.Action.Start(enabled = false)))

    @Test
    fun collapsedSummaryCountsOnlyActiveConnectionsAndExpandsOnClick() {
        showStatistics(expanded = false)
        val header = compose.onNode(hasText(text(R.string.mjpeg_stats_title)) and hasClickAction())
        header.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text(R.string.mjpeg_collapsed)))
        header.assert(hasText(text(R.string.mjpeg_stats_connected_clients_count, "0"), substring = true))

        update(Statistics(clients = listOf(clientInfo(1, active = false), clientInfo(2, active = true))))
        header.assert(hasText(text(R.string.mjpeg_stats_connected_clients_count, "1"), substring = true)).performClick()
        header.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text(R.string.mjpeg_expanded)))
        compose.onNodeWithText(text(R.string.mjpeg_stats_outgoing_traffic), substring = true).assertExists()
    }

    @Test
    fun trafficDistinguishesMissingMeasurementsFromCurrentAndHistoricalZero() {
        val missing = Statistics(
            currentFps = 18.0,
            history = listOf(HistoryPoint(1000, 12.0, null), HistoryPoint(2000, 18.0, null)),
        )
        val label = text(R.string.mjpeg_stats_outgoing_traffic)
        val unavailable = text(R.string.mjpeg_stats_chart_title, label, text(R.string.mjpeg_pref_image_size_estimate_unavailable))
        val zero = text(R.string.mjpeg_stats_mbps_value, "0")
        val measured = text(R.string.mjpeg_stats_chart_title, label, zero)
        val fps = text(R.string.mjpeg_stats_fps_value, "18")
        val fpsTitle = text(R.string.mjpeg_stats_chart_title, text(R.string.mjpeg_stats_frame_rate), fps)
        val fpsRange = text(R.string.mjpeg_stats_chart_recorded_range, fpsTitle, "12", fps)

        state.value = state.value.copy(statistics = missing)
        showStatistics(expanded = true)
        compose.onNodeWithText(unavailable).assertExists()
        compose.onNodeWithText(fpsRange).assertExists()

        val withZero = missing.history + HistoryPoint(3000, 18.0, 0.0)
        update(missing.copy(outgoingBytesPerSecond = 0.0, history = withZero))
        compose.onNodeWithText(text(R.string.mjpeg_stats_chart_recorded_range, measured, "0", zero)).assertExists()

        update(missing.copy(history = withZero + HistoryPoint(4000, 18.0, null)))
        compose.onNodeWithText(text(R.string.mjpeg_stats_chart_recorded_range, unavailable, "0", zero)).assertExists()
        compose.onNodeWithText(fpsRange).assertExists()
    }

    @Test
    fun trafficUsesDecimalMegabitsAndMatchesRatesByClientId() {
        val first = clientInfo(1, active = true).copy(completedJpegBytes = 1_000_000)
        val second = clientInfo(2, active = true).copy(completedJpegBytes = 2_000_000)
        val disconnected = clientInfo(3, active = false).copy(completedJpegBytes = 3_000_000)
        val statistics = Statistics(
            outgoingBytesPerSecond = 500_000.0,
            history = listOf(
                HistoryPoint(1000, null, null),
                HistoryPoint(2000, null, 125_000.0),
                HistoryPoint(3000, null, 500_000.0),
            ),
            clients = listOf(first, second, disconnected),
            clientBytesPerSecond = mapOf(second.id to 125_000.0, first.id to 375_000.0),
        )
        state.value = state.value.copy(statistics = statistics)
        showStatistics(expanded = true)

        val maximum = text(R.string.mjpeg_stats_mbps_value, "4")
        val title = text(R.string.mjpeg_stats_chart_title, text(R.string.mjpeg_stats_outgoing_traffic), maximum)
        compose.onNodeWithText(text(R.string.mjpeg_stats_chart_recorded_range, title, "1", maximum)).assertExists()
        for ((megabytes, megabitsPerSecond) in listOf("1" to "3", "2" to "1")) {
            val sent = text(R.string.mjpeg_stats_sent_value, megabytes)
            val speed = text(R.string.mjpeg_stats_mbps_value, megabitsPerSecond)
            val current = text(R.string.mjpeg_stats_client_current_value, speed)
            compose.onNodeWithText("$sent · $current").assertExists()
        }
        compose.onNodeWithText(text(R.string.mjpeg_stats_sent_value, "3")).assertExists()
    }

    private fun showStatistics(expanded: Boolean) {
        val isExpanded = mutableStateOf(expanded)
        compose.setContent {
            MjpegTestTheme {
                StreamStatisticsContent(
                    uiState = state,
                    expanded = isExpanded.value,
                    onExpandedChange = { isExpanded.value = it },
                    onShowClientConnections = {},
                )
            }
        }
    }

    private fun update(statistics: Statistics) {
        compose.runOnIdle { state.value = state.value.copy(statistics = statistics) }
    }

    private fun text(resource: Int, vararg arguments: String): String = compose.activity.getString(resource, *arguments)
}
