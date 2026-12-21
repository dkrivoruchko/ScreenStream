package io.screenstream.capture.vnc.internal

import io.screenstream.capture.vnc.WriteResult
import java.nio.ByteBuffer
import java.util.zip.Deflater

/** One worker owns these writable blocks until they are handed off to a single lease. */
internal class UpdateOutput(private val pool: OutputBlockPool) {
    private val blocks = ArrayList<ByteBuffer>()
    private var precedingBytes = 0L
    val byteCount: Long get() = precedingBytes + blocks.last().position()

    fun writable(minimum: Int): ByteBuffer {
        val current = blocks.lastOrNull()
        if (current != null) {
            if (current.remaining() >= minimum) return current
            precedingBytes += current.position()
        }
        return pool.acquire().also { blocks.add(it) }
    }

    fun copy(source: ByteBuffer, offset: Int, length: Int) {
        val end = offset + length
        source.limit(end)
        source.position(offset)
        var cursor = offset
        while (cursor < end) {
            val output = writable(1)
            cursor += minOf(output.remaining(), end - cursor)
            source.limit(cursor)
            output.put(source)
        }
    }

    fun compress(stream: Deflater, bytes: ByteArray, length: Int) {
        stream.setInput(bytes, 0, length)
        while (!stream.needsInput()) {
            val written = pool.deflate(stream, writable(1), Deflater.NO_FLUSH)
            check(written > 0 || stream.needsInput())
        }
    }

    fun flush(stream: Deflater) {
        // A full block may have consumed only part of the sync marker. Give zlib >6 bytes on every retry.
        do {
            val block = writable(7)
            pool.deflate(stream, block, Deflater.SYNC_FLUSH)
        } while (!block.hasRemaining())
    }

    fun seal(): WriteResult.Ready {
        val buffers = ArrayList<ByteBuffer>(blocks.size)
        for (block in blocks) {
            if (block.position() == 0) continue
            block.flip()
            // A read-only view still allows clear(). Bound its capacity to keep stale bytes out of reach.
            val range = if (block.limit() == block.capacity()) block else block.slice()
            buffers.add(range.asReadOnlyBuffer())
        }
        return WriteResult.Ready(buffers)
    }

    fun release() {
        pool.release(blocks)
        blocks.clear()
    }
}
