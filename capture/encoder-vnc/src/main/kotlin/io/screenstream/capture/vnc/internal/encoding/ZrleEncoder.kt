package io.screenstream.capture.vnc.internal.encoding

import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.vnc.RfbRectangle
import io.screenstream.capture.vnc.RfbTrueColorPixelFormat
import java.nio.ByteBuffer
import java.util.zip.Deflater

/** An ordered stream with reusable tile input and compression output storage. */
internal class ZrleEncoder(createDeflater: () -> Deflater) {
    private val inputBuffer = ByteArray(4 * MAX_TILE_BYTE_COUNT)
    private val compressedChunk = ByteArray(OUTPUT_CHUNK_BYTE_COUNT)
    private val deflater = createDeflater()

    fun encode(
        rgba: ByteBuffer,
        frameWidthPx: Int,
        rectangle: RfbRectangle,
        pixelFormat: RfbTrueColorPixelFormat,
        beforeFirstInput: () -> Unit,
    ): ByteArray {
        val tilesAcross = (rectangle.width + TILE_EDGE_PX - 1) / TILE_EDGE_PX
        val tilesDown = (rectangle.height + TILE_EDGE_PX - 1) / TILE_EDGE_PX
        val compactBytesPerPixel = pixelFormat.compactBytesPerPixel
        val maxUncompressedByteCount =
            rectangle.width.toLong() * rectangle.height * compactBytesPerPixel + tilesAcross.toLong() * tilesDown
        // Bound the payload, including the prefix, zlib overhead and one flush.
        val maxPayloadByteCount = minOf(
            Int.MAX_VALUE.toLong(),
            LENGTH_PREFIX_BYTE_COUNT + maxUncompressedByteCount + maxUncompressedByteCount / 8 + compressedChunk.size,
        ).toInt()
        val payload = Payload(maxPayloadByteCount)
        val rightExclusive = rectangle.x + rectangle.width
        val bottomExclusive = rectangle.y + rectangle.height
        var inputByteCount = 0
        var beforeInput: (() -> Unit)? = beforeFirstInput
        for (y in rectangle.y..<bottomExclusive step TILE_EDGE_PX) {
            val height = minOf(TILE_EDGE_PX, bottomExclusive - y)
            for (x in rectangle.x..<rightExclusive step TILE_EDGE_PX) {
                val width = minOf(TILE_EDGE_PX, rightExclusive - x)
                val maxTileByteCount = 1 + width * height * compactBytesPerPixel
                if (maxTileByteCount > inputBuffer.size - inputByteCount) {
                    deflateInput(inputByteCount, payload, beforeInput)
                    beforeInput = null
                    inputByteCount = 0
                }
                inputByteCount += encodeTile(rgba, frameWidthPx, pixelFormat, x, y, width, height, inputByteCount)
            }
        }
        deflateInput(inputByteCount, payload, beforeInput)
        do {
            val compressedByteCount = deflater.deflate(compressedChunk, 0, compressedChunk.size, Deflater.SYNC_FLUSH)
            payload.append(compressedChunk, compressedByteCount)
        } while (compressedByteCount == compressedChunk.size)
        return payload.finish()
    }

    fun close() = deflater.end()

    private fun encodeTile(
        rgba: ByteBuffer,
        frameWidthPx: Int,
        pixelFormat: RfbTrueColorPixelFormat,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        tileStart: Int,
    ): Int {
        val rgbaBytesPerPixel = Rgba8888Layout.BYTES_PER_PIXEL
        val firstPixel = pixelFormat.packPixel(rgba, (y * frameWidthPx + x) * rgbaBytesPerPixel)
        val compactBytesPerPixel = pixelFormat.compactBytesPerPixel
        val compactPixelShift = pixelFormat.compactPixelShift
        val firstCompactPixel = firstPixel ushr compactPixelShift
        val firstPixelOffset = tileStart + 1
        pixelFormat.writePixel(inputBuffer, firstPixelOffset, firstCompactPixel, compactBytesPerPixel)

        var solid = true
        var tileOffset = firstPixelOffset + compactBytesPerPixel
        for (row in y..<y + height) {
            val startX = if (row == y) x + 1 else x
            var sourceOffset = (row * frameWidthPx + startX) * rgbaBytesPerPixel
            repeat(x + width - startX) {
                val pixel = pixelFormat.packPixel(rgba, sourceOffset)
                if (solid && pixel != firstPixel) {
                    // The earlier pixels are already known to have the same packed value.
                    var prefixOffset = firstPixelOffset + compactBytesPerPixel
                    while (prefixOffset < tileOffset) {
                        pixelFormat.writePixel(inputBuffer, prefixOffset, firstCompactPixel, compactBytesPerPixel)
                        prefixOffset += compactBytesPerPixel
                    }
                    solid = false
                }
                if (!solid) {
                    pixelFormat.writePixel(inputBuffer, tileOffset, pixel ushr compactPixelShift, compactBytesPerPixel)
                }
                sourceOffset += rgbaBytesPerPixel
                tileOffset += compactBytesPerPixel
            }
        }
        inputBuffer[tileStart] = if (solid) SOLID_TILE else RAW_TILE
        return if (solid) 1 + compactBytesPerPixel else tileOffset - tileStart
    }

