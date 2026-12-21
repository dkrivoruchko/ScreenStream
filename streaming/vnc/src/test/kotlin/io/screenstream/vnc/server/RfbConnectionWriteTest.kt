package io.screenstream.vnc.server

import android.os.Build
import android.os.SystemClock
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import io.mockk.verifyOrder
import io.screenstream.capture.vnc.DeliveryOutcome
import io.screenstream.capture.vnc.FramebufferSize
import io.screenstream.capture.vnc.PixelEncoding
import io.screenstream.capture.vnc.PollResult
import io.screenstream.capture.vnc.Viewer
import io.screenstream.capture.vnc.VncEncoder
import io.screenstream.capture.vnc.WriteResult
import io.screenstream.vnc.access.LoginLimiter
import io.screenstream.vnc.settings.AccessProfile
import io.screenstream.vnc.settings.SecretValue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.SocketChannel
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
internal class RfbConnectionWriteTest {
    @Test
    fun stalledWriteKeepsItsDeadlineUntilTheFinalProbeMakesProgress() {
        val writer = Writer(4, 0, 0, 3, 5)
        val connection = writer.connection
        connection.processTurn()
        assertEquals("RFB ", writer.bytes().decodeToString())
        assertEquals(SelectionKey.OP_READ or SelectionKey.OP_WRITE, writer.interests.last())
        val deadline = connection.deadlineMillis

        ShadowSystemClock.advanceBy(5, TimeUnit.SECONDS)
        connection.processTurn()
        assertEquals(deadline, connection.deadlineMillis)
        ShadowSystemClock.advanceBy(5, TimeUnit.SECONDS)
        connection.checkDeadline(SystemClock.elapsedRealtime())
        assertEquals("RFB 003", writer.bytes().decodeToString())
        assertEquals(deadline + 10_000, connection.deadlineMillis)
        verify(exactly = 1) { writer.server.enqueue(connection) }

        connection.processTurn()
        assertEquals("RFB 003.008\n", writer.bytes().decodeToString())
        assertEquals(SelectionKey.OP_READ, writer.interests.last())
        verify(exactly = 0) { writer.server.disconnect(any(), any()) }
    }

    @Test
    fun finalProbeWithoutProgressReportsAStalledWrite() {
        val writer = Writer(0, 0)
        writer.connection.processTurn()
        ShadowSystemClock.advanceBy(10, TimeUnit.SECONDS)
        writer.connection.checkDeadline(SystemClock.elapsedRealtime())
        assertEquals(listOf(12, 12), writer.offers)
        assertTrue(writer.bytes().isEmpty())
        verify(exactly = 1) { writer.server.disconnect(writer.connection, VncServer.Warning.StalledWrite) }
        verify(exactly = 0) { writer.server.enqueue(any()) }
    }

    @Test
    fun aServerCommandInterruptsWritingWithoutLosingBytes() {
        val writer = Writer(3, 9)
        every { writer.server.shouldYield() } returnsMany listOf(false, true, false)
        writer.connection.processTurn()
        assertEquals("RFB", writer.bytes().decodeToString())
        verify(exactly = 1) { writer.server.enqueue(writer.connection) }

        writer.connection.processTurn()
        assertEquals("RFB 003.008\n", writer.bytes().decodeToString())
    }

    @Test
    fun rejectionIsFullySentBeforeDisconnect() {
        val writer = Writer(12, 10, 0, 17)
        writer.input = "RFB 003.007\n".encodeToByteArray()
        val banner = "RFB 003.008\n".encodeToByteArray()
        val rejection = "0000000016".hexToByteArray() + "RFB 3.7 is unsupported".encodeToByteArray()
        writer.connection.processTurn()
        assertContentEquals(banner + rejection.copyOf(10), writer.bytes())
        verify(exactly = 0) { writer.server.disconnect(any(), any()) }

        writer.connection.processTurn()
        assertContentEquals(banner + rejection, writer.bytes())
        verify(exactly = 1) { writer.server.disconnect(writer.connection, null) }
    }

    @Test
    fun bufferedRequestsResumeOnTheNextTurnWithoutAnotherRead() {
        val writer = Writer(updates = emptyList())
        val request = VncServerFixture.REQUEST
        writer.input = ByteArray(65 * request.size) { request[it % request.size] }
        writer.connection.processTurn()
        verify(exactly = 64) { writer.viewer.request(any(), false) }
        verify(exactly = 1) { writer.server.enqueue(writer.connection) }

        writer.connection.processTurn()
        verify(exactly = 65) { writer.viewer.request(any(), false) }
    }

