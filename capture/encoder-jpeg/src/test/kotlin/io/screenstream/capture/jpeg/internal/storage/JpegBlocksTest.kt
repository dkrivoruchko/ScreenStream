package io.screenstream.capture.jpeg.internal.storage

import java.io.IOException
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class JpegBlocksTest {
    @Test
    fun mixedWritesCopyNativeBytesImmediatelyAcrossBlockBoundary() {
        for (size in (BLOCK_SIZE - 1)..(BLOCK_SIZE + 1)) {
            val expected = ByteArray(size) { (it * 31 + 7 + it / BLOCK_SIZE).toByte() }
            val segment = ByteBuffer.allocateDirect(size - 1)
            segment.put(expected, 1, size - 1).flip()
            val blocks = JpegBlocks()
            blocks.open()
            blocks.write(expected, 0, 1)
            assertTrue(blocks.copyNativeSegment(segment, size - 1))
            // JNI may free or overwrite the segment as soon as the callback returns.
            segment.clear()
            segment.put(ByteArray(size - 1))
            blocks.close()
            blocks.markReady()

            assertEquals(if (size > BLOCK_SIZE) 2 else 1, blocks.blockCount)
            blocks.assertBytes(expected)
        }
    }

    @Test
    fun onlyReadyNonemptyOutputCanBeReadAndInvalidCopiesLeaveDestinationUntouched() {
        val blocks = JpegBlocks()
        val destination = byteArrayOf(8, 9, 10)
        blocks.open()
        blocks.close()
        assertFailsWith<IllegalStateException> { blocks.markReady() }
        blocks.discard()

        blocks.open()
        blocks.write(1)
        blocks.write(2)
        assertFailsWith<IllegalStateException> { blocks.copyTo(destination, 0) }
        assertFailsWith<IllegalStateException> { blocks.markReady() }
        blocks.close()
        assertFailsWith<IllegalStateException> { blocks.copyTo(destination, 0) }
        blocks.markReady()
        for (offset in listOf(-1, 2, Int.MAX_VALUE)) {
            assertFailsWith<IndexOutOfBoundsException> { blocks.copyTo(destination, offset) }
            assertContentEquals(byteArrayOf(8, 9, 10), destination)
        }
        assertEquals(2, blocks.copyTo(destination, 1))
        assertContentEquals(byteArrayOf(8, 1, 2), destination)
    }

    @Test
    fun writeAfterClosePreventsMarkReadyUntilDiscard() {
        val blocks = JpegBlocks()
        blocks.open()
        blocks.write(1)
        blocks.close()
        val failure = assertFailsWith<IOException> { blocks.write(2) }
        assertSame(failure, blocks.cause)
        assertEquals(JpegBlocks.Failure.InternalFailure, blocks.failure)
        assertFailsWith<IllegalStateException> { blocks.markReady() }
        blocks.discard()
        blocks.open()
        blocks.write(3)
        blocks.close()
        blocks.markReady()
        blocks.assertBytes(byteArrayOf(3))
    }

    @Test
    fun badArrayRangesPoisonTheAttemptAndPreserveTheFirstCause() {
        val source = byteArrayOf(1, 2)
        for ((offset, length) in listOf(-1 to 1, 0 to -1, 1 to 2, Int.MAX_VALUE to 1, 1 to Int.MAX_VALUE)) {
            val blocks = JpegBlocks()
            blocks.open()
            blocks.write(7)
            val first = assertFailsWith<IndexOutOfBoundsException> { blocks.write(source, offset, length) }
            assertSame(first, assertFailsWith<IndexOutOfBoundsException> { blocks.write(9) })
            assertSame(first, assertFailsWith<IndexOutOfBoundsException> {
                blocks.copyNativeSegment(ByteBuffer.allocate(1), 1)
            })
            assertSame(first, blocks.cause)
            assertEquals(JpegBlocks.Failure.InternalFailure, blocks.failure)
            assertEquals(1, blocks.byteCount)
            blocks.close()
            assertFailsWith<IllegalStateException> { blocks.markReady() }
            blocks.discard()
            assertNull(blocks.cause)
            assertNull(blocks.failure)
            assertEquals(0, blocks.byteCount)
        }
    }

    @Test
    fun nativeSegmentsRequireAnExactNonemptyDirectViewOfAtMostOneBlock() {
        val invalid = listOf(
            ByteBuffer.allocate(2) to 2,
            ByteBuffer.allocateDirect(0) to 0,
            ByteBuffer.allocateDirect(BLOCK_SIZE + 1) to BLOCK_SIZE + 1,
            ByteBuffer.allocateDirect(2).apply { position(1) } to 2,
            ByteBuffer.allocateDirect(2).apply { limit(1) } to 2,
            ByteBuffer.allocateDirect(2).apply { limit(1) } to 1,
        )
        for ((view, count) in invalid) {
            val blocks = JpegBlocks()
            blocks.open()
            val cause = assertFailsWith<IllegalArgumentException>("view=$view, count=$count") {
                blocks.copyNativeSegment(view, count)
            }
            assertSame(cause, blocks.cause)
            assertEquals(JpegBlocks.Failure.InternalFailure, blocks.failure)
            assertEquals(0, blocks.byteCount)
        }
    }

    @Test
    fun shortRewriteAfterDiscardExposesOnlyNewBytes() {
        val blocks = JpegBlocks()
        val source = ByteArray(BLOCK_SIZE + 3) { (it + 1 + it / BLOCK_SIZE).toByte() }
        blocks.open()
        blocks.write(source, 1, BLOCK_SIZE + 1)
        blocks.close()
        blocks.markReady()
        blocks.assertBytes(source.copyOfRange(1, BLOCK_SIZE + 2))

        blocks.open()
        blocks.write(3)
        blocks.discard()
        assertEquals(0, blocks.byteCount)
        assertFailsWith<IllegalStateException> { blocks.copyTo(ByteArray(1), 0) }

        blocks.open()
        blocks.write(42)
        blocks.close()
        blocks.markReady()
        assertEquals(2, blocks.blockCount)
        val destination = ByteArray(BLOCK_SIZE + 1)
        assertEquals(1, blocks.copyTo(destination, 0))
        assertContentEquals(ByteArray(destination.size).apply { this[0] = 42 }, destination)
    }

    @Test
    fun thirdWriteAndPoolReleasePreserveBothBorrowedAndCachedBytes() {
        val pool = JpegBlockPool()
        val borrowed = assertNotNull(pool.acquireForWrite(cached = null, borrowed = null))
        borrowed.write(1)
        borrowed.close()
        borrowed.markReady()
        val cached = assertNotNull(pool.acquireForWrite(cached = borrowed, borrowed = borrowed))
        cached.write(2)
        cached.close()
        cached.markReady()

        val third = assertNotNull(pool.acquireForWrite(cached, borrowed))
        assertNotSame(cached, third)
        assertNotSame(borrowed, third)
        third.write(3)
        third.close()
        third.markReady()
        third.assertBytes(byteArrayOf(3))
        borrowed.assertBytes(byteArrayOf(1))
        cached.assertBytes(byteArrayOf(2))

        assertSame(third, pool.acquireForWrite(cached, borrowed))
        third.write(ByteArray(BLOCK_SIZE + 1))
        third.close()
        third.discard()

        // After eviction the smaller second set is free too, but the third retains more capacity.
        assertSame(third, pool.acquireForWrite(cached = null, borrowed = borrowed))
        third.discard()

        pool.release()
        borrowed.assertBytes(byteArrayOf(1))
        cached.assertBytes(byteArrayOf(2))
    }

    private fun JpegBlocks.assertBytes(expected: ByteArray) {
        assertEquals(expected.size, byteCount)
        val actual = ByteArray(expected.size)
        assertEquals(expected.size, copyTo(actual, 0))
        assertContentEquals(expected, actual)
    }

    private companion object {
        private const val BLOCK_SIZE = 65_536
    }
}
