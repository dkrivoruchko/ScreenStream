package io.screenstream.capture.vnc.internal

import io.screenstream.capture.vnc.FramebufferSize
import io.screenstream.capture.vnc.UpdateRect
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.BitSet

/**
 * A set bit covers the whole visible part of a 64 × 64 block unless it has a row mask.
 * Outside the grid's right and bottom edges all pixels are implicitly absent.
 */
internal class PixelRegion(val size: FramebufferSize) {
    private val columns = (size.width + BLOCK - 1) / BLOCK
    private val count = columns * ((size.height + BLOCK - 1) / BLOCK)
    private val occupied = BitSet(count)
    private val partial = HashMap<Int, LongArray>()
    val isEmpty: Boolean get() = occupied.isEmpty
    val isFull: Boolean get() = partial.isEmpty() && occupied.nextClearBit(0) == count

    fun sharesBlockWith(other: PixelRegion): Boolean = occupied.intersects(other.occupied)

    fun fill() {
        occupied.set(0, count)
        partial.clear()
    }

    fun add(rect: UpdateRect) {
        val right = minOf(rect.x + rect.width, size.width)
        val bottom = minOf(rect.y + rect.height, size.height)
        if (right <= rect.x || bottom <= rect.y) return
        if (rect.x == 0 && rect.y == 0 && right == size.width && bottom == size.height) {
            fill()
            return
        }
        for (blockY in rect.y / BLOCK..(bottom - 1) / BLOCK) {
            val top = blockY * BLOCK
            val height = minOf(BLOCK, size.height - top)
            val firstRow = maxOf(0, rect.y - top)
            val endRow = minOf(height, bottom - top)
            for (blockX in rect.x / BLOCK..(right - 1) / BLOCK) {
                val index = blockY * columns + blockX
                val left = blockX * BLOCK
                val mask = (-1L shl maxOf(0, rect.x - left)) and lowBits(minOf(BLOCK, right - left))
                val full = lowBits(minOf(BLOCK, size.width - left))
                if (mask == full && firstRow == 0 && endRow == height) {
                    occupied.set(index)
                    partial.remove(index)
                } else if (!occupied[index] || partial.containsKey(index)) {
                    occupied.set(index)
                    val rows = partial.getOrPut(index) { LongArray(height) }
                    for (row in firstRow until endRow) rows[row] = rows[row] or mask
                    if (rows.all { it == full }) partial.remove(index)
                }
            }
        }
    }

    /** Merge whole changed blocks from a single comparison shared by all viewers. */
    fun markChanged(changes: BitSet) {
        occupied.or(changes)
        if (partial.isNotEmpty()) partial.keys.removeAll { changes[it] }
    }

    /** Restore a reservation without disturbing requests or changes made during delivery. */
    fun add(other: PixelRegion) {
        if (partial.isEmpty() && other.partial.isEmpty()) {
            occupied.or(other.occupied)
            return
        }
        other.forEachBlock { index ->
            val source = other.partial[index]
            val target = partial[index]
            if (source == null) {
                partial.remove(index)
            } else if (!occupied[index]) {
                partial[index] = source.copyOf()
            } else if (target != null) {
                for (row in source.indices) target[row] = target[row] or source[row]
                val full = fullMask(index)
                if (target.all { it == full }) partial.remove(index)
            }
            occupied.set(index)
        }
    }

