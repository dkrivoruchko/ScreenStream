package io.screenstream.capture.vnc.testutil

import io.screenstream.capture.vnc.RfbEncoding
import io.screenstream.capture.vnc.RfbRectangle
import io.screenstream.capture.vnc.VncEncodingSession
import io.screenstream.capture.vnc.VncFrameInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.Deflater
import kotlin.test.assertContentEquals
import kotlin.test.assertNotNull

/** Holds an admitted public ZRLE call while the test changes capture state. */
internal class GatedZrleEncode(
    capture: CaptureFixture,
    frame: VncFrameInfo,
    rectangle: RfbRectangle = RfbRectangle(0, 0, capture.layout.widthPx, capture.layout.heightPx),
) : AutoCloseable {
    private val entered = CountDownLatch(1)
    private val resume = CountDownLatch(1)
    private val worker = Executors.newSingleThreadExecutor()

    // Gate creation before pixel packing. All assertions use the resulting payload or Engine callbacks.
    val peer = VncEncodingSession {
        entered.countDown()
        resume.awaitSignal()
        Deflater()
    }
    private val payload = worker.submit<ByteArray> {
        assertNotNull(peer.encode(capture.captureEncoder, frame, rectangle, rgb888(), RfbEncoding.Zrle))
    }

    fun awaitEntry() = entered.awaitSignal()

    fun finish(): ByteArray {
        resume.countDown()
        return payload.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }

    fun finishAndAssertSinglePixel(expected: ByteArray) {
        val payload = finish()
        ZrleReader().use { decoder ->
            assertContentEquals(expected, decoder.read(payload, 1, 1, 3))
        }
    }

    override fun close() {
        resume.countDown()
        try {
            worker.submit { peer.close() }.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } finally {
            worker.shutdownNow()
        }
    }
}
