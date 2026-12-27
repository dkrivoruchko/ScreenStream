package io.screenstream.capture.vnc.encoding

import io.screenstream.capture.vnc.CloseReason
import io.screenstream.capture.vnc.DeliveryOutcome
import io.screenstream.capture.vnc.FramebufferSize
import io.screenstream.capture.vnc.PixelEncoding
import io.screenstream.capture.vnc.UpdateRect
import io.screenstream.capture.vnc.WriteResult
import io.screenstream.capture.vnc.fixture.RgbaFixture
import io.screenstream.capture.vnc.fixture.ViewerFixture
import io.screenstream.capture.vnc.internal.CaptureSession
import io.screenstream.capture.vnc.rfb.RfbDecoder.Companion.readBytes
import io.screenstream.capture.vnc.rfb.TestPixels.assertImage
import io.screenstream.capture.vnc.rfb.TestPixels.pixels
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

internal class VncEncoderStatsTest {
    private val size = FramebufferSize(129, 129)
    private val source = pixels(size) { x, y -> x * 257 + y }

    @Test
    fun oneFrameCountsBothViewersAndTheirWireBytesEvenWhenDeliveryFails() = ViewerFixture().use { fixture ->
        RgbaFixture(fixture.encoder).use { capture ->
            capture.prepareAndAwaitReady(size).publishAndAwaitAvailability(source)
            val raw = fixture.connect(size)
            val zrle = fixture.connect(size)
            zrle.setEncodings(16)

            raw.request()
            val rawBytes = raw.awaitAndBeginWrite().readBytes()
            val first = capture.run.snapshotStats()
            raw.finish()
            raw.decoder.decode(rawBytes).assertImage(size, source)

            zrle.request()
            val zrleBytes = zrle.awaitAndBeginWrite().readBytes()
            zrle.finish(DeliveryOutcome.Failed)
            zrle.assertClosed(CloseReason.DeliveryFailed)
            zrle.decoder.decode(zrleBytes).assertImage(size, source, 16)

            val both = capture.run.snapshotStats()
            assertEquals(1L, both.rawUpdateCount)
            assertEquals(1L, both.zrleUpdateCount)
            assertEquals(2L, both.encodedUpdateCount)
            assertEquals(0L, both.encodingFailureCount)
            assertEquals((rawBytes.size + zrleBytes.size) / 2.0, both.averageUpdateByteCount)
            assertTrue(assertNotNull(both.averageEncodingDuration) >= Duration.ZERO)

            assertEquals(1L, first.encodedUpdateCount)
            assertEquals(0L, first.zrleUpdateCount)
            assertEquals(rawBytes.size.toDouble(), first.averageUpdateByteCount)
        }
    }

    @Test
    fun cancelledRawClaimAndItsZrleReplacementBothCount() = ViewerFixture().use { fixture ->
        RgbaFixture(fixture.encoder).use { capture ->
            capture.prepareAndAwaitReady(size).publishAndAwaitAvailability(source)
            val peer = fixture.connect(size)
            peer.request(UpdateRect(0, 0, 1, 1))
            val claim = peer.awaitAndClaim()
            peer.setEncodings(16)
            assertEquals(PixelEncoding.Raw, claim.pixelEncoding)
            assertSame(WriteResult.Cancelled, claim.beginWrite())
            assertEquals(20.0, capture.run.snapshotStats().averageUpdateByteCount)
            peer.finish(DeliveryOutcome.Cancelled)
            peer.receive().assertImage(size, source, 16) { x, y -> x == 0 && y == 0 }

            val stats = capture.run.snapshotStats()
            assertEquals(1L, stats.rawUpdateCount)
            assertEquals(1L, stats.zrleUpdateCount)
            assertEquals(0L, stats.encodingFailureCount)
        }
    }

    @Test
    fun stopFreezesSuccessfulUpdateMeansAndNextRunExcludesStandby() = ViewerFixture().use { fixture ->
        val encoder = fixture.encoder
        val run = encoder.newRun()
        val session = assertIs<CaptureSession>(run)
        synchronized(encoder.gate) {
            session.recordEncodedLocked(zrle = false, durationNs = 2L, byteCount = 20L)
            session.recordEncodingFailureLocked()
            session.recordEncodedLocked(zrle = true, durationNs = 4L, byteCount = 61L)
            session.recordEncodedLocked(zrle = true, durationNs = 9L, byteCount = 39L)
        }
        run.stop()
        synchronized(encoder.gate) {
            session.recordEncodedLocked(zrle = false, durationNs = 100L, byteCount = 100L)
            session.recordEncodingFailureLocked()
        }
        val frozen = run.snapshotStats()
        assertEquals(3L, frozen.encodedUpdateCount)
        assertEquals(1L, frozen.encodingFailureCount)
        assertEquals(5.nanoseconds, frozen.averageEncodingDuration)
        assertEquals(40.0, frozen.averageUpdateByteCount)

        RgbaFixture(encoder).use { next ->
            val peer = fixture.connect(size)
            peer.request()
            val standby = peer.awaitAndClaim()
            assertEquals(PixelEncoding.Raw, standby.pixelEncoding)
            assertIs<WriteResult.Ready>(standby.beginWrite()).readBytes()
            peer.finish()
            val stats = next.run.snapshotStats()
            assertEquals(0L, stats.encodedUpdateCount)
            assertEquals(0L, stats.encodingFailureCount)
            assertNull(stats.averageEncodingDuration)
            assertNull(stats.averageUpdateByteCount)
        }
    }
}
