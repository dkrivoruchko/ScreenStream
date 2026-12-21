package io.screenstream.capture.vnc

import android.os.Build
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import io.mockk.every
import io.mockk.mockk
import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.sink.BorrowResult
import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.sink.FrameSubmission
import io.screenstream.capture.sink.Handback
import io.screenstream.capture.sink.InputFailure
import io.screenstream.capture.sink.Rgba8888Layout
import io.screenstream.capture.sink.RgbaLoan
import io.screenstream.capture.sink.RgbaPreparation
import io.screenstream.capture.vnc.internal.OutputBlockPool
import io.screenstream.capture.vnc.internal.PixelRegion
import io.screenstream.capture.vnc.internal.UpdateOutput
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.util.BitSet
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
internal class VncEncodingDeviceTest {
    @Test
    fun libcoreFlushRetriesAcrossBlocksAndOutputRemainsReadableAtTheApiBoundary() {
        val stream = Deflater(Deflater.BEST_SPEED)
        val reader = Inflater()
        val output = UpdateOutput(OutputBlockPool())
        try {
            val block = output.writable(1)
            val prefix = block.capacity() - 7
            block.position(prefix)
            val expected = ByteArray(150_000).also { Random(327).nextBytes(it) }
            stream.setInput(expected)
            output.flush(stream)
            val ready = output.seal()
            assertTrue(ready.buffers.size >= 3)
            val wire = join(ready)
            reader.setInput(wire, prefix, wire.size - prefix)
            assertContentEquals(expected, reader.drain(expected.size))
        } finally {
            reader.end()
            stream.end()
            output.release()
        }
    }

