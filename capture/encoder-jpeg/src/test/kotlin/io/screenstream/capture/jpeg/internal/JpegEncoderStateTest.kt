package io.screenstream.capture.jpeg.internal

import android.os.SystemClock
import io.mockk.every
import io.mockk.mockk
import io.screenstream.capture.jpeg.JpegBackendMode
import io.screenstream.capture.jpeg.internal.storage.JpegBlocks
import io.screenstream.capture.sink.CaptureRevision
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
internal class JpegEncoderStateTest {
    @Test
    fun fpsUsesCompletionWindowEvenWhenAccountingFollowsSnapshot() {
        val state = JpegEncoderState(80, JpegBackendMode.FrameworkOnly)
        val session = mockk<JpegSession>()
        var active = true
        every { session.canUseImageLocked(any()) } answers { active }
        every { session.isImageStaleForStatsLocked(any()) } returns false
        val metadata = FrameMetadata(mockk<CaptureRevision>(), 0L, Any())
        val initial = state.snapshotStats()
        assertNull(initial.encodedFps)
        assertNull(initial.averageEncodingDuration)
        assertNull(initial.lastEncodedByteCount)
        state.attach(session) { true }
        val startNs = SystemClock.elapsedRealtimeNanos()

        fun recordEncode(endMs: Long, durationMs: Long, size: Int) {
            val blocks = JpegBlocks()
            blocks.open()
            blocks.write(ByteArray(size))
            blocks.close()
            val endNs = startNs + TimeUnit.MILLISECONDS.toNanos(endMs)
            synchronized(state.gate) {
                val jpeg = EncodedJpeg(metadata, state.qualityGeneration, blocks)
                val published = state.recordEncodeAndTryPublishLocked(session, jpeg, endNs - TimeUnit.MILLISECONDS.toNanos(durationMs), endNs)
                assertEquals(active, published)
                if (!published) blocks.discard()
            }
        }

        ShadowSystemClock.advanceBy(999, TimeUnit.MILLISECONDS)
        assertNull(state.snapshotStats().encodedFps)
        ShadowSystemClock.advanceBy(1, TimeUnit.MILLISECONDS)
        val early = state.snapshotStats()
        assertEquals(0.0, early.encodedFps)
        recordEncode(999, 12, 9)
        assertEquals(1.0, state.snapshotStats().encodedFps)
        recordEncode(1000, 0, 3)
        recordEncode(1000, 0, 7)
        val later = state.snapshotStats()
        assertEquals(1.0, later.encodedFps)
        assertEquals(4.milliseconds, later.averageEncodingDuration)
        assertEquals(7, later.lastEncodedByteCount)
        assertEquals(0L, early.encodedFrameCount)
        assertEquals(0L, later.staleFrameCount)
        ShadowSystemClock.advanceBy(1, TimeUnit.SECONDS)
        assertEquals(2.0, state.snapshotStats().encodedFps)
        ShadowSystemClock.advanceBy(1, TimeUnit.SECONDS)
        assertEquals(0.0, state.snapshotStats().encodedFps)
        // The fourth encode finishes after a skipped window and cutoff, without publication.
        active = false
        synchronized(state.gate) { assertTrue(state.closeAdmissionLocked()) }
        ShadowSystemClock.advanceBy(4, TimeUnit.MILLISECONDS)
        recordEncode(3004, 8, 11)
        val stopped = state.snapshotStats()
        assertEquals(0.0, stopped.encodedFps)
        assertEquals(4L, stopped.encodedFrameCount)
        assertEquals(3L, stopped.publishedFrameCount)
        assertEquals(5.milliseconds, stopped.averageEncodingDuration)
        assertEquals(11, stopped.lastEncodedByteCount)
        assertEquals(0L, stopped.staleFrameCount)
        ShadowSystemClock.advanceBy(1, TimeUnit.SECONDS)
        assertEquals(1.0, state.snapshotStats().encodedFps)
        ShadowSystemClock.advanceBy(1, TimeUnit.SECONDS)
        assertEquals(0.0, state.snapshotStats().encodedFps)
    }
}