    /** Move only dirty pixels covered by [requests] into an independent reservation. */
    fun takeRequested(requests: PixelRegion): PixelRegion? {
        if (!sharesBlockWith(requests)) return null
        val result = PixelRegion(size)
        if (partial.isEmpty() && requests.partial.isEmpty()) {
            result.occupied.or(occupied)
            result.occupied.and(requests.occupied)
            occupied.andNot(result.occupied)
            return result
        }
        requests.forEachBlock { index ->
            if (!occupied[index]) return@forEachBlock
            val requested = requests.partial[index]
            if (requested == null) {
                result.occupied.set(index)
                partial.remove(index)?.let { result.partial[index] = it }
                occupied.clear(index)
            } else {
                val dirty = partial[index] ?: fullMask(index).let { full -> LongArray(requested.size) { full } }
                val selected = LongArray(requested.size)
                var selectedBits = 0L
                var remainingBits = 0L
                for (row in requested.indices) {
                    val taken = requested[row] and dirty[row]
                    val kept = dirty[row] and requested[row].inv()
                    selected[row] = taken
                    dirty[row] = kept
                    selectedBits = selectedBits or taken
                    remainingBits = remainingBits or kept
                }
                if (selectedBits != 0L) {
                    result.occupied.set(index)
                    result.partial[index] = selected
                    if (remainingBits == 0L) {
                        partial.remove(index)
                        occupied.clear(index)
                    } else {
                        partial[index] = dirty
                    }
                }
            }
        }
        return result.takeUnless { it.isEmpty }
    }

    /**
     * Merge matching horizontal spans across rows, splitting at the ZRLE size limit.
     * Return an empty list on cancellation. Only U16 overflow returns null and warrants
     * trying a less fragmented plan covering the entire requested mask.
     */
    fun rectangles(zrle: Boolean, cancelled: () -> Boolean): List<Rectangle>? {
        if (cancelled()) return emptyList()
        val full = isFull
        if (full && (!zrle || size.height <= MAX_ZRLE_PIXELS / size.width)) {
            return listOf(Rectangle(0, 0, size.width, size.height))
        }

        val plan = RectanglePlan(size.width, zrle)
        var firstBlock = occupied.nextSetBit(0)
        while (firstBlock >= 0) {
            if (cancelled()) return emptyList()
            val blockRow = firstBlock / columns
            val endBlock = (blockRow + 1) * columns
            val top = blockRow * BLOCK
            val bottom = minOf(top + BLOCK, size.height)
            val fits = when {
                full -> plan.append(0, size.width, top, bottom - top)
                hasPartialBlock(firstBlock, endBlock) -> appendMaskedRows(plan, firstBlock, endBlock, top, bottom)
                else -> appendWholeBlocks(plan, firstBlock, endBlock, top, bottom - top)
            }
            if (!fits) return null
            firstBlock = occupied.nextSetBit(endBlock)
        }
        return plan.rectangles
    }

    private fun hasPartialBlock(first: Int, end: Int): Boolean {
        if (partial.isEmpty()) return false
        var index = first
        while (index in 0 until end) {
            if (partial.containsKey(index)) return true
            index = occupied.nextSetBit(index + 1)
        }
        return false
    }

    private fun appendWholeBlocks(plan: RectanglePlan, first: Int, end: Int, top: Int, height: Int): Boolean {
        val rowStart = end - columns
        var index = first
        while (index in 0 until end) {
            // A continuous run of bits can wrap into the next block row.
            val limit = minOf(occupied.nextClearBit(index), end)
            val left = (index - rowStart) * BLOCK
            val right = minOf((limit - rowStart) * BLOCK, size.width)
            if (!plan.append(left, right, top, height)) return false
            if (limit == end) break
            index = occupied.nextSetBit(limit)
        }
        return true
    }

    private fun appendMaskedRows(plan: RectanglePlan, first: Int, end: Int, top: Int, bottom: Int): Boolean {
        val rowStart = end - columns
        // Look up each occupied block once. Null still means its whole visible part.
        val masks = arrayOfNulls<LongArray>(occupied.previousSetBit(end - 1) - first + 1)
        var block = first
        while (block in 0 until end) {
            masks[block - first] = partial[block]
            block = occupied.nextSetBit(block + 1)
        }
        for (y in top until bottom) {
            var left = -1
            var right = -1
            var index = first
            while (index in 0 until end) {
                val blockLeft = (index - rowStart) * BLOCK
                var bits = masks[index - first]?.get(y - top) ?: lowBits(minOf(BLOCK, size.width - blockLeft))
                while (bits != 0L) {
                    val start = bits.countTrailingZeroBits()
                    val limit = start + (bits ushr start).inv().countTrailingZeroBits()
                    if (blockLeft + start != right) {
                        if (left >= 0 && !plan.append(left, right, y, 1)) return false
                        left = blockLeft + start
                    }
                    right = blockLeft + limit
                    bits = bits and lowBits(limit).inv()
                }
                index = occupied.nextSetBit(index + 1)
            }
            if (left >= 0 && !plan.append(left, right, y, 1)) return false
        }
        return true
    }