    private fun deflateInput(inputByteCount: Int, payload: Payload, beforeInput: (() -> Unit)?) {
        beforeInput?.invoke()
        check(deflater.needsInput()) { "ZRLE compressor retained previous input" }
        deflater.setInput(inputBuffer, 0, inputByteCount)
        while (!deflater.needsInput()) {
            val previousBytesRead = deflater.bytesRead
            val compressedByteCount = deflater.deflate(compressedChunk, 0, compressedChunk.size, Deflater.NO_FLUSH)
            check(compressedByteCount > 0 || deflater.bytesRead > previousBytesRead) { "ZRLE compressor made no progress" }
            payload.append(compressedChunk, compressedByteCount)
        }
    }

    private class Payload(private val maxByteCount: Int) {
        private val firstChunk = ByteArray(minOf(maxByteCount - LENGTH_PREFIX_BYTE_COUNT, 512))
        private var overflowChunks: MutableList<ByteArray>? = null
        private var tail = firstChunk
        private var tailByteCount = 0
        private var byteCount = LENGTH_PREFIX_BYTE_COUNT

        fun append(chunk: ByteArray, chunkByteCount: Int) {
            if (chunkByteCount == 0) return
            check(chunkByteCount in 1..maxByteCount - byteCount) { "ZRLE rectangle exceeds its payload limit" }
            var sourceOffset = 0
            while (sourceOffset < chunkByteCount) {
                if (tailByteCount == tail.size) {
                    tail = ByteArray(minOf(maxByteCount - byteCount, OUTPUT_CHUNK_BYTE_COUNT))
                    val chunks = overflowChunks ?: ArrayList<ByteArray>().also { overflowChunks = it }
                    chunks.add(tail)
                    tailByteCount = 0
                }
                val copyByteCount = minOf(chunkByteCount - sourceOffset, tail.size - tailByteCount)
                val sourceEnd = sourceOffset + copyByteCount
                chunk.copyInto(tail, destinationOffset = tailByteCount, startIndex = sourceOffset, endIndex = sourceEnd)
                tailByteCount += copyByteCount
                byteCount += copyByteCount
                sourceOffset = sourceEnd
            }
        }

        fun finish(): ByteArray {
            val payload = ByteArray(byteCount)
            val bodyByteCount = byteCount - LENGTH_PREFIX_BYTE_COUNT
            ByteBuffer.wrap(payload).putInt(bodyByteCount)
            val firstChunkByteCount = minOf(firstChunk.size, bodyByteCount)
            firstChunk.copyInto(payload, destinationOffset = LENGTH_PREFIX_BYTE_COUNT, endIndex = firstChunkByteCount)
            var destinationOffset = LENGTH_PREFIX_BYTE_COUNT + firstChunkByteCount
            overflowChunks?.forEach { chunk ->
                val copyByteCount = minOf(chunk.size, byteCount - destinationOffset)
                chunk.copyInto(payload, destinationOffset = destinationOffset, endIndex = copyByteCount)
                destinationOffset += copyByteCount
            }
            return payload
        }
    }

    private companion object {
        const val TILE_EDGE_PX = 64
        const val MAX_TILE_BYTE_COUNT = 1 + TILE_EDGE_PX * TILE_EDGE_PX * Int.SIZE_BYTES
        const val OUTPUT_CHUNK_BYTE_COUNT = 8 * 1024
        const val LENGTH_PREFIX_BYTE_COUNT = Int.SIZE_BYTES
        const val RAW_TILE: Byte = 0
        const val SOLID_TILE: Byte = 1
    }
}