    @Test
    fun directLoanComparesUnalignedRowsAndOddTailBeforeDiscard() {
        val size = FramebufferSize(67, 65)
        withLoan(size) { _, loan ->
            val buffer = loan.buffer
            val baseline = ByteBuffer.allocateDirect(buffer.capacity())
            for (i in 3 until buffer.capacity() step 4) {
                buffer.put(i, -1)
                baseline.put(i, -1)
            }
            assertTrue(PixelRegion.compare(size, baseline, buffer).isEmpty)
            buffer.put(67 * 4 + 6, 1)
            buffer.put(buffer.capacity() - 2, 2)
            val expected = BitSet().apply {
                set(0)
                set(3)
            }
            assertEquals(expected, PixelRegion.compare(size, baseline, buffer))
            assertSame(Handback.Done, loan.discard())
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 28)
    fun actualLoanBackingSelectsRgbAndBgrTilesAndPreservesTheStream() {
        val size = FramebufferSize(17, 322)
        val info = mockk<CaptureOutputInfo>()
        every { info.hasSameImageConfigurationAs(info) } returns true
        val revision = mockk<CaptureRevision>()
        every { revision.status } returns CaptureRevision.Status.Active
        every { revision.outputInfo } returns info
        withLoan(size) { encoder, loan ->
            val view = loan.buffer.duplicate()
            val hasArray = view.hasArray()
            val offset = if (hasArray) view.arrayOffset() else -1
            // Record actual branch eligibility without making a platform guarantee about allocateDirect.
            InstrumentationRegistry.getInstrumentation().sendStatus(
                2,
                Bundle().apply {
                    putString("stream", "VNC direct loan hasArray=$hasArray arrayOffset=$offset SDK=${Build.VERSION.SDK_INT}\n")
                },
            )
            val pattern = tilePattern()
            submitPattern(size, pattern, view, loan, revision)
            val reader = Inflater()
            val encoderThread = AtomicReference<Thread>()
            try {
                val signals = Semaphore(0)
                val viewer = encoder.openViewer(size) { reason ->
                    if (reason == null) encoderThread.set(Thread.currentThread())
                    signals.release()
                }
                viewer.setEncodings(EncodingPreferences().apply { add(16) })
                for (bgr in listOf(false, true)) {
                    if (bgr) {
                        assertTrue(viewer.setPixelFormat(PixelFormat(32, 24, bigEndian = false, trueColor = true, 255, 255, 255, 16, 8, 0)))
                    }
                    val bytes = readUpdate(viewer, signals)
                    checkTiles(reader, bytes, pattern, hasArray, bgr)
                }
            } finally {
                reader.end()
                encoder.close()
                encoderThread.get()?.awaitExit()
            }
        }
    }

    private fun tilePattern(): IntArray {
        val colors = intArrayOf(0x8f11ae, 0xf0d126, 0x5678ab, 0x0410fe, 0xd3168f)
        return IntArray(13 * 320) { i ->
            val tile = i / (13 * 64)
            val local = i % (13 * 64)
            if (tile == 0) colors[local / 256] else colors[local % (tile + 1)]
        }
    }

    private fun submitPattern(size: FramebufferSize, pattern: IntArray, view: ByteBuffer, loan: RgbaLoan, revision: CaptureRevision) {
        for (y in 0 until size.height) {
            for (x in 0 until size.width) {
                val value = if (x in 2..14 && y in 1..320) pattern[(y - 1) * 13 + x - 2] else 0x010203
                view.putInt((value shl 8) or 255)
            }
        }
        val result = loan.submit(
            object : FrameSubmission {
                override val revision = revision
                override val readGrantTimeNs = 131L
                override fun complete(result: Handback.Immediate) = error("Unexpected deferred completion")
                override fun completeAndInvalidateReadiness() = error("Unexpected invalidation")
            },
        )
        assertSame(Handback.Done, result)
    }

    private fun readUpdate(viewer: Viewer, signals: Semaphore): ByteArray {
        viewer.request(UpdateRect(2, 1, 13, 320), incremental = false)
        assertTrue(signals.tryAcquire(10, TimeUnit.SECONDS))
        val lease = assertIs<PollResult.Prepared>(viewer.poll())
        var outcome = DeliveryOutcome.Failed
        return try {
            val copy = join(assertIs<WriteResult.Ready>(lease.beginWrite()))
            outcome = DeliveryOutcome.Sent
            copy
        } finally {
            lease.finish(outcome)
        }
    }

    private fun checkTiles(reader: Inflater, bytes: ByteArray, pattern: IntArray, hasArray: Boolean, bgr: Boolean) {
        val data = ByteBuffer.wrap(bytes)
        assertEquals(1, data.int)
        assertEquals(2 to 1, data.short.toInt() to data.short.toInt())
        assertEquals(13 to 320, data.short.toInt() to data.short.toInt())
        assertEquals(16, data.int)
        assertEquals(data.int, data.remaining())
        reader.setInput(bytes, data.position(), data.remaining())
        val tiles = ByteBuffer.wrap(reader.drain(5 + pattern.size * 3))
        val expectedModes = if (hasArray) intArrayOf(128, 2, 3, 4, 0) else IntArray(5)
        for ((tile, mode) in expectedModes.withIndex()) {
            checkTile(tiles, mode, bgr, pattern, tile * 13 * 64)
        }
        assertFalse(tiles.hasRemaining())
    }

    private fun Thread.awaitExit() {
        join(10_000)
        assertFalse(isAlive, "Worker did not retire")
    }

    // Independent reader for just the five 13×64 test tiles. Rows have a partial final packed byte.
    private fun checkTile(input: ByteBuffer, mode: Int, bgr: Boolean, expected: IntArray, offset: Int) {
        fun byte() = input.get().toInt() and 255
        fun color(): Int {
            val first = byte()
            val green = byte()
            val last = byte()
            return if (bgr) (last shl 16) or (green shl 8) or first else (first shl 16) or (green shl 8) or last
        }
        assertEquals(mode, byte())
        val decoded = IntArray(13 * 64)
        when (mode) {
            0 -> for (i in decoded.indices) decoded[i] = color()
            128 -> {
                var i = 0
                while (i < decoded.size) {
                    val value = color()
                    var length = 1
                    do {
                        val part = byte()
                        length += part
                        check(length <= decoded.size - i)
                    } while (part == 255)
                    repeat(length) { decoded[i++] = value }
                }
            }

            else -> {
                val palette = IntArray(mode) { color() }
                val bits = if (mode == 2) 1 else 2
                for (y in 0 until 64) {
                    var packed = 0
                    for (x in 0 until 13) {
                        if (x * bits % 8 == 0) packed = byte()
                        decoded[y * 13 + x] = palette[packed ushr (8 - bits)]
                        packed = (packed shl bits) and 255
                    }
                    assertEquals(0, packed)
                }
            }
        }
        assertContentEquals(expected.copyOfRange(offset, offset + decoded.size), decoded)
    }

    private fun Inflater.drain(limit: Int): ByteArray {
        val output = ByteArray(limit + 1)
        var count = 0
        while (true) {
            val amount = inflate(output, count, output.size - count)
            check(!finished() && !needsDictionary())
            if (amount == 0) {
                check(needsInput() && remaining == 0)
                return output.copyOf(count)
            }
            count += amount
            check(count <= limit)
        }
    }

    private fun join(ready: WriteResult.Ready): ByteArray {
        val result = ByteBuffer.allocate(ready.buffers.sumOf { it.remaining() })
        for (buffer in ready.buffers) {
            assertEquals(Build.VERSION.SDK_INT >= 35, buffer.isDirect)
            assertTrue(buffer.isReadOnly && buffer.hasRemaining())
            result.put(buffer)
        }
        return result.array()
    }

    private fun withLoan(size: FramebufferSize, test: (VncEncoder, RgbaLoan) -> Unit) {
        VncEncoder(1, VncLogo(1, 1, IntArray(1), 0xff000000.toInt())).use { encoder ->
            val run = encoder.newRun()
            val session = run.attach { true }
            val input = DeviceInput(size)
            session.prepare(input)
            val loan = input.awaitLoan()
            try {
                assertTrue(loan.buffer.isDirect && !loan.buffer.isReadOnly)
                test(encoder, loan)
            } finally {
                loan.discardIfNeeded()
                run.stop()
                session.requestClose()
                input.worker.awaitExit()
                input.problem.get()?.let { throw AssertionError("Layout failed: ${it.problem}", it.cause) }
            }
        }
    }

    private class DeviceInput(size: FramebufferSize) : RgbaPreparation {
        override val layout = Rgba8888Layout.create(size.width, size.height)
        private val ready = CountDownLatch(1)
        private val available = Semaphore(0)
        private lateinit var borrow: () -> BorrowResult
        lateinit var worker: Thread
            private set
        val problem = AtomicReference<InputFailure>()

        override fun ready(tryBorrow: () -> BorrowResult) {
            worker = Thread.currentThread()
            borrow = tryBorrow
            ready.countDown()
        }

        override fun inputAvailable() = available.release()

        override fun reject(failure: InputFailure) {
            reportLayoutFailure(failure)
            ready.countDown()
        }

        override fun reportLayoutFailure(failure: InputFailure) {
            problem.set(failure)
            available.release()
        }

        fun awaitLoan(): TrackedLoan {
            assertTrue(ready.await(10, TimeUnit.SECONDS))
            problem.get()?.let { throw AssertionError("Rejected: ${it.problem}", it.cause) }
            return TrackedLoan(assertIs<RgbaLoan>(borrow()))
        }

        inner class TrackedLoan(private val loan: RgbaLoan) : RgbaLoan(loan.buffer) {
            private var handedBack = false

            fun discardIfNeeded() {
                if (!handedBack) loan.discard()
            }

            override fun discard(): Handback.Immediate {
                handedBack = true
                return loan.discard()
            }

            override fun submit(frame: FrameSubmission): Handback {
                handedBack = true
                val result = loan.submit(frame)
                // Wait for publication before a viewer can request the standby image.
                var next = borrow()
                if (next === BorrowResult.Busy) {
                    assertTrue(available.tryAcquire(10, TimeUnit.SECONDS))
                    next = borrow()
                }
                assertSame(Handback.Done, assertIs<RgbaLoan>(next).discard())
                return result
            }
        }
    }
}
