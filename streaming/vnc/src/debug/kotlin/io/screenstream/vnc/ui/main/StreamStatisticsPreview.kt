package io.screenstream.vnc.ui.main

import android.content.res.Configuration.UI_MODE_NIGHT_NO
import android.content.res.Configuration.UI_MODE_NIGHT_YES
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.tooling.preview.Preview
import io.screenstream.capture.vnc.PixelEncoding
import io.screenstream.vnc.R
import io.screenstream.vnc.settings.AccessProfile
import io.screenstream.vnc.ui.PreviewPane
import io.screenstream.vnc.ui.UiController.HistoryPoint
import io.screenstream.vnc.ui.UiController.Statistics
import io.screenstream.vnc.ui.UiController.Viewer
import io.screenstream.vnc.ui.VncCompactPreviews
import io.screenstream.vnc.ui.VncPreviewTheme
import io.screenstream.vnc.ui.VncPreviews
import io.screenstream.vnc.ui.VncTallCompactPreviews
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds

@VncPreviews
@Composable
private fun VncStatisticsCardIdlePreview() {
    StatisticsCard(
        Statistics(
            outgoingBytesPerSecond = 0.0,
            history = (1..60).map { second ->
                HistoryPoint(second * 1_000L, fps = null, outgoingBytesPerSecond = 0.0)
            },
        ),
        engineAvailable = false,
    )
}

@VncTallCompactPreviews
@Composable
private fun VncStatisticsCardRestartWithDisconnectsPreview() {
    // History spans capture attempts within one mode entry, even before the next Engine sample.
    StatisticsCard(
        Statistics(
            outgoingBytesPerSecond = 0.0,
            clients = listOf(ipv6Viewer) + recentViewers,
            clientBytesPerSecond = mapOf(ipv6Viewer.id to 0.0),
            history = captureHistory,
        ),
        engineAvailable = false,
    )
}

@VncTallCompactPreviews
@Composable
private fun VncStatisticsCardLiveWithFourViewersPreview() {
    StatisticsCard(previewLiveStatistics, engineAvailable = true)
}

@Preview(name = "320dp · 130% · English LTR · Light", widthDp = 320, heightDp = 720, fontScale = 1.3f, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "320dp · 130% · English LTR · Dark", widthDp = 320, heightDp = 720, fontScale = 1.3f, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "320dp · 130% · Urdu RTL · Light", widthDp = 320, heightDp = 720, fontScale = 1.3f, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "320dp · 130% · Urdu RTL · Dark", widthDp = 320, heightDp = 720, fontScale = 1.3f, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun VncClientConnectionsModalPreview() {
    val clients = listOf(ipv6Viewer, tlsViewers[1]) + recentViewers.take(2)
    VncPreviewTheme {
        ClientConnectionsModal(clients, mapOf(1L to 0.0, 2L to 2_500_000.0), onDismiss = {})
    }
}

@VncPreviews
@Composable
private fun VncEngineStatisticsModalNoUpdatesPreview() {
    VncPreviewTheme {
        EngineStatisticsModal(
            capturedFrameCount = 24,
            averageReadbackDuration = 45.microseconds,
            encodedUpdateCount = 0,
            rawUpdateCount = 0,
            zrleUpdateCount = 0,
            averageEncodingDuration = null,
            averageUpdateByteCount = null,
            staleInputDropCount = 0,
            failedInputDropCount = 0,
            inputDropReasonCount = 0,
            encodingFailureCount = 0,
            onDismiss = {},
        )
    }
}

@VncPreviews
@Composable
private fun VncEngineStatisticsModalSmallUpdatesPreview() {
    VncPreviewTheme {
        EngineStatisticsModal(
            capturedFrameCount = 24,
            averageReadbackDuration = 45.microseconds,
            encodedUpdateCount = 20,
            rawUpdateCount = 0,
            zrleUpdateCount = 20,
            averageEncodingDuration = 70.microseconds,
            averageUpdateByteCount = 384.0,
            staleInputDropCount = 0,
            failedInputDropCount = 0,
            inputDropReasonCount = 0,
            encodingFailureCount = 0,
            onDismiss = {},
        )
    }
}

@VncCompactPreviews
@Composable
private fun VncEngineStatisticsModalLargeTotalsAndDropsPreview() {
    VncPreviewTheme {
        EngineStatisticsModal(
            capturedFrameCount = 12_345_678,
            averageReadbackDuration = 4.2.milliseconds,
            encodedUpdateCount = 23_456_789,
            rawUpdateCount = 12_345_678,
            zrleUpdateCount = 11_111_111,
            averageEncodingDuration = 3.6.milliseconds,
            averageUpdateByteCount = 8_294_416.0,
            staleInputDropCount = 12_000,
            failedInputDropCount = 345,
            inputDropReasonCount = 12_345,
            encodingFailureCount = 456,
            onDismiss = {},
        )
    }
}

@Composable
private fun StatisticsCard(statistics: Statistics, engineAvailable: Boolean) {
    // Capture and encoder snapshots cannot be constructed outside their owning modules.
    PreviewPane {
        StreamStatisticsCard(
            statisticsState = rememberUpdatedState(statistics),
            expanded = true,
            onExpandedChange = {},
            onShowClientConnections = {},
            onShowEngineStatistics = if (engineAvailable) ({}) else null,
        )
    }
}

internal val previewViewer = Viewer(
    id = 1L,
    host = "192.168.231.17",
    remotePort = 51002,
    bytesSent = 12_500_000L,
    profile = AccessProfile.VncAuth,
)

// The last two viewers joined after the most recent traffic sample.
private val rates = mapOf(1L to 39_062_500.0, 2L to 39_062_500.0)
private val tlsViewers = (1L..4L).map { id ->
    previewViewer.copy(
        id = id,
        host = "192.168.231.${id + 16}",
        remotePort = 51_000 + id.toInt(),
        bytesSent = if (id in rates) 12_345_678_900L else 0L,
        profile = AccessProfile.X509Plain,
        lastPixelEncoding = when (id) {
            1L -> PixelEncoding.Raw
            2L -> PixelEncoding.ZRLE
            else -> null
        },
    )
}
internal val previewLiveStatistics = Statistics(
    currentFps = 120.0,
    outgoingBytesPerSecond = rates.values.sum(),
    clients = tlsViewers,
    clientBytesPerSecond = rates,
    history = (1..60).map { second ->
        HistoryPoint(second * 1_000L, fps = 120.0, outgoingBytesPerSecond = rates.values.sum())
    },
)

private val ipv6Viewer = tlsViewers.first().copy(host = "2001:db8:abcd:1234:5678:9abc:def0:1234")

// One active connection leaves two visible slots for recent disconnections before the “more” action.
private val recentViewers = listOf(
    R.string.vnc_stats_transfer_stalled,
    R.string.vnc_stats_unsupported_pixel_format,
    null,
).mapIndexed { index, reason ->
    previewViewer.copy(
        id = 5L + index,
        host = "192.168.231.${21 + index}",
        remotePort = 51_005 + index,
        profile = AccessProfile.X509Plain,
        disconnected = true,
        disconnectReasonRes = reason,
    )
}

private val captureHistory = (1..60).filterNot { it in 20..23 }.map { second ->
    HistoryPoint(
        atElapsedRealtimeMillis = second * 1_000L,
        fps = when (second) {
            42 -> 60.0
            in 53..55 -> 0.0
            in 57..60 -> null
            else -> 30.0
        },
        outgoingBytesPerSecond = when (second) {
            in 1..8, in 57..60 -> 0.0
            in 9..30 -> 750_000.0
            else -> 2_500_000.0
        },
    )
}
