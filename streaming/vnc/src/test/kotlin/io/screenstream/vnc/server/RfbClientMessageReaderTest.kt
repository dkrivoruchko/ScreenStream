package io.screenstream.vnc.server

import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import io.screenstream.capture.vnc.DeliveryOutcome
import io.screenstream.capture.vnc.FramebufferSize
import io.screenstream.capture.vnc.PixelEncoding
import io.screenstream.capture.vnc.PixelFormat
import io.screenstream.capture.vnc.PollResult
import io.screenstream.capture.vnc.Viewer
import io.screenstream.capture.vnc.VncEncoder
import io.screenstream.capture.vnc.VncLogo
import io.screenstream.capture.vnc.WriteResult
import java.nio.ByteBuffer
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class RfbClientMessageReaderTest {
    private val request = wire("03 00 0000 0000 0001 0001")
    private val format = wire("00 abcdef 20 1f ff 01 ffff 00ff 007f 0f 07 00 abcdef")
    private val viewer = mockk<Viewer>()
    private val reader = RfbClientMessageReader(viewer)

    @Test
    fun fragmentedMessagesDispatchCompleteFieldsInWireOrder() {
        val events = mutableListOf<String>()
        every { viewer.setPixelFormat(PixelFormat(32, 31, true, true, 65535, 255, 127, 15, 7, 0)) } answers {
            events.add("format")
            true
        }
        every { viewer.setEncodings(any()) } answers { events.add("encodings") }
        every { viewer.request(match { it.x == 32769 && it.y == 65534 && it.width == 65535 && it.height == 36864 }, true) } answers {
            events.add("request")
        }

        for (message in listOf(
            wire("04 01 abcd 0000ff0d"), wire("05 02 1234 abcd"), wire("06 abcdef 00000000"),
            format, wire("02 ab 0001"), wire("00000010"), wire("03 ff 8001 fffe ffff 9000"),
        )) {
            val input = ByteBuffer.wrap(byteArrayOf(-1) + message)
            input.position(1)
            val before = events.size
            for (length in message.indices) {
                input.limit(1 + length)
                assertFalse(reader.read(input))
                assertEquals(1, input.position())
                assertEquals(before, events.size)
            }
            input.limit(input.capacity())
            assertTrue(reader.read(input))
            assertFalse(input.hasRemaining())
        }
        assertEquals(listOf("format", "encodings", "request"), events)
    }

    @Test
    fun fragmentedClipboardHidesEmbeddedRequestsButLeavesTheNextRequestUnread() {
        every { viewer.request(any(), false) } just runs
        reader.consume(wire("06 abcdef 0000000a"))
        reader.consume(request.copyOf(3))
        val tail = ByteBuffer.wrap(request.copyOfRange(3, request.size) + request)
        assertTrue(reader.read(tail))
        assertEquals(7, tail.position())
        verify(exactly = 0) { viewer.request(any(), any()) }
        assertTrue(reader.read(tail))
        assertFalse(tail.hasRemaining())
        verify(exactly = 1) { viewer.request(any(), false) }
    }

    @Test
    fun unsignedClipboardLengthKeepsDiscardingAcrossShortBuffers() {
        reader.consume(wire("06 000000 ffffffff"))
        reader.consume(request)
        assertFalse(reader.read(ByteBuffer.allocate(0)))
        reader.consume(wire("ff 00 01"))
        verify(exactly = 0) { viewer.request(any(), any()) }
    }

    @Test
    fun rejectedFormatIsConsumedButAnUnknownMessageIsLeftInPlace() {
        every { viewer.setPixelFormat(any()) } returns false
        val input = ByteBuffer.wrap(format + byteArrayOf(-1) + request)
        assertFalse(reader.read(input))
        assertEquals(format.size, input.position())
        assertFailsWith<IllegalArgumentException> { reader.read(input) }
        assertEquals(format.size, input.position())
        verify(exactly = 0) { viewer.request(any(), any()) }
    }

    @Test
    fun largeEncodingListPublishesOnceAndLeavesTheNextRequestUnread() {
        every { viewer.setEncodings(any()) } just runs
        reader.consume(wire("02 00 ffff"))
        val block = ByteArray(1024 * Int.SIZE_BYTES)
        repeat(63) { reader.consume(block) }
        val completeBytes = 1022 * Int.SIZE_BYTES
        val tail = ByteBuffer.wrap(ByteArray(completeBytes) + wire("00000010") + request)
        tail.limit(completeBytes + 3)
        assertTrue(reader.read(tail))
        assertEquals(completeBytes, tail.position())
        assertFalse(reader.read(tail))
        assertEquals(completeBytes, tail.position())
        verify(exactly = 0) { viewer.setEncodings(any()) }

        tail.limit(tail.capacity())
        assertTrue(reader.read(tail))
        assertEquals(request.size, tail.remaining())
        verify(exactly = 1) { viewer.setEncodings(any()) }
    }

    @Test
    fun fragmentedEncodingsPreserveWireOrderAndAnEmptyListRestoresRaw() = withEncoder {
        input.consume(request)
        claim(PixelEncoding.Raw) {
            input.consume(request)
            input.consume(wire("02 00 0003"))
            input.consume(wire("12345678 00000010"))
        }
        // Completing the list cancels the next pending Raw update and restores its request.
        claim(PixelEncoding.Raw, DeliveryOutcome.Cancelled) { input.consume(wire("00000000")) }
        claim(PixelEncoding.ZRLE)
        input.consume(wire("02 00 0000"))
        input.consume(request)
        claim(PixelEncoding.Raw)
    }

    @Test
    fun desktopSizeRenegotiationCancelsAnUncommittedUpdate() = withEncoder {
        input.consume(request)
        claim(PixelEncoding.Raw, DeliveryOutcome.Cancelled) {
            input.consume(wire("02 00 0001"))
            input.consume(wire("ffffff21"))
        }
        claim(PixelEncoding.Raw)
    }

    private fun wire(hex: String): ByteArray = hex.replace(" ", "").hexToByteArray()

    private fun RfbClientMessageReader.consume(bytes: ByteArray) {
        val input = ByteBuffer.wrap(bytes)
        assertTrue(read(input))
        assertFalse(input.hasRemaining())
    }

    private fun withEncoder(test: Client.() -> Unit) {
        val logo = VncLogo(1, 1, intArrayOf(0xffff0000.toInt()), 0xff0000ff.toInt())
        VncEncoder(1, logo).use { encoder ->
            val ready = Semaphore(0)
            encoder.openViewer(FramebufferSize(1, 1)) { ready.release() }.use { Client(it, ready).test() }
        }
    }

    private class Client(private val viewer: Viewer, private val ready: Semaphore) {
        val input = RfbClientMessageReader(viewer)

        fun claim(encoding: PixelEncoding, expected: DeliveryOutcome = DeliveryOutcome.Sent, beforeWrite: () -> Unit = {}) {
            val update = awaitClaim()
            var outcome = DeliveryOutcome.Failed
            try {
                assertEquals(encoding, update.pixelEncoding)
                beforeWrite()
                outcome = when (val write = update.beginWrite()) {
                    WriteResult.Cancelled -> DeliveryOutcome.Cancelled
                    is WriteResult.Ready -> {
                        write.buffers.forEach { it.position(it.limit()) }
                        DeliveryOutcome.Sent
                    }
                }
                assertEquals(expected, outcome)
            } finally {
                update.finish(outcome)
            }
        }

        private fun awaitClaim(): PollResult.Prepared {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (true) {
                when (val result = viewer.poll()) {
                    is PollResult.Prepared -> return result
                    is PollResult.Closed -> error("Viewer closed with ${result.reason}")
                    PollResult.Wait -> assertTrue(ready.tryAcquire(deadline - System.nanoTime(), TimeUnit.NANOSECONDS), "No update")
                }
            }
        }
    }
}
