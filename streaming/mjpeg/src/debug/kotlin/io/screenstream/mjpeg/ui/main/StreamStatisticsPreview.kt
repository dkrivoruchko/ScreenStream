package io.screenstream.mjpeg.ui.main

import android.content.res.Configuration.UI_MODE_NIGHT_NO
import android.content.res.Configuration.UI_MODE_NIGHT_YES
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.tooling.preview.Preview
import io.screenstream.core.networkaddress.AddressFamily
import io.screenstream.mjpeg.http.HttpDelivery
import io.screenstream.mjpeg.http.HttpDelivery.ClientInfo
import io.screenstream.mjpeg.ui.MjpegCompactPreviews
import io.screenstream.mjpeg.ui.MjpegPreviews
import io.screenstream.mjpeg.ui.PreviewPane
import io.screenstream.mjpeg.ui.UiController
import io.screenstream.mjpeg.ui.previewInstanceId
import io.screenstream.mjpeg.ui.settings.PreviewSettingEditor
import kotlin.uuid.Uuid

@MjpegPreviews
@Composable
private fun IdleChartsPreview() {
    val statistics = UiController.Statistics(
        outgoingBytesPerSecond = 0.0,
        history = listOf(
            UiController.HistoryPoint(1_000L, fps = null, outgoingBytesPerSecond = 0.0),
            UiController.HistoryPoint(2_000L, fps = null, outgoingBytesPerSecond = 0.0),
        ),
    )
    StatisticsCard(statistics)
}

@MjpegCompactPreviews
@Composable
private fun RestartHistoryPreview() {
    StatisticsCard(restartStatistics)
}

@Preview(name = "320dp · 130% · English LTR · Light", widthDp = 320, heightDp = 528, fontScale = 1.3f, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "320dp · 130% · English LTR · Dark", widthDp = 320, heightDp = 528, fontScale = 1.3f, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "320dp · 130% · Urdu RTL · Light", widthDp = 320, heightDp = 528, fontScale = 1.3f, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "320dp · 130% · Urdu RTL · Dark", widthDp = 320, heightDp = 528, fontScale = 1.3f, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun ClientConnectionsPreview() {
    val clients = remember {
        previewConnections.map { if (it.id == ipv6Client.id) it.copy(isSlow = true) else it }
    }
    PreviewSettingEditor {
        ClientConnectionsModal(clients, mapOf(ipv6Client.id to 1_250_000.0), onDismiss = {})
    }
}

@Composable
private fun StatisticsCard(statistics: UiController.Statistics) {
    val uiState = remember(statistics) {
        mutableStateOf(UiController.State(previewInstanceId, UiController.Action.Busy, statistics = statistics))
    }
    PreviewPane {
        StreamStatisticsContent(
            uiState = uiState,
            expanded = true,
            onExpandedChange = {},
            hasCurrentClients = { statistics.clients.isNotEmpty() },
        )
    }
}

private val ipv6Client = ClientInfo(
    id = 1L,
    ip = "2001:db8:abcd:1234:5678:9abc:def0:5678",
    remotePort = 51001,
    serverId = Uuid.random(),
    format = HttpDelivery.MediaFormat.Mjpeg,
    isSlow = false,
    completedJpegBytes = 56_100_000L,
)

// The collapsed header reads current rates and active count without the engine's internal snapshots.
internal fun previewLiveStatistics(server: UiController.AddressServer): UiController.Statistics {
    val ipv4 = server.family == AddressFamily.Ipv4
    val viewer = ipv6Client.copy(serverId = checkNotNull(server.serverId), ip = if (ipv4) "192.168.1.11" else ipv6Client.ip)
    return UiController.Statistics(
        currentFps = 30.0,
        outgoingBytesPerSecond = 2_543_000.0,
        clients = listOf(
            viewer,
            viewer.copy(id = 2L, ip = if (ipv4) "192.168.1.12" else "2001:db8::2", remotePort = 51002, completedJpegBytes = 18_300_000L),
            viewer.copy(id = 3L, ip = if (ipv4) "192.168.1.13" else "2001:db8::3", remotePort = 51003, state = ClientInfo.State.Disconnected),
        ),
        clientBytesPerSecond = mapOf(1L to 1_271_500.0, 2L to 1_271_500.0),
    )
}

private val ipv4Client = ipv6Client.copy(id = 2L, ip = "192.0.2.2", remotePort = 51002, serverId = Uuid.random())
private val previewConnections = listOf(
    ipv6Client,
    ipv4Client.copy(state = ClientInfo.State.Disconnected, completedJpegBytes = 7_600_000L),
    ipv4Client.copy(id = 3L, ip = "192.0.2.3", remotePort = 51003, state = ClientInfo.State.Disconnected, completedJpegBytes = 18_200_000L),
    ipv4Client.copy(id = 4L, ip = "192.0.2.4", remotePort = 51004, completedJpegBytes = 0L),
)

// History survives a restart. The new attempt has no FPS yet and the latest viewer has no rate baseline.
private val restartStatistics = UiController.Statistics(
    outgoingBytesPerSecond = 83_300.0,
    clients = previewConnections,
    clientBytesPerSecond = mapOf(ipv6Client.id to 83_300.0),
    history = (1..60).filterNot { it in 20..23 }.map { second ->
        UiController.HistoryPoint(
            atElapsedRealtimeMillis = second * 1_000L,
            fps = when (second) {
                42 -> 60.0
                in 56..58 -> 0.0
                in 59..60 -> null
                else -> 30.0
            },
            outgoingBytesPerSecond = when (second) {
                in 1..8 -> 0.0
                in 9..30 -> 750_000.0
                42 -> 5_000_000.0
                in 56..60 -> 83_300.0
                else -> 2_500_000.0
            },
        )
    },
)
