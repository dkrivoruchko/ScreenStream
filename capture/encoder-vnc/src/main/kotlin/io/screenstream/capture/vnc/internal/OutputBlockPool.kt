package io.screenstream.capture.vnc.internal

import android.os.Build
import androidx.annotation.RequiresApi
import java.nio.ByteBuffer
import java.util.zip.Deflater

/** The encoder caches up to 12 MiB of idle blocks across viewers. In-flight updates use additional memory. */
internal class OutputBlockPool {
    private val allocator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) DirectAllocator() else HeapAllocator()
    private val idle = ArrayDeque<ByteBuffer>()
    private var cacheReturns = false

    fun acquire(): ByteBuffer = synchronized(idle) { idle.removeLastOrNull() } ?: allocator.allocate()

    fun release(buffers: List<ByteBuffer>) {
        synchronized(idle) {
            if (!cacheReturns) return
            for (buffer in buffers) {
                if (idle.size >= MAX_IDLE_BLOCKS) break
                buffer.clear()
                idle.addLast(buffer)
            }
        }
    }

    // A worker or writer can return blocks after the last viewer has left.
    fun setCaching(enabled: Boolean) {
        synchronized(idle) {
            cacheReturns = enabled
            if (!enabled) idle.clear()
        }
    }

    fun deflate(stream: Deflater, output: ByteBuffer, flush: Int): Int = allocator.deflate(stream, output, flush)

    private interface Allocator {
        fun allocate(): ByteBuffer
        fun deflate(stream: Deflater, output: ByteBuffer, flush: Int): Int
    }

    private class HeapAllocator : Allocator {
        override fun allocate(): ByteBuffer = ByteBuffer.allocate(BLOCK_BYTES)

        override fun deflate(stream: Deflater, output: ByteBuffer, flush: Int): Int {
            val count = stream.deflate(output.array(), output.position(), output.remaining(), flush)
            output.position(output.position() + count)
            return count
        }
    }

    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    private class DirectAllocator : Allocator {
        override fun allocate(): ByteBuffer = ByteBuffer.allocateDirect(BLOCK_BYTES)

        override fun deflate(stream: Deflater, output: ByteBuffer, flush: Int): Int = stream.deflate(output, flush)
    }

    private companion object {
        const val BLOCK_BYTES = 64 * 1024
        const val MAX_IDLE_BLOCKS = 12 * 1024 * 1024 / BLOCK_BYTES
    }
}
