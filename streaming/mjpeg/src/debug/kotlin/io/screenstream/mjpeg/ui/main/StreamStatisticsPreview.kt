package io.screenstream.mjpeg.ui.main

import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.tooling.preview.Preview
import io.screenstream.core.module.StreamingModule
import io.screenstream.mjpeg.http.HttpDelivery
import io.screenstream.mjpeg.http.HttpDelivery.ClientInfo
import io.screenstream.mjpeg.ui.PreviewEditorBody
import io.screenstream.mjpeg.ui.PreviewPane
import io.screenstream.mjpeg.ui.UiController
import kotlin.uuid.Uuid

@Preview(name = "History and clients · RU", widthDp = 360, locale = "ru", uiMode = Configuration.UI_MODE_NIGHT_YES or Configuration.UI_MODE_TYPE_NORMAL)
@Preview(name = "History and clients · AR", widthDp = 280, heightDp = 1250, locale = "ar", fontScale = 2f)
@Composable
private fun StatisticsHistoryPreview() {
    StatisticsCard(UiController.Action.Busy, historyStatistics, expanded = true)
}

@Preview(name = "Summary · DE", widthDp = 320, locale = "de", fontScale = 1.3f)
@Preview(name = "Summary · AR", widthDp = 280, locale = "ar", fontScale = 1.3f)
@Composable
private fun StatisticsSummaryPreview() {
    StatisticsCard(UiController.Action.Busy, historyStatistics, expanded = false)
}

@Preview(name = "Summary unknown · DE", widthDp = 320, locale = "de", fontScale = 1.3f)
@Composable
private fun StatisticsSummaryUnknownPreview() {
    StatisticsCard(UiController.Action.Start(enabled = false), UiController.Statistics(), expanded = false)
}

@Preview(name = "Summary zero · DE", widthDp = 320, locale = "de", fontScale = 1.3f)
@Composable
private fun StatisticsSummaryZeroPreview() {
    val attempt = StreamingModule.CaptureAttemptId(instanceId, Uuid.parse("00000000-0000-4000-8000-000000000013"))
    val statistics = UiController.Statistics(currentFps = 0.0, outgoingBytesPerSecond = 0.0)
    StatisticsCard(UiController.Action.Stop(attempt), statistics, expanded = false)
}

@Preview(name = "Idle · AR", widthDp = 320, locale = "ar", fontScale = 1.15f)
@Composable
private fun StatisticsIdlePreview() {
    val statistics = UiController.Statistics(
        outgoingBytesPerSecond = 0.0,
        history = listOf(
            UiController.HistoryPoint(1_000L, fps = null, outgoingBytesPerSecond = 0.0),
            UiController.HistoryPoint(2_000L, fps = null, outgoingBytesPerSecond = 0.0),
        ),
    )
    StatisticsCard(UiController.Action.Start(enabled = false), statistics, expanded = true)
}

@Preview(name = "Client list body · DE", widthDp = 320, heightDp = 500, locale = "de", fontScale = 1.15f)
@Composable
private fun ClientListPreview() {
    PreviewEditorBody {
        ClientConnectionsEditor(historyStatistics.clients, historyStatistics.clientBytesPerSecond, onDismiss = {})
    }
}

@Preview(name = "Client list IPv6 · AR", widthDp = 280, heightDp = 500, locale = "ar", fontScale = 1.3f)
@Composable
private fun ClientListRtlPreview() {
    val clients = historyStatistics.clients.map { if (it.id == 2L) it.copy(ip = "0:0:0:0:0:0:0:1") else it }
    PreviewEditorBody {
        ClientConnectionsEditor(clients, historyStatistics.clientBytesPerSecond, onDismiss = {})
    }
}

@Composable
private fun StatisticsCard(action: UiController.Action, statistics: UiController.Statistics, expanded: Boolean) {
    val uiState = remember(action, statistics) {
        mutableStateOf(UiController.State(instanceId = instanceId, action = action, statistics = statistics))
    }
    PreviewPane {
        StreamStatisticsContent(uiState, expanded, onExpandedChange = {}, onShowClientConnections = {})
    }
}

private val instanceId = StreamingModule.InstanceId(StreamingModule.Id("MJPEG"), Uuid.parse("00000000-0000-4000-8000-000000000010"))

private val ipv4Client = ClientInfo(
    id = 2L,
    ip = "192.0.2.2",
    remotePort = 51002,
    serverId = Uuid.parse("00000000-0000-4000-8000-000000000011"),
    format = HttpDelivery.MediaFormat.Mjpeg,
    isSlow = false,
    completedJpegBytes = 123_400_000L,
)

// Earlier samples can still be visible while a new capture has no current FPS.
private val historyStatistics = UiController.Statistics(
    outgoingBytesPerSecond = 2_500_000.0,
    clients = listOf(
        ipv4Client.copy(
            id = 1L,
            ip = "2001:db8:abcd:1234:5678:9abc:def0:1234",
            remotePort = 51001,
            serverId = Uuid.parse("00000000-0000-4000-8000-000000000012"),
            isSlow = true,
            completedJpegBytes = 18_200_000L,
        ),
        ipv4Client,
        ipv4Client.copy(id = 3L, ip = "192.0.2.3", remotePort = 51003, state = ClientInfo.State.Disconnected, completedJpegBytes = 7_600_000L),
        ipv4Client.copy(id = 4L, ip = "192.0.2.4", remotePort = 51004, state = ClientInfo.State.Disconnected, completedJpegBytes = 942_100_000L),
    ),
    clientBytesPerSecond = mapOf(1L to 0.0, 2L to 2_500_000.0),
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
                else -> 2_500_000.0
            },
        )
    },
)
