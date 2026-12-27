package io.screenstream.vnc

import android.os.SystemClock
import io.mockk.every
import io.mockk.mockk
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.vnc.VncEncoderStats
import io.screenstream.vnc.server.VncServer.Traffic
import io.screenstream.vnc.server.VncServer.ViewerTraffic
import io.screenstream.vnc.server.VncServer.Warning
import io.screenstream.vnc.settings.AccessProfile
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class VncStatisticsTest {
    private val statistics = VncStatistics()
    private val viewer = ViewerTraffic(1L, "127.0.0.1", null, 100L, 41000, AccessProfile.VncAuth)

    @Test
    fun connectionUpdatesDoNotShortenTheRateInterval() {
        val initial = statistics.update(Traffic(100, listOf(viewer)), null, heartbeat = false)
        assertNull(initial.outgoingBytesPerSecond)
        assertTrue(initial.clientBytesPerSecond.isEmpty())
        ShadowSystemClock.advanceBy(500.milliseconds.toJavaDuration())
        val newcomer = viewer.copy(id = 2L, remotePort = 42000, bytesSent = 50)
        val joined = statistics.update(Traffic(180, listOf(viewer.copy(bytesSent = 130), newcomer)), null, heartbeat = false)
        assertEquals(listOf(1L, 2L), joined.clients.map { it.id })
        assertEquals(130L, joined.clients.first().bytesSent)
        assertNull(joined.outgoingBytesPerSecond)

        ShadowSystemClock.advanceBy(1500.milliseconds.toJavaDuration())
        val sample = statistics.update(Traffic(450, listOf(viewer.copy(bytesSent = 400), newcomer)), null, heartbeat = true)
        assertEquals(175.0, sample.outgoingBytesPerSecond)
        assertEquals(mapOf(1L to 150.0), sample.clientBytesPerSecond)
    }

    @Test
    fun disconnectedViewersAndResetCountersDoNotProduceRates() {
        val second = viewer.copy(id = 2L, remotePort = 42000)
        statistics.update(Traffic(200, listOf(viewer, second)), null, heartbeat = true)
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        val gone = viewer.copy(
            bytesSent = 160,
            disconnectedAtElapsedMillis = SystemClock.elapsedRealtime(),
            disconnectWarning = Warning.StalledWrite,
        )
        val last = statistics.update(Traffic(260, listOf(gone, second)), null, heartbeat = true)
        assertEquals(60.0, last.outgoingBytesPerSecond)
        assertEquals(mapOf(2L to 0.0), last.clientBytesPerSecond)
        assertTrue(last.clients.first().disconnected)
        assertEquals(R.string.vnc_stats_transfer_stalled, last.clients.first().disconnectReasonRes)
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        val reset = statistics.update(Traffic(20, listOf(second.copy(bytesSent = 20))), null, heartbeat = true)
        assertNull(reset.outgoingBytesPerSecond)
        assertTrue(reset.clientBytesPerSecond.isEmpty())
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        val next = statistics.update(Traffic(90, listOf(second.copy(bytesSent = 90))), null, heartbeat = true)
        assertEquals(70.0, next.outgoingBytesPerSecond)
        assertEquals(mapOf(2L to 70.0), next.clientBytesPerSecond)
    }

    @Test
    fun historyKeepsTheLastSampleOfEachSecondForOneMinute() {
        val traffic = Traffic(0, emptyList())
        val first = statistics.update(traffic, null, heartbeat = false).history
        val start = first.single().atElapsedRealtimeMillis
        val capture = mockk<VncCaptureAttempt> {
            every { captureStats } returns null
            every { currentFps(any()) } returns 24.0
        }
        val replaced = statistics.update(traffic, capture, heartbeat = false).history
        assertEquals(24.0, replaced.single().fps)
        assertNull(first.single().fps)
        repeat(59) {
            ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
            statistics.update(traffic, null, heartbeat = true)
        }
        val full = statistics.update(traffic, null, heartbeat = false).history
        assertEquals(60, full.size)
        assertEquals(start, full.first().atElapsedRealtimeMillis)
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        val rolled = statistics.update(traffic, null, heartbeat = true).history
        assertEquals(60, rolled.size)
        assertEquals(start + 1000, rolled.first().atElapsedRealtimeMillis)
        assertEquals(start, full.first().atElapsedRealtimeMillis)
        ShadowSystemClock.simulateDeepSleep(60.seconds.toJavaDuration())
        val awake = statistics.update(traffic, null, heartbeat = false).history
        assertEquals(start + 120_000, awake.single().atElapsedRealtimeMillis)
    }

    @Test
    fun standbyKeepsFinalCaptureTotalsUntilTheNextAttempt() {
        val traffic = Traffic(0, emptyList())
        val stats = mockk<ScreenCaptureStats>()
        val first = mockk<VncEncoderStats>()
        val second = mockk<VncEncoderStats>()
        val frozen = mockk<VncEncoderStats>()
        val capture = mockk<VncCaptureAttempt> {
            every { captureStats } returns stats
            every { currentFps(any()) } returns 15.0
            every { snapshotEncoderStats() } returnsMany listOf(first, second, frozen)
        }
        assertSame(first, statistics.update(traffic, capture, heartbeat = false).encoderStatistics)
        assertSame(first, statistics.update(traffic, capture, heartbeat = false).encoderStatistics)
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        assertSame(second, statistics.update(traffic, capture, heartbeat = true).encoderStatistics)
        statistics.finishCapture(capture)
        val standby = statistics.update(traffic, null, heartbeat = false)
        assertNull(standby.currentFps)
        assertSame(stats, standby.captureStatistics)
        assertSame(frozen, standby.encoderStatistics)

        val pending = mockk<VncCaptureAttempt> {
            every { captureStats } returns null
            every { currentFps(any()) } returns null
        }
        val next = statistics.update(traffic, pending, heartbeat = false)
        assertNull(next.captureStatistics)
        assertNull(next.encoderStatistics)
        assertEquals(standby.history, next.history)
    }
}
