package io.screenstream.capture.vnc.encoding

import io.screenstream.capture.encoder.EncodingInputSettlement
import io.screenstream.capture.vnc.RfbEncoding
import io.screenstream.capture.vnc.RfbRectangle
import io.screenstream.capture.vnc.VncEncodingSession
import io.screenstream.capture.vnc.testutil.CaptureFixture
import io.screenstream.capture.vnc.testutil.GatedZrleEncode
import io.screenstream.capture.vnc.testutil.TIMEOUT_SECONDS
import io.screenstream.capture.vnc.testutil.ZrleReader
import io.screenstream.capture.vnc.testutil.awaitSignal
import io.screenstream.capture.vnc.testutil.bytes
import io.screenstream.capture.vnc.testutil.rgb565
import io.screenstream.capture.vnc.testutil.rgb888
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

internal class VncEncodingSessionTest {
    @Test
    fun eachPeerDecodesOneOrderedStreamAcrossCaptureRunsAndNegotiatedFormats() {
        VncEncodingSession().use { firstPeer ->
            ZrleReader().use { firstDecoder ->
                val (originalNotice, originalPayload) = CaptureFixture(2, 1).use { firstCapture ->
                    val frame = firstCapture.submit(firstCapture.prepareAndActivate()) { x, _ -> if (x == 0) 0xff0000 else 0x00ff00 }
                    val payload = firstCapture.encodeZrle(firstPeer, frame)
                    assertContentEquals(bytes(0xff, 0, 0, 0, 0xff, 0), firstDecoder.read(payload, 2, 1, 3))
                    frame to payload
                }
                val originalPayloadCopy = originalPayload.copyOf()

                CaptureFixture(2, 1).use { secondCapture ->
                    val fresh = secondCapture.submit(secondCapture.prepareAndActivate()) { x, _ -> if (x == 0) 0x0000ff else 0xffffff }
                    val corner = RfbRectangle(0, 0, 1, 1)
                    assertNull(firstPeer.encode(secondCapture.captureEncoder, originalNotice, corner, rgb888(), RfbEncoding.Zrle))
                    val raw = assertNotNull(firstPeer.encode(secondCapture.captureEncoder, fresh, corner, rgb888(), RfbEncoding.Raw))
                    assertContentEquals(bytes(0, 0, 0, 0xff), raw)
                    raw.fill(0)
                    assertContentEquals(
                        bytes(0, 0, 0, 0xff),
                        firstPeer.encode(secondCapture.captureEncoder, fresh, corner, rgb888(), RfbEncoding.Raw),
                    )

                    VncEncodingSession().use { secondPeer ->
                        ZrleReader().use { secondDecoder ->
                            val otherPayload = secondCapture.encodeZrle(secondPeer, fresh)
                            val continuation = secondCapture.encodeZrle(firstPeer, fresh, pixelFormat = rgb565(ByteOrder.LITTLE_ENDIAN))
                            assertContentEquals(bytes(0x1f, 0, 0xff, 0xff), firstDecoder.read(continuation, 2, 1, 2))
                            assertContentEquals(originalPayloadCopy, originalPayload)
                            originalPayload.fill(0)
                            assertContentEquals(bytes(0, 0, 0xff, 0xff, 0xff, 0xff), secondDecoder.read(otherPayload, 2, 1, 3))

                            firstPeer.close()
                            assertContentEquals(
                                bytes(0, 0, 0xff, 0xff, 0xff, 0xff),
                                secondDecoder.read(secondCapture.encodeZrle(secondPeer, fresh), 2, 1, 3),
                            )
                        }
                    }
                }
            }
        }
    }

    @Test
    fun outOfFrameRectanglesAreRejectedAndThePeerStreamContinues() {
        CaptureFixture(3, 2).use { capture ->
            val frame = capture.submit(capture.prepareAndActivate()) { _, _ -> 0xffffff }
            val corner = RfbRectangle(2, 1, 1, 1)
            val white = bytes(0xff, 0xff, 0xff)
            VncEncodingSession().use { peer ->
                ZrleReader().use { decoder ->
                    assertContentEquals(white, decoder.read(capture.encodeZrle(peer, frame, corner), 1, 1, 3))
                    assertFailsWith<IllegalArgumentException> {
                        peer.encode(capture.captureEncoder, frame, RfbRectangle(2, 0, 2, 1), rgb888(), RfbEncoding.Raw)
                    }
                    assertFailsWith<IllegalArgumentException> {
                        capture.encodeZrle(peer, frame, RfbRectangle(0, 1, 1, 2))
                    }
                    assertContentEquals(bytes(0) + white, peer.encode(capture.captureEncoder, frame, corner, rgb888(), RfbEncoding.Raw))
                    assertContentEquals(white, decoder.read(capture.encodeZrle(peer, frame, corner), 1, 1, 3))
                }
            }
        }
    }

    @Test
    fun closingOnePeerPreservesItsEnteredPayloadAndOnlyFencesThatPeer() {
        CaptureFixture(1, 1).use { capture ->
            val frame = capture.submit(capture.prepareAndActivate()) { _, _ -> 0x812345 }
            GatedZrleEncode(capture, frame).use { entered ->
                entered.awaitEntry()
                val closing = Executors.newSingleThreadExecutor()
                try {
                    val closeRequested = CountDownLatch(1)
                    val closed = closing.submit {
                        closeRequested.countDown()
                        entered.peer.close()
                    }
                    closeRequested.awaitSignal()
                    VncEncodingSession().use { otherPeer ->
                        ZrleReader().use { decoder ->
                            val expected = bytes(0x81, 0x23, 0x45)
                            assertContentEquals(expected, decoder.read(capture.encodeZrle(otherPeer, frame), 1, 1, 3))
                            ZrleReader().use { firstDecoder ->
                                assertContentEquals(expected, firstDecoder.read(entered.finish(), 1, 1, 3))
                            }
                            closed.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                            entered.peer.close()
                            assertFailsWith<IllegalStateException> { capture.encodeZrle(entered.peer, frame) }
                            assertContentEquals(expected, decoder.read(capture.encodeZrle(otherPeer, frame), 1, 1, 3))
                        }
                    }
                } finally {
                    closing.shutdownNow()
                }
            }
        }
    }

    @Test
    fun failureAfterCompressorInputRetiresOnlyThatPeerAndCaptureContinues() {
        CaptureFixture(1, 1).use { capture ->
            val revision = capture.prepareAndActivate()
            val frame = capture.submit(revision) { _, _ -> 0x123456 }
            val rectangle = RfbRectangle(0, 0, 1, 1)
            val failure = IllegalStateException("Codec fault after processing input")
            VncEncodingSession {
                object : Deflater() {
                    override fun deflate(output: ByteArray, offset: Int, length: Int, flush: Int): Int {
                        super.deflate(output, offset, length, flush)
                        throw failure
                    }
                }
            }.use { failedPeer ->
                assertSame(failure, assertFailsWith<IllegalStateException> { capture.encodeZrle(failedPeer, frame) })
                val fresh = capture.submit(revision) { _, _ -> 0x654321 }
                assertFailsWith<IllegalStateException> {
                    failedPeer.encode(capture.captureEncoder, fresh, rectangle, rgb888(), RfbEncoding.Raw)
                }
                VncEncodingSession().use { otherPeer ->
                    ZrleReader().use { decoder ->
                        assertContentEquals(bytes(0x65, 0x43, 0x21), decoder.read(capture.encodeZrle(otherPeer, fresh), 1, 1, 3))
                    }
                }
                assertSame(EncodingInputSettlement.Settled, capture.borrow().discard())
            }
        }
    }
}