    @Test
    @Config(sdk = [34, 35])
    fun partialUpdateCountsAcceptedBytesAndPublishesEncodingOnlyAfterTheTail() {
        val update = Update(direct = Build.VERSION.SDK_INT >= 35)
        val writer = Writer(65_537, 0, 65_535, 196_609, 2_067, updates = listOf(update))
        writer.connection.processTurn()
        val counter = checkNotNull(writer.connection.counter)
        assertEquals(SelectionKey.OP_READ or SelectionKey.OP_WRITE, writer.interests.last())
        assertEquals(listOf(262_144, 196_607), writer.offers)
        assertEquals(65_537L, counter.bytesSent)
        assertNull(counter.lastPixelEncoding)
        assertTrue(update.outcomes.isEmpty())

        // This turn starts one byte into the second block and exhausts its budget one byte into the last.
        writer.connection.processTurn()
        assertEquals(listOf(262_143, 196_609), writer.offers.takeLast(2))
        assertEquals(327_681L, counter.bytesSent)
        assertNull(counter.lastPixelEncoding)
        assertTrue(update.outcomes.isEmpty())
        verify(exactly = 1) { writer.server.enqueue(writer.connection) }

        writer.connection.processTurn()
        assertEquals(SelectionKey.OP_READ, writer.interests.last())
        assertContentEquals(update.expected, writer.bytes())
        assertEquals(update.expected.size.toLong(), counter.bytesSent)
        assertEquals(PixelEncoding.Raw, counter.lastPixelEncoding)
        assertEquals(listOf(DeliveryOutcome.Sent), update.outcomes)
    }

    @Test
    @Config(sdk = [34, 35])
    fun readOnlyWakeupLimitsOnlyTheFirstBlockedHeapRetry() {
        // Keep storage identical across SDKs to isolate the version check.
        val update = Update()
        val writer = Writer(65_537, 0, 0, 1, 0, 262_142, 2, 2_066, updates = listOf(update))
        writer.connection.processTurn()
        val retry = if (Build.VERSION.SDK_INT < 35) 4_096 else 262_143
        writer.select(SelectionKey.OP_READ)
        writer.input = VncServerFixture.REQUEST
        writer.connection.processTurn()
        verify(exactly = 1) { writer.viewer.request(any(), false) }
        assertEquals(retry, writer.offers.last())
        assertTrue(update.outcomes.isEmpty())

        writer.select(SelectionKey.OP_READ)
        writer.input = VncServerFixture.REQUEST
        writer.connection.processTurn()
        assertEquals(listOf(retry, 262_142), writer.offers.takeLast(2))
        assertEquals(65_538L, checkNotNull(writer.connection.counter).bytesSent)

        writer.select(SelectionKey.OP_WRITE)
        writer.connection.processTurn()
        assertEquals(listOf(262_142, 2), writer.offers.takeLast(2))
        writer.connection.processTurn()
        assertContentEquals(update.expected, writer.bytes())
        assertEquals(listOf(DeliveryOutcome.Sent), update.outcomes)
    }

    @Test
    @Config(sdk = [34])
    fun directBuffersKeepTheFullBudgetOnAReadOnlyWakeup() {
        val update = Update(direct = true)
        val writer = Writer(0, 0, updates = listOf(update))
        writer.connection.processTurn()
        writer.select(SelectionKey.OP_READ)
        writer.input = VncServerFixture.REQUEST
        writer.connection.processTurn()
        assertEquals(listOf(262_144, 262_144), writer.offers)
        writer.connection.retire()
    }

    @Test
    @Config(sdk = [34])
    fun writableReadinessWinsWhenWakeupsShareATurn() {
        for (first in listOf(SelectionKey.OP_READ, SelectionKey.OP_WRITE)) {
            val writer = Writer(65_537, 0, 0, updates = listOf(Update()))
            writer.connection.processTurn()
            writer.select(first)
            writer.select(if (first == SelectionKey.OP_READ) SelectionKey.OP_WRITE else SelectionKey.OP_READ)
            writer.input = VncServerFixture.REQUEST
            writer.connection.processTurn()
            assertEquals(262_143, writer.offers.last())
            verify(exactly = 1) { writer.server.enqueue(writer.connection) }
            writer.connection.retire()
        }
    }

    @Test
    fun cancelledUpdateIsFinishedBeforePollingAgain() {
        val cancelled = mockk<PollResult.Prepared>()
        every { cancelled.beginWrite() } returns WriteResult.Cancelled
        every { cancelled.finish(DeliveryOutcome.Cancelled) } just runs
        val next = Update(size = 16)
        val writer = Writer(16, updates = listOf(cancelled, next))
        writer.connection.processTurn()
        verifyOrder {
            writer.viewer.poll()
            cancelled.beginWrite()
            cancelled.finish(DeliveryOutcome.Cancelled)
            writer.viewer.poll()
        }
        assertContentEquals(next.expected, writer.bytes())
        assertEquals(listOf(DeliveryOutcome.Sent), next.outcomes)
    }

    @Test
    fun retirementFailsTheClaimWhenBeginWriteThrows() {
        val update = mockk<PollResult.Prepared>()
        every { update.beginWrite() } throws IllegalStateException("Cannot begin write")
        every { update.finish(DeliveryOutcome.Failed) } just runs
        val writer = Writer(updates = listOf(update))
        assertFailsWith<IllegalStateException> { writer.connection.processTurn() }
        writer.connection.retire()
        verify(exactly = 1) { update.finish(DeliveryOutcome.Failed) }
        assertTrue(writer.offers.isEmpty())
    }

