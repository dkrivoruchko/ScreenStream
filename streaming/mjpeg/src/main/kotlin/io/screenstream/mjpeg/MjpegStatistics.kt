package io.screenstream.mjpeg

import io.screenstream.mjpeg.MjpegCaptureSession.SessionStatistics
import io.screenstream.mjpeg.http.HttpDelivery
import io.screenstream.mjpeg.ui.UiController
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.DurationUnit

/**
 * Owned by the controller loop. HTTP rates and history span capture attempts.
 * Only a distinct positive HTTP sample timestamp advances the rate baseline.
 * History uses controller time and leaves gaps for missed intervals. Only Active capture exposes current FPS.
 */
internal class MjpegStatistics {
    private var previousHttpSample: HttpDelivery.Info? = null
    private var outgoingBytesPerSecond: Double? = null
    private var clientBytesPerSecond: Map<Long, Double> = emptyMap()

    private val statisticsHistory = ArrayDeque<UiController.HistoryPoint>()
    private var historySnapshot: List<UiController.HistoryPoint> = emptyList()

    fun update(
        httpInfo: HttpDelivery.Info,
        sessionStatistics: SessionStatistics?,
        active: Boolean,
        nowElapsedRealtimeMillis: Long,
    ): UiController.Statistics {
        updateHttpRates(httpInfo)
        val fps = sessionStatistics?.currentFps?.takeIf { active }
        updateHistory(nowElapsedRealtimeMillis, fps)

        return UiController.Statistics(
            currentFps = fps,
            outgoingBytesPerSecond = outgoingBytesPerSecond,
            clients = httpInfo.clients,
            clientBytesPerSecond = clientBytesPerSecond,
            sessionStatistics = sessionStatistics,
            history = historySnapshot,
        )
    }

    private fun updateHttpRates(httpInfo: HttpDelivery.Info) {
        val sampledAt = httpInfo.sampledAtElapsedRealtimeMillis
        val previous = previousHttpSample
        if (sampledAt > 0L && sampledAt != previous?.sampledAtElapsedRealtimeMillis) {
            val elapsedMillis = if (previous == null) 0L else sampledAt - previous.sampledAtElapsedRealtimeMillis
            outgoingBytesPerSecond = previous?.let { byteRate(httpInfo.completedJpegBytes, it.completedJpegBytes, elapsedMillis) }
            val previousClients = previous?.clients?.associateBy { it.id }.orEmpty()
            clientBytesPerSecond = buildMap {
                for (client in httpInfo.clients) {
                    val previousClient = previousClients[client.id] ?: continue
                    val rate = byteRate(client.completedJpegBytes, previousClient.completedJpegBytes, elapsedMillis) ?: continue
                    put(client.id, rate)
                }
            }
            previousHttpSample = httpInfo
        }
    }

    private fun updateHistory(nowElapsedRealtimeMillis: Long, fps: Double?) {
        val intervalMillis = UiController.Statistics.HISTORY_INTERVAL.inWholeMilliseconds
        val historyMillis = UiController.Statistics.HISTORY_DURATION.inWholeMilliseconds
        val lastPoint = statisticsHistory.lastOrNull()
        var historyChanged = false
        if (lastPoint == null || lastPoint.atElapsedRealtimeMillis / intervalMillis != nowElapsedRealtimeMillis / intervalMillis) {
            statisticsHistory.addLast(UiController.HistoryPoint(nowElapsedRealtimeMillis, fps, outgoingBytesPerSecond))
            historyChanged = true
        } else if (lastPoint.fps != fps || lastPoint.outgoingBytesPerSecond != outgoingBytesPerSecond) {
            statisticsHistory[statisticsHistory.lastIndex] = UiController.HistoryPoint(nowElapsedRealtimeMillis, fps, outgoingBytesPerSecond)
            historyChanged = true
        }
        while (statisticsHistory.isNotEmpty() &&
            (statisticsHistory.first().atElapsedRealtimeMillis <= nowElapsedRealtimeMillis - historyMillis ||
                    statisticsHistory.size > historyMillis / intervalMillis)
        ) {
            statisticsHistory.removeFirst()
            historyChanged = true
        }
        if (historyChanged) historySnapshot = statisticsHistory.toList()
    }

    private fun byteRate(currentBytes: Long, previousBytes: Long, elapsedMillis: Long): Double? =
        if (elapsedMillis > 0L && currentBytes >= previousBytes) {
            (currentBytes - previousBytes).toDouble() / elapsedMillis.milliseconds.toDouble(DurationUnit.SECONDS)
        } else null
}
