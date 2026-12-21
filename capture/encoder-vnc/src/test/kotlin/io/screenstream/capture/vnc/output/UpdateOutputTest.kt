package io.screenstream.capture.vnc.output

import io.screenstream.capture.vnc.FramebufferSize
import io.screenstream.capture.vnc.fixture.ViewerFixture
import io.screenstream.capture.vnc.internal.OutputBlockPool
import io.screenstream.capture.vnc.internal.UpdateOutput
import io.screenstream.capture.vnc.rfb.RfbDecoder.Companion.readBytes
import java.nio.ByteBuffer
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

internal class UpdateOutputTest {
    @Test
    fun lastViewerClearsIdleStorageAndRejectsLateReturns() = ViewerFixture().use { fixture ->
        val pool = fixture.encoder.blocks
        val size = FramebufferSize(1, 1)
        val first = fixture.connect(size)
        val second = fixture.connect(size)
        val held = pool.acquire()
        val idleLimitBytes = 12 * 1024 * 1024
        val live = List(idleLimitBytes / (64 * 1024) + 1) { pool.acquire() }
        val original = Collections.newSetFromMap(IdentityHashMap<ByteBuffer, Boolean>())
        original.addAll(live)
        assertEquals(live.size, original.size)
        assertFalse(held in original)
        pool.release(live)
        first.viewer.close()
        val again = List(live.size) { pool.acquire() }
        assertEquals(idleLimitBytes, again.sumOf { if (it in original) it.capacity() else 0 })
        assertTrue(again.none { it === held })
        pool.release(again)
        second.viewer.close()
        pool.release(listOf(held))
        fixture.connect(size)
        val fresh = pool.acquire()
        assertNotSame(held, fresh)
        assertTrue(again.none { it === fresh })
        pool.release(listOf(fresh))
    }

    @Test
    fun skippedBlockSuffixAndReusedShortOutputNeverExposeStaleBytes() {
        val pool = OutputBlockPool()
        pool.setCaching(enabled = true)
        for (length in listOf(65535, 65536, 65537, 1)) {
            val bytes = ByteArray(length) { (it * 47 + 3).toByte() }
            val output = UpdateOutput(pool)
            try {
                output.copy(ByteBuffer.wrap(bytes), 0, bytes.size)
                output.writable(4).putInt(0x12345678)
                assertEquals(length + 4L, output.byteCount)
                val ready = output.seal()
                for (block in ready.buffers) assertEquals(block.capacity(), block.remaining())
                assertContentEquals(bytes + byteArrayOf(0x12, 0x34, 0x56, 0x78), ready.readBytes())
            } finally {
                output.release()
            }
        }
    }

    @Test
    fun syncFlushWithZeroThroughSevenBytesLeftDrainsEachRectangle() {
        for (remaining in 0..7) CompressedOutputChecks.checkCompressedOutput(remaining, direct = false)
    }
}