    @Test
    fun retiringABlockedUpdateFailsItOnceAndIgnoresLateTurns() {
        val update = Update()
        val writer = Writer(65_537, 0, updates = listOf(update))
        writer.connection.processTurn()
        assertTrue(update.outcomes.isEmpty())
        writer.connection.retire()
        writer.connection.schedule()
        writer.connection.processTurn()
        assertEquals(listOf(DeliveryOutcome.Failed), update.outcomes)
        assertContentEquals(update.expected.copyOf(65_537), writer.bytes())
        assertNull(checkNotNull(writer.connection.counter).lastPixelEncoding)
        verify(exactly = 0) { writer.server.enqueue(any()) }
    }

    private class Update(size: Int = 5 * 65_536 + 2_068, private val direct: Boolean = false) : PollResult.Prepared {
        val expected = Random(42).nextBytes(size)
        val outcomes = mutableListOf<DeliveryOutcome>()
        override val pixelEncoding = PixelEncoding.Raw

        override fun beginWrite(): WriteResult {
            val ranges = expected.indices.step(65_536).map { offset ->
                val size = minOf(65_536, expected.size - offset)
                val block = if (direct) ByteBuffer.allocateDirect(size) else ByteBuffer.allocate(size)
                block.put(expected, offset, size).flip()
                block.asReadOnlyBuffer()
            }
            return mockk<WriteResult.Ready> { every { buffers } returns ranges }
        }

        override fun finish(outcome: DeliveryOutcome) {
            outcomes.add(outcome)
        }
    }

    private class Writer(vararg writeSizes: Int, updates: List<PollResult.Prepared>? = null) {
        val server = mockk<VncServer>()
        val viewer = mockk<Viewer>()
        val interests = mutableListOf<Int>()
        val offers = mutableListOf<Int>()
        val connection: RfbConnection
        var input = byteArrayOf()
        private val key = mockk<SelectionKey>()
        private val channel = mockk<SocketChannel>()
        private val sizes = writeSizes.iterator()
        private val output = ByteArrayOutputStream()
        private var ready = 0

        init {
            every { key.isValid } returns true
            every { key.isReadable } answers { ready and SelectionKey.OP_READ != 0 }
            every { key.isWritable } answers { ready and SelectionKey.OP_WRITE != 0 }
            every { key.interestOps(capture(interests)) } returns key
            every { key.cancel() } just runs
            every { server.stopping } returns false
            every { server.shouldYield() } returns false
            every { server.enqueue(any()) } just runs
            every { server.disconnect(any(), any()) } just runs
            every { channel.close() } just runs
            every { channel.read(any<ByteBuffer>()) } answers {
                val bytes = input
                input = byteArrayOf()
                firstArg<ByteBuffer>().put(bytes)
                bytes.size
            }
            every { channel.write(any<ByteBuffer>()) } answers { write(listOf(firstArg())) }
            every { channel.write(any<Array<ByteBuffer?>>(), 0, any()) } answers {
                val buffers = firstArg<Array<ByteBuffer?>>().take(thirdArg()).requireNoNulls()
                write(buffers).toLong()
            }

            val ip = InetAddress.getByName("127.0.0.1")
            val handshake = if (updates == null) {
                RfbHandshake(ip, LoginLimiter(), AccessProfile.VncAuth, SecretValue("12345678"))
            } else {
                admittingHandshake(updates)
            }
            val endpoint = VncServer.Endpoint(1, ip)
            connection = RfbConnection(server, endpoint, 1, ip, channel, key, null, handshake, SystemClock.elapsedRealtime())
        }

        fun select(operations: Int) {
            ready = operations
            connection.onSelected()
        }

        fun bytes(): ByteArray = output.toByteArray()

        // Skip authentication only when exercising an admitted viewer's protocol turns.
        private fun admittingHandshake(updates: List<PollResult.Prepared>): RfbHandshake {
            every { viewer.poll() } returnsMany (updates + PollResult.Wait)
            every { viewer.request(any(), any()) } just runs
            every { viewer.close() } just runs
            val encoder = mockk<VncEncoder>()
            every { encoder.openViewer(any(), any()) } returns viewer
            every { server.encoder } returns encoder
            every { server.fallbackSize } returns FramebufferSize(1, 1)
            every { server.streamName } returns "Test"
            every { server.onViewerAdmitted() } just runs
            return mockk {
                every { reply } returns ByteBuffer.allocate(0)
                every { step } returnsMany listOf(RfbHandshake.Step.OpenViewer, RfbHandshake.Step.CompleteServerInit)
                every { serverInit(viewer, "Test") } just runs
            }
        }

        private fun write(buffers: List<ByteBuffer>): Int {
            val offered = buffers.sumOf { it.remaining() }
            offers.add(offered)
            val count = sizes.nextInt()
            assertTrue(count in 0..offered, "Cannot accept $count of $offered bytes")
            var remaining = count
            for (source in buffers) {
                val consumed = minOf(remaining, source.remaining())
                output.write(ByteArray(consumed).also { source.get(it) })
                remaining -= consumed
                if (remaining == 0) break
            }
            return count
        }
    }
}