    private class RectanglePlan(private val widthPx: Int, private val zrle: Boolean) {
        val rectangles = ArrayList<Rectangle>()
        private var lastByLeft: IntArray? = null

        fun append(left: Int, right: Int, top: Int, height: Int): Boolean {
            val width = right - left
            val above = lastByLeft?.let { rectangles.getOrNull(it[left] - 1) } ?: rectangles.singleOrNull()
            if (above != null && above.x == left && above.y + above.height == top && above.width == width &&
                (!zrle || above.height + height <= MAX_ZRLE_PIXELS / width)
            ) {
                above.height += height
                return true
            }
            if (rectangles.size == MAX_RECTANGLES) return false
            // A single span can extend over many rows without a framebuffer-wide index.
            if (rectangles.size == 1) lastByLeft = IntArray(widthPx).also { it[rectangles[0].x] = 1 }
            rectangles.add(Rectangle(left, top, width, height))
            lastByLeft?.set(left, rectangles.size)
            return true
        }
    }

    private fun fullMask(index: Int): Long = lowBits(minOf(BLOCK, size.width - index % columns * BLOCK))

    private inline fun forEachBlock(action: (Int) -> Unit) {
        var index = occupied.nextSetBit(0)
        while (index >= 0) {
            action(index)
            index = occupied.nextSetBit(index + 1)
        }
    }

    internal class Rectangle(val x: Int, val y: Int, val width: Int, var height: Int)

    companion object {
        private const val BLOCK = 64
        private const val MAX_RECTANGLES = 65535

        // At most 16 MiB of pixel data leaves room for tile and zlib overhead in noVNC's 40 MiB receive queue.
        private const val MAX_ZRLE_PIXELS = 4 * 1024 * 1024

        private fun lowBits(length: Int): Long = -1L ushr (64 - length)

        /** Compare tightly packed RGBA rows without changing either shared buffer's state. */
        fun compare(size: FramebufferSize, previous: ByteBuffer, candidate: ByteBuffer): BitSet {
            val before = previous.duplicate().order(ByteOrder.nativeOrder())
            val after = candidate.duplicate().order(ByteOrder.nativeOrder())
            before.clear()
            after.clear()

            fun rowDiffers(start: Int, bytes: Int): Boolean {
                val end = start + bytes
                var offset = start
                while (end - offset >= Long.SIZE_BYTES) {
                    if (before.getLong(offset) != after.getLong(offset)) return true
                    offset += Long.SIZE_BYTES
                }
                // An odd-width span ends with one RGBA pixel.
                return offset < end && before.getInt(offset) != after.getInt(offset)
            }

            val changed = BitSet()
            val columns = (size.width + BLOCK - 1) / BLOCK
            var top = 0
            var base = 0
            while (top < size.height) {
                val bottom = minOf(top + BLOCK, size.height)
                var remaining = columns
                // Scan contiguous rows, skipping each block after its first difference.
                for (row in top until bottom) {
                    var left = 0
                    var index = base
                    while (left < size.width) {
                        if (!changed[index]) {
                            val bytes = minOf(BLOCK, size.width - left) * 4
                            val offset = (row * size.width + left) * 4
                            if (rowDiffers(offset, bytes)) {
                                changed.set(index)
                                remaining--
                            }
                        }
                        index++
                        left += BLOCK
                    }
                    if (remaining == 0) break
                }
                top = bottom
                base += columns
            }
            return changed
        }
    }
}
