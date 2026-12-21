package io.screenstream.vnc.ui.main

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import io.mockk.every
import io.mockk.mockk
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.vnc.PixelEncoding
import io.screenstream.capture.vnc.VncEncoderStats
import io.screenstream.vnc.R
import io.screenstream.vnc.settings.AccessProfile
import io.screenstream.vnc.ui.UiController.Statistics
import io.screenstream.vnc.ui.UiController.Viewer
import io.screenstream.vnc.ui.VncTestTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class StreamStatisticsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val statistics = mutableStateOf(Statistics())

    @Test
    fun previewPrioritizesThreeLiveViewersThenShowsDisconnectedReasonWithoutRateOrEncoding() {
        val connected = (1L..4L).map { id ->
            Viewer(id, "2001:db8::$id", remotePort = 6100, profile = AccessProfile.VncAuth, lastPixelEncoding = PixelEncoding.ZRLE)
        }
        val retired = connected.first().copy(
            id = 5, host = "10.0.0.9", bytesSent = 1_200_000, disconnected = true,
            disconnectReasonRes = R.string.vnc_stats_transfer_stalled,
        )
        statistics.value = Statistics(clients = listOf(retired) + connected, clientBytesPerSecond = mapOf(1L to 125_000.0, 5L to 500_000.0))
        show()
        val profile = text(R.string.vnc_profile_vnc_auth)
        val encoding = text(R.string.vnc_stats_encoding_zrle)
        for (id in 1..3) compose.onNodeWithText("[2001:db8::$id]:6100 · $profile · $encoding").assertExists()
        val fourth = "[2001:db8::4]:6100 · $profile · $encoding"
        compose.onNodeWithText(fourth).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.vnc_stats_mbps_value, "1"), substring = true).assertExists()
        val retiredLabel = "10.0.0.9:6100 · $profile"
        compose.onNodeWithText(retiredLabel).assertDoesNotExist()
        val all = compose.onNodeWithText(text(R.string.vnc_stats_show_full_list))
        all.performScrollTo().performClick()
        compose.onNode(hasText(text(R.string.vnc_stats_connections_title)) and hasAnyAncestor(isDialog())).assertExists()
        compose.onNode(hasScrollToIndexAction() and hasAnyAncestor(isDialog())).performScrollToNode(hasText(fourth))
        compose.onNode(hasText(fourth) and hasAnyAncestor(isDialog())).assertIsDisplayed()
        compose.runOnIdle { statistics.value = Statistics() }
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.runOnIdle { statistics.value = Statistics(clients = listOf(retired), clientBytesPerSecond = mapOf(5L to 500_000.0)) }
        all.assertDoesNotExist()
        compose.onNodeWithText(retiredLabel).assertExists()
        compose.onNodeWithText(text(R.string.vnc_stats_sent_value, "1.2")).assertExists()
        compose.onNodeWithText(text(R.string.vnc_stats_transfer_stalled)).assertExists()
    }

    @Test
    fun engineDetailsRequireBothSnapshotsAndCloseWhenOneIsCleared() {
        val capture = mockk<ScreenCaptureStats>(relaxed = true) {
            every { capturedFrameCount } returns 23L
            every { averageReadbackDuration } returns null
        }
        val encoder = mockk<VncEncoderStats>(relaxed = true) {
            every { encodedUpdateCount } returns 12L
            every { averageEncodingDuration } returns null
            every { averageUpdateByteCount } returns null
        }
        statistics.value = Statistics(captureStatistics = capture)
        show()
        val details = compose.onNodeWithText(text(R.string.vnc_stats_engine_title))
        details.assertDoesNotExist()
        compose.runOnIdle { statistics.value = Statistics(captureStatistics = capture, encoderStatistics = encoder) }
        details.performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.vnc_stats_chart_title, text(R.string.vnc_stats_captured), "23")).assertExists()
        compose.onNodeWithText(text(R.string.vnc_stats_chart_title, text(R.string.vnc_stats_encoded_updates), "12")).assertExists()
        compose.runOnIdle { statistics.value = Statistics(encoderStatistics = encoder) }
        compose.onNode(isDialog()).assertDoesNotExist()
        details.assertDoesNotExist()
    }

    private fun text(id: Int, vararg values: Any) = compose.activity.getString(id, *values)

    private fun show() {
        compose.setContent {
            VncTestTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    StreamStatisticsContent(statistics, expanded = true, onExpandedChange = {})
                }
            }
        }
    }
}
