package io.screenstream.capture.jpeg.internal.storage

import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer

/**
 * Reusable storage for one encode attempt. Closing ends writes, but only [markReady] permits
 * readers to copy the first [byteCount] bytes. Check [failure] even if compression succeeded.
 * [discard] abandons the attempt while keeping the allocated blocks for reuse.
 */
internal class JpegBlocks : OutputStream() {
    internal enum class Failure { ResourceExhausted, InternalFailure }
    private enum class State { Idle, Open, Closed, Ready }

    private val blocks = ArrayList<ByteArray>()
    private var state = State.Idle
    internal val blockCount: Int get() = blocks.size

    internal var byteCount: Int = 0
        private set

    internal var failure: Failure? = null
        private set

    internal var cause: Throwable? = null
        private set

    internal fun open() {
        check(state == State.Idle || state == State.Ready)
        reset(State.Open)
    }

    override fun write(value: Int) {
        requireWritable()
        val written = append(1) { block, blockOffset, _, _ -> block[blockOffset] = value.toByte() }
        if (!written) throw checkNotNull(cause)
    }

    override fun write(source: ByteArray, offset: Int, length: Int) {
        requireWritable()
        if (offset < 0 || length < 0 || offset > source.size - length) {
            throwInternalFailure(IndexOutOfBoundsException("Invalid JPEG source range"))
        }
        val written = append(length) { block, blockOffset, chunkSize, bytesCopied ->
            System.arraycopy(source, offset + bytesCopied, block, blockOffset, chunkSize)
        }
        if (!written) throw checkNotNull(cause)
    }

    /**
     * Copy [view] synchronously because native code can free the segment on return.
     * Returns `false` only if this write would exceed `Int.MAX_VALUE` total bytes or block
     * allocation runs out of memory. Invalid segments and all other failures throw.
     */
    internal fun copyNativeSegment(view: ByteBuffer, segmentByteCount: Int): Boolean {
        requireWritable()
        if (segmentByteCount !in 1..BLOCK_SIZE_BYTES || !view.isDirect || view.position() != 0 ||
            view.limit() != segmentByteCount || view.capacity() != segmentByteCount
        ) {
            throwInternalFailure(IllegalArgumentException("Invalid native JPEG segment"))
        }
        return append(segmentByteCount) { block, blockOffset, chunkSize, _ -> view.get(block, blockOffset, chunkSize) }
    }

    override fun flush() = requireWritable()

    override fun close() {
        check(state == State.Open || state == State.Closed)
        state = State.Closed
    }

    internal fun markReady() {
        check(state == State.Closed && failure == null && byteCount > 0)
        state = State.Ready
    }

    internal fun discard() {
        check(state == State.Open || state == State.Closed)
        reset(State.Idle)
    }

    internal fun copyTo(destination: ByteArray, offset: Int): Int {
        check(state == State.Ready)
        if (offset < 0 || offset > destination.size - byteCount) {
            throw IndexOutOfBoundsException("offset=$offset, byteCount=$byteCount, destinationSize=${destination.size}")
        }
        var bytesCopied = 0
        while (bytesCopied < byteCount) {
            val chunkSize = minOf(BLOCK_SIZE_BYTES, byteCount - bytesCopied)
            System.arraycopy(blocks[bytesCopied / BLOCK_SIZE_BYTES], 0, destination, offset + bytesCopied, chunkSize)
            bytesCopied += chunkSize
        }
        return byteCount
    }

    private fun reset(nextState: State) {
        byteCount = 0
        failure = null
        cause = null
        state = nextState
    }

    private fun requireWritable() {
        cause?.let { throw it }
        if (state == State.Closed) throwInternalFailure(IOException("JPEG stream is closed"))
        check(state == State.Open)
    }

    private inline fun append(length: Int, copyChunk: (ByteArray, Int, Int, Int) -> Unit): Boolean {
        if (length == 0) return true
        if (length > Int.MAX_VALUE - byteCount) {
            return recordResourceExhaustion(IOException("JPEG exceeds Int.MAX_VALUE bytes"))
        }
        val endOffset = byteCount + length
        // Reserve the whole write before copying. Subtract first so rounding up cannot overflow.
        val requiredBlockCount = 1 + (endOffset - 1) / BLOCK_SIZE_BYTES
        try {
            while (blocks.size < requiredBlockCount) blocks.add(ByteArray(BLOCK_SIZE_BYTES))
        } catch (error: OutOfMemoryError) {
            return recordResourceExhaustion(error)
        }

        var writeOffset = byteCount
        try {
            while (writeOffset < endOffset) {
                val blockOffset = writeOffset % BLOCK_SIZE_BYTES
                val chunkSize = minOf(BLOCK_SIZE_BYTES - blockOffset, endOffset - writeOffset)
                copyChunk(blocks[writeOffset / BLOCK_SIZE_BYTES], blockOffset, chunkSize, writeOffset - byteCount)
                writeOffset += chunkSize
            }
        } catch (error: Throwable) {
            throwInternalFailure(error)
        }
        byteCount = endOffset
        return true
    }

    private fun recordResourceExhaustion(error: Throwable): Boolean {
        failure = Failure.ResourceExhausted
        cause = error
        return false
    }

    private fun throwInternalFailure(error: Throwable): Nothing {
        failure = Failure.InternalFailure
        cause = error
        throw error
    }

    private companion object {
        private const val BLOCK_SIZE_BYTES = 65_536
    }
}
