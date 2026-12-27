package io.screenstream.capture.vnc.output

import io.screenstream.capture.vnc.internal.OutputBlockPool
import io.screenstream.capture.vnc.internal.UpdateOutput
import io.screenstream.capture.vnc.rfb.RfbDecoder.Companion.readBytes
import java.util.Random
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal object CompressedOutputChecks {
    fun checkCompressedOutput(remaining: Int, direct: Boolean) {
        val output = UpdateOutput(OutputBlockPool())
        val stream = if (direct) Deflater(Deflater.BEST_SPEED) else CheckingHeapDeflater()
        fun flush() {
            if (stream is CheckingHeapDeflater) stream.flushTo(output) else output.flush(stream)
        }

        val reader = Inflater()
        try {
            val first = ByteArray(511).also { Random(4321).nextBytes(it) }
            val second = ByteArray(150_000).also { Random(1122).nextBytes(it) }
            val block = output.writable(1)
            val prefix = block.capacity() - remaining
            block.position(prefix)
            // Hand zlib pending data directly so the first flush starts at the exact boundary.
            stream.setInput(first)
            flush()
            val boundary = output.byteCount.toInt()
            output.compress(stream, second, second.size)
            flush()
            val ready = output.seal()
            assertTrue(ready.buffers.all { it.isDirect == direct })
            val wire = ready.readBytes()
            fun read(from: Int, end: Int, expected: ByteArray) {
                reader.setInput(wire, from, end - from)
                val decoded = ByteArray(expected.size + 1)
                var position = 0
                while (!reader.needsInput()) {
                    val count = reader.inflate(decoded, position, decoded.size - position)
                    check(count > 0 || reader.needsInput())
                    position += count
                }
                assertFalse(reader.finished())
                assertEquals(expected.size, position)
                assertContentEquals(expected, decoded.copyOf(position))
            }
            read(prefix, boundary, first)
            read(boundary, wire.size, second)
        } finally {
            stream.end()
            reader.end()
            output.release()
        }
    }

    private class CheckingHeapDeflater : Deflater(BEST_SPEED) {
        private var flushing = false
        private var drained = false

        fun flushTo(output: UpdateOutput) {
            flushing = true
            drained = false
            output.flush(this)
            assertTrue(drained, "A full output buffer requires another flush")
            flushing = false
        }

        override fun deflate(buffer: ByteArray, offset: Int, length: Int, flush: Int): Int {
            if (flushing) {
                assertEquals(SYNC_FLUSH, flush)
                assertTrue(length > 6, "Leave room for the sync marker on every attempt")
            }
            val count = super.deflate(buffer, offset, length, flush)
            if (flushing) drained = count < length
            return count
        }
    }
}
