package io.screenstream.vnc

import android.os.SystemClock
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.vnc.VncEncoderStats
import io.screenstream.vnc.server.VncServer
import io.screenstream.vnc.ui.UiController.HistoryPoint
import io.screenstream.vnc.ui.UiController.Statistics
import io.screenstream.vnc.ui.UiController.Viewer

/**
 * The controller loop tracks traffic and history across capture attempts and standby.
 * Capture and encoder totals belong to one attempt and remain visible until the next Start is admitted.
 */
internal class VncStatistics {
    private var finalCaptureStats: ScreenCaptureStats? = null
    private var finalEncoderStats: VncEncoderStats? = null
    private var liveEncoderStats: VncEncoderStats? = null
    private var previousTraffic: VncServer.Traffic? = null
    private var previousSampleMillis = 0L
    private var outgoingBytesPerSecond: Double? = null
    private var clientBytesPerSecond = emptyMap<Long, Double>()
    private val history = ArrayDeque<HistoryPoint>()
    private var historySnapshot = emptyList<HistoryPoint>()

    fun finishCapture(attempt: VncCaptureAttempt) {
        // Both sources have frozen their totals. Keep only snapshots across attempts.
        finalCaptureStats = attempt.captureStats
        finalEncoderStats = finalCaptureStats?.let { attempt.snapshotEncoderStats() }
        liveEncoderStats = null
    }

    fun update(traffic: VncServer.Traffic, capture: VncCaptureAttempt?, heartbeat: Boolean): Statistics {
        val now = SystemClock.elapsedRealtime()
        // Publish connections immediately, but don't let unrelated events shorten the rate interval.
        if (heartbeat || previousTraffic == null) updateRates(traffic, now)
        val captureStats = if (capture == null) finalCaptureStats else capture.captureStats
        // Viewers can request fresh updates even when the Engine has no new frame to report.
        if (capture != null && captureStats != null && (heartbeat || liveEncoderStats == null)) {
            liveEncoderStats = capture.snapshotEncoderStats()
        }
        val fps = capture?.currentFps(now)
        updateHistory(now, fps)
        return Statistics(
            currentFps = fps,
            outgoingBytesPerSecond = outgoingBytesPerSecond,
            clients = traffic.viewers.map { it.toUiViewer() },
            clientBytesPerSecond = clientBytesPerSecond,
            captureStatistics = captureStats,
            history = historySnapshot,
            encoderStatistics = if (capture == null) finalEncoderStats else liveEncoderStats,
        )
    }

    private fun updateRates(traffic: VncServer.Traffic, now: Long) {
        val previous = previousTraffic
        val elapsedMillis = now - previousSampleMillis
        if (previous != null && elapsedMillis <= 0L) return

        fun byteRate(bytes: Long, baseline: Long): Double? =
            if (bytes >= baseline) (bytes - baseline) * 1000.0 / elapsedMillis else null

        outgoingBytesPerSecond = previous?.let { byteRate(traffic.bytesSent, it.bytesSent) }
        val previousClients = previous?.viewers?.associateBy { it.id }.orEmpty()
        clientBytesPerSecond = buildMap {
            for (client in traffic.viewers) {
                if (client.disconnectedAtElapsedMillis != null) continue
                val baseline = previousClients[client.id] ?: continue
                val rate = byteRate(client.bytesSent, baseline.bytesSent) ?: continue
                put(client.id, rate)
            }
        }
        previousTraffic = traffic
        previousSampleMillis = now
    }

    private fun updateHistory(now: Long, fps: Double?) {
        val interval = Statistics.HISTORY_INTERVAL.inWholeMilliseconds
        val duration = Statistics.HISTORY_DURATION.inWholeMilliseconds
        val last = history.lastOrNull()
        var changed = false
        if (last == null || last.atElapsedRealtimeMillis / interval != now / interval) {
            history.addLast(HistoryPoint(now, fps, outgoingBytesPerSecond))
            changed = true
        } else if (last.fps != fps || last.outgoingBytesPerSecond != outgoingBytesPerSecond) {
            history[history.lastIndex] = HistoryPoint(now, fps, outgoingBytesPerSecond)
            changed = true
        }
        while (history.first().atElapsedRealtimeMillis <= now - duration || history.size > duration / interval) {
            history.removeFirst()
            changed = true
        }
        if (changed) historySnapshot = history.toList()
    }
}

private fun VncServer.ViewerTraffic.toUiViewer(): Viewer = Viewer(
    id = id,
    host = ip,
    remotePort = remotePort,
    bytesSent = bytesSent,
    disconnected = disconnectedAtElapsedMillis != null,
    profile = profile,
    lastPixelEncoding = lastPixelEncoding,
    disconnectReasonRes = when (disconnectWarning) {
        VncServer.Warning.StalledWrite -> R.string.vnc_stats_transfer_stalled
        VncServer.Warning.UnsupportedPixelFormat -> R.string.vnc_stats_unsupported_pixel_format
        null -> null
    },
)
