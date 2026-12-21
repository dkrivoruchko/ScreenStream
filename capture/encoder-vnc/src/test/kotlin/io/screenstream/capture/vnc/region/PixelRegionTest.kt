package io.screenstream.capture.vnc.region

import io.screenstream.capture.vnc.FramebufferSize
import io.screenstream.capture.vnc.UpdateRect
import io.screenstream.capture.vnc.internal.PixelRegion
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.BitSet
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class PixelRegionTest {
    @Test
    fun clippedDemandAndRestoredReservationsMatchAPixelRaster() {
        val random = Random(0xdecafL)
        for (width in listOf(1, 63, 64, 65, 127, 129)) {
            val size = FramebufferSize(width, 129)
            val dirty = PixelRegion(size)
            val raster = BooleanArray(width * size.height)
            repeat(60) { step ->
                if (step % 13 == 0) {
                    dirty.fill()
                    raster.fill(true)
                }
                dirty.addToRaster(raster, random.nextRect(width))
                val requests = PixelRegion(size)
                val demand = BooleanArray(raster.size)
                repeat(3) { requests.addToRaster(demand, random.nextRect(width)) }
                val reservation = dirty.takeRequested(requests)
                val selected = BooleanArray(raster.size) { demand[it] && raster[it] }
                for (i in selected.indices) if (selected[i]) raster[i] = false
                if (selected.any { it }) {
                    checkNotNull(reservation).assertCoverage(selected)
                } else {
                    assertNull(reservation)
                }
                requests.assertCoverage(demand)
                dirty.assertCoverage(raster)
                if (reservation != null && step % 2 == 0) {
                    dirty.addToRaster(raster, random.nextRect(width))
                    dirty.add(reservation)
                    reservation.fill()
                    for (i in selected.indices) raster[i] = raster[i] || selected[i]
                    dirty.assertCoverage(raster)
                }
            }
        }
    }

    private fun PixelRegion.addToRaster(expected: BooleanArray, rect: UpdateRect) {
        add(rect)
        for (y in rect.y until minOf(size.height, rect.y + rect.height)) {
            for (x in rect.x until minOf(size.width, rect.x + rect.width)) expected[y * size.width + x] = true
        }
    }

    private fun Random.nextRect(width: Int) = UpdateRect(
        nextInt(width + 5), nextInt(134), nextInt(80), nextInt(80),
    )

    @Test
    fun changedBlocksPromotePartialRowsWithoutOverwritingPeerMasks() {
        val size = FramebufferSize(129, 65)
        val changed = BitSet().apply {
            set(2, 5) // Wrap from the short right block to the next block row.
        }
        val dirty = PixelRegion(size)
        val requests = PixelRegion(size)
        dirty.add(UpdateRect(63, 0, 1, 1))
        dirty.add(UpdateRect(128, 1, 1, 1))
        requests.add(UpdateRect(0, 0, 1, 1))
        assertNull(dirty.takeRequested(requests))
        dirty.markChanged(changed)
        val peer = PixelRegion(size).apply { markChanged(changed) }
        val expected = BooleanArray(129 * 65) { i -> (i % 129 == 128) xor (i / 129 == 64) }
        peer.assertCoverage(expected)
        expected[63] = true
        dirty.assertCoverage(expected)
        assertEquals(BitSet.valueOf(longArrayOf(28)), changed)
    }

    @Test
    fun wholeBlockIntersectionAndUnionRespectWordAndRowBoundaries() {
        val size = FramebufferSize(65 * 64, 65)
        val region = PixelRegion(size)
        region.add(UpdateRect(63 * 64, 0, 128, 64))
        region.add(UpdateRect(0, 64, 128, 1))
        region.add(UpdateRect(65535, 65535, 65535, 65535))
        region.add(UpdateRect(0, 0, 0, 64))
        val requests = PixelRegion(size).apply { add(UpdateRect(64 * 64, 0, 65535, 65535)) }
        val taken = checkNotNull(region.takeRequested(requests))
        val expected = BooleanArray(size.width * size.height) { i -> i / size.width < 64 && i % size.width >= 4096 }
        taken.assertCoverage(expected)
        for (i in expected.indices) {
            expected[i] = if (i / size.width == 64) i % size.width < 128 else i % size.width in 4032..4095
        }
        region.assertCoverage(expected)
        region.add(taken)
        for (i in expected.indices) if (i / size.width < 64 && i % size.width >= 4096) expected[i] = true
        region.assertCoverage(expected)
    }

    private fun PixelRegion.assertCoverage(expected: BooleanArray) {
        assertEquals(expected.none { it }, isEmpty)
        assertEquals(expected.all { it }, isFull)
        val seen = BooleanArray(expected.size)
        for (rect in checkNotNull(rectangles(zrle = false) { false })) {
            check(rect.width > 0 && rect.height > 0)
            check(rect.x >= 0 && rect.y >= 0 && rect.x + rect.width <= size.width && rect.y + rect.height <= size.height)
            for (y in rect.y until rect.y + rect.height) {
                for (x in rect.x until rect.x + rect.width) {
                    val i = y * size.width + x
                    check(!seen[i]) { "Overlap at ($x, $y)" }
                    seen[i] = true
                }
            }
        }
        assertContentEquals(expected, seen)
    }

    @Test
    fun exactComparisonIncludesBothLongHalvesAndEveryByteOfOddRowTails() {
        val size = FramebufferSize(131, 65)
        val length = size.width * size.height * 4
        val bytes = ByteArray(length).also { Random(987).nextBytes(it) }
        val before = ByteBuffer.allocateDirect(length + 3).apply { position(3) }.slice().order(ByteOrder.LITTLE_ENDIAN)
        val after = ByteBuffer.wrap(ByteArray(length + 1), 1, length).slice().order(ByteOrder.BIG_ENDIAN)
        before.put(bytes).limit(7).position(5)
        after.put(bytes).limit(12).position(2)
        val writer = after.duplicate().apply { clear() }
        assertTrue(PixelRegion.compare(size, before, after).isEmpty)
        for (y in listOf(0, 1, 63, 64)) {
            for (x in listOf(0, 1, 62, 63, 64, 65, 127, 128, 129, 130)) {
                for (channel in 0..3) {
                    val offset = (y * size.width + x) * 4 + channel
                    writer.put(offset, (bytes[offset].toInt() xor 0x80).toByte())
                    val expected = BitSet().apply { set(y / 64 * 3 + x / 64) }
                    assertEquals(expected, PixelRegion.compare(size, before, after), "Byte $offset")
                    writer.put(offset, bytes[offset])
                }
            }
        }
        writer.put(0, bytes[0].inc())
        writer.put(length - 1, bytes.last().inc())
        assertEquals(BitSet.valueOf(longArrayOf(33)), PixelRegion.compare(size, before, after))
        assertEquals(5 to 7, before.position() to before.limit())
        assertEquals(2 to 12, after.position() to after.limit())
        assertEquals(ByteOrder.LITTLE_ENDIAN, before.order())
        assertEquals(ByteOrder.BIG_ENDIAN, after.order())
    }
}
