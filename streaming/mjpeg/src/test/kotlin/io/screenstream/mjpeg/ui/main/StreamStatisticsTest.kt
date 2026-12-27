package io.screenstream.mjpeg.ui.main

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.screenstream.core.module.StreamingModule
import io.screenstream.mjpeg.ControlledMjpegEngineSession
import io.screenstream.mjpeg.InertMjpegProjectionShadow
import io.screenstream.mjpeg.MjpegCaptureSession.SessionStatistics
import io.screenstream.mjpeg.MjpegStreamingModule
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.captureStats
import io.screenstream.mjpeg.http.HttpDelivery
import io.screenstream.mjpeg.jpegStats
import io.screenstream.mjpeg.jpegStatsWithPublications
import io.screenstream.mjpeg.ui.MjpegTestTheme
import io.screenstream.mjpeg.ui.UiController
import io.screenstream.mjpeg.ui.UiController.HistoryPoint
import io.screenstream.mjpeg.ui.UiController.Statistics
import io.screenstream.mjpeg.ui.clientInfo
import io.screenstream.mjpeg.ui.closeTestModal
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.roundToInt
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.nanoseconds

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
        header.assert(hasText(text(R.string.mjpeg_stats_active_connections_full, "0"), substring = true))

        update(Statistics(clients = listOf(clientInfo(1, active = false), clientInfo(2, active = true))))
        header.assert(hasText(text(R.string.mjpeg_stats_active_connections_full, "1"), substring = true)).performClick()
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
        val unavailable = text(R.string.mjpeg_stats_chart_title, label, text(R.string.mjpeg_value_unavailable))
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

    @Test
    @Config(qualifiers = "ru-rRU")
    fun trafficUsesUpToTwoLocalizedDecimalsInSummaryChartAndClientRow() {
        val client = clientInfo(1, active = true).copy(completedJpegBytes = 1_260_000L)
        fun sample(bytesPerSecond: Double) = Statistics(
            currentFps = 0.8,
            outgoingBytesPerSecond = bytesPerSecond,
            history = listOf(HistoryPoint(1000, 0.8, bytesPerSecond)),
            clients = listOf(client),
            clientBytesPerSecond = mapOf(client.id to bytesPerSecond),
        )

        val traffic = text(R.string.mjpeg_stats_outgoing_traffic)
        fun checkRate(number: String) {
            val speed = text(R.string.mjpeg_stats_mbps_value, number)
            val title = text(R.string.mjpeg_stats_chart_title, traffic, speed)
            compose.onNodeWithText(text(R.string.mjpeg_stats_chart_recorded_range, title, number, speed)).assertExists()
            val sent = text(R.string.mjpeg_stats_sent_value, "1,3")
            val current = text(R.string.mjpeg_stats_client_current_value, speed)
            compose.onNodeWithText("$sent · $current").assertExists()
        }

        state.value = state.value.copy(statistics = sample(5_000.0))
        showStatistics(expanded = false)
        val header = compose.onNode(hasText(text(R.string.mjpeg_stats_title)) and hasClickAction())
        header.assert(hasText(text(R.string.mjpeg_stats_mbps_value, "0,04"), substring = true)).performClick()
        checkRate("0,04")
        update(sample(157_250.0))
        checkRate("1,26")
        update(sample(500.0))
        checkRate("0")
        // The 0.004 Mbps measurement rounds to zero, but the chart retains its 0.005 midpoint.
        compose.onNodeWithText("0,005").assertExists()
        val roundedFps = text(R.string.mjpeg_stats_fps_value, "1")
        val fpsTitle = text(R.string.mjpeg_stats_chart_title, text(R.string.mjpeg_stats_frame_rate), roundedFps)
        val fpsRange = text(R.string.mjpeg_stats_chart_recorded_range, fpsTitle, "0,8", text(R.string.mjpeg_stats_fps_value, "0,8"))
        compose.onNodeWithText(fpsRange).assertExists()
    }

    @Test
    fun ipv6AddressIsSpokenWithoutBreakCharactersAndOnlyActiveSlowClientsAreMarked() {
        val client = clientInfo(1, active = true).copy(ip = "2001:db8::1", isSlow = true)
        val row = mutableStateOf(client)
        compose.setContent {
            MjpegTestTheme { ClientConnectionsModal(listOf(row.value), emptyMap(), onDismiss = {}) }
        }
        val address = compose.onNodeWithText("[2001:db8::1]:8001")
        val slow = compose.onNodeWithText(text(R.string.mjpeg_stats_slow_reader))
        address.assertIsDisplayed()
        slow.assertIsDisplayed()
        compose.runOnIdle { row.value = client.copy(isSlow = false) }
        address.assertIsDisplayed()
        slow.assertDoesNotExist()
        compose.runOnIdle { row.value = client.copy(state = HttpDelivery.ClientInfo.State.Disconnected) }
        address.assertIsDisplayed()
        slow.assertDoesNotExist()
    }

    @Test
    fun fullClientListRoundsMegabitsSeparatelyFromSentMegabytes() {
        val client = clientInfo(1, active = true).copy(completedJpegBytes = 1_260_000L)
        compose.setContent {
            MjpegTestTheme {
                ClientConnectionsModal(listOf(client), mapOf(client.id to 157_250.0), onDismiss = {})
            }
        }
        val sent = text(R.string.mjpeg_stats_sent_value, "1.3")
        val current = text(R.string.mjpeg_stats_client_current_value, text(R.string.mjpeg_stats_mbps_value, "1.26"))
        val metric = compose.onNodeWithText("$sent · $current").assertIsDisplayed().fetchSemanticsNode()
        val line = metric.config[SemanticsProperties.Text].single()
        assertTrue(line.spanStyles.any { line.text.substring(it.start, it.end) == "1.26" })
    }

    @Test
    fun chartLeavesGapsAndDrawsAnIsolatedSampleOnTheMinuteScale() {
        val history = (1..60).filterNot { it in 11..23 || it in 25..35 }.map { second ->
            HistoryPoint(second * 1_000L, if (second in 45..52) null else 28.0, null)
        }
        state.value = state.value.copy(statistics = Statistics(currentFps = 28.0, history = history))
        compose.setContent {
            MjpegTestTheme {
                MaterialTheme(colorScheme = MaterialTheme.colorScheme.copy(primary = Color.Red)) {
                    StreamStatisticsContent(
                        uiState = state,
                        expanded = true,
                        onExpandedChange = {},
                        hasCurrentClients = { state.value.statistics.clients.isNotEmpty() },
                    )
                }
            }
        }
        val top = compose.onNodeWithText("30").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        compose.onNodeWithText("15").assertIsDisplayed()
        val start = compose.onAllNodesWithText(text(R.string.mjpeg_stats_chart_start))[0].fetchSemanticsNode().boundsInRoot
        val now = compose.onAllNodesWithText(text(R.string.mjpeg_stats_chart_now))[0].fetchSemanticsNode().boundsInRoot
        val pixels = compose.onRoot().captureToImage().toPixelMap()

        // Locate the plot by its labels. The sentinel color singles out the stroke and dots, excluding grid and fill.
        fun hasStroke(second: Int): Boolean {
            val x = (start.left + (now.right - start.left) * second / 60f).roundToInt()
            return (top.top.toInt() until start.top.toInt()).any { y ->
                val pixel = pixels[x, y]
                pixel.red - pixel.green > 0.5f
            }
        }
        assertTrue(hasStroke(5))
        assertFalse(hasStroke(16), "Skipped intervals must break the line")
        assertTrue(hasStroke(24), "An isolated measurement needs a dot")
        assertFalse(hasStroke(30))
        assertTrue(hasStroke(40))
        assertFalse(hasStroke(48), "An unavailable rate must break the line")
        assertTrue(hasStroke(56))
    }

    @Test
    @Config(shadows = [InertMjpegProjectionShadow::class])
    fun engineDialogTracksCurrentTotalsAndStaysDismissedAfterUpdates() {
        val capture = ControlledMjpegEngineSession().captureStats.value
        fun sample(count: Long) = Statistics(sessionStatistics = SessionStatistics(capture, jpegStatsWithPublications(count), null))

        showStatistics(expanded = true)
        val engine = compose.onNodeWithText(text(R.string.mjpeg_stats_engine_title))
        engine.assertDoesNotExist()
        update(sample(7))
        engine.performScrollTo().assertIsDisplayed().performClick()
        checkRow(R.string.mjpeg_stats_encoded_frames, "14")
        checkRow(R.string.mjpeg_stats_produced, "7")
        checkRow(R.string.mjpeg_stats_mean_read, text(R.string.mjpeg_value_unavailable))
        checkRow(R.string.mjpeg_stats_mean_encode, text(R.string.mjpeg_stats_ms_value, "2"))
        checkRow(R.string.mjpeg_stats_last_jpeg, text(R.string.mjpeg_stats_kb_value, "1"))
        update(sample(11))
        checkRow(R.string.mjpeg_stats_produced, "11")
        checkRow(R.string.mjpeg_stats_encoded_frames, "22")
        compose.closeTestModal()
        update(sample(12))
        compose.onNode(isDialog()).assertDoesNotExist()
        engine.performClick()
        compose.onNode(isDialog()).assertIsDisplayed()
        checkRow(R.string.mjpeg_stats_produced, "12")
        update(Statistics())
        compose.onNode(isDialog()).assertDoesNotExist()
        engine.assertDoesNotExist()
        update(sample(2))
        compose.onNode(isDialog()).assertDoesNotExist()
        engine.performScrollTo().assertIsDisplayed().performClick()
        checkRow(R.string.mjpeg_stats_produced, "2")
        compose.closeTestModal()
    }

    @Test
    fun engineDialogDistinguishesShortDurationsFromZeroAndOneTenthOfAMillisecond() {
        fun sample(read: Duration, encode: Duration) = Statistics(
            sessionStatistics = SessionStatistics(
                captureStats(captured = 1, readback = read),
                jpegStats(published = 1, encoded = 1, encoding = encode),
                currentFps = null,
            ),
        )

        val short = text(R.string.mjpeg_stats_less_than_ms_value, "0.1")
        showStatistics(expanded = true)
        update(sample(Duration.ZERO, 1.nanoseconds))
        compose.onNodeWithText(text(R.string.mjpeg_stats_engine_title)).performScrollTo().performClick()
        checkRow(R.string.mjpeg_stats_mean_read, text(R.string.mjpeg_stats_ms_value, "0"))
        checkRow(R.string.mjpeg_stats_mean_encode, short)
        update(sample(99_999.nanoseconds, 100.microseconds))
        checkRow(R.string.mjpeg_stats_mean_read, short)
        checkRow(R.string.mjpeg_stats_mean_encode, text(R.string.mjpeg_stats_ms_value, "0.1"))
    }

    private fun checkRow(label: Int, value: String) {
        compose.onNodeWithText(text(R.string.mjpeg_stats_chart_title, text(label), value)).performScrollTo().assertIsDisplayed()
    }

    private fun showStatistics(expanded: Boolean) {
        val isExpanded = mutableStateOf(expanded)
        compose.setContent {
            MjpegTestTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    StreamStatisticsContent(
                        uiState = state,
                        expanded = isExpanded.value,
                        onExpandedChange = { isExpanded.value = it },
                        hasCurrentClients = { state.value.statistics.clients.isNotEmpty() },
                    )
                }
            }
        }
    }

    private fun update(statistics: Statistics) {
        compose.runOnIdle { state.value = state.value.copy(statistics = statistics) }
    }

    private fun text(resource: Int, vararg arguments: String): String = compose.activity.getString(resource, *arguments)
}
