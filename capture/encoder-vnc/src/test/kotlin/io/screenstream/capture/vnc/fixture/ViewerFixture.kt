package io.screenstream.capture.vnc.fixture

import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.screenstream.capture.vnc.CloseReason
import io.screenstream.capture.vnc.DeliveryOutcome
import io.screenstream.capture.vnc.EncodingPreferences
import io.screenstream.capture.vnc.FramebufferSize
import io.screenstream.capture.vnc.PixelFormat
import io.screenstream.capture.vnc.PollResult
import io.screenstream.capture.vnc.UpdateRect
import io.screenstream.capture.vnc.VncEncoder
import io.screenstream.capture.vnc.VncLogo
import io.screenstream.capture.vnc.WriteResult
import io.screenstream.capture.vnc.fixture.WorkerSync.TIMEOUT_MS
import io.screenstream.capture.vnc.fixture.WorkerSync.awaitExit
import io.screenstream.capture.vnc.internal.CaptureSession
import io.screenstream.capture.vnc.internal.ScreenFrame
import io.screenstream.capture.vnc.rfb.DecodedRectangle
import io.screenstream.capture.vnc.rfb.RfbDecoder
import io.screenstream.capture.vnc.rfb.RfbDecoder.Companion.readBytes
import io.screenstream.capture.vnc.rfb.TestPixels.rgba
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs

internal class ViewerFixture(
    workers: Int = 1,
    logo: VncLogo = standbyLogo(),
) : AutoCloseable {
    val encoder = VncEncoder(workers, logo)
    private val encoderWorkers = ConcurrentHashMap.newKeySet<Thread>()
    private val peers = mutableListOf<Peer>()

    fun connect(size: FramebufferSize, callback: (CloseReason?) -> Unit = {}): Peer =
        Peer(size, callback).also { peers.add(it) }

    // Host direct buffers do not expose an array. Use a detached owner so a heap slice can never
    // enter the real direct loan pool. Publication, reservation and compression remain real.
    fun withHeapFrame(size: FramebufferSize, bytes: ByteArray, test: () -> Unit) {
        val owner = mockk<CaptureSession>()
        every { owner.usableLocked(any()) } returns true
        every { owner.recycleLocked(any()) } just runs
        val padded = ByteArray(bytes.size + 13) { 0x7f }
        bytes.copyInto(padded, destinationOffset = 7)
        val view = ByteBuffer.wrap(padded, 7, bytes.size).slice()
        val frame = ScreenFrame(owner, view, size, mockk(), 1L, Any())
        synchronized(encoder.gate) { encoder.publishLocked(frame, null) }
        try {
            test()
        } finally {
            synchronized(encoder.gate) { encoder.publishLocked(null, null) }
        }
    }

    private class Signal(val reason: CloseReason?)

    inner class Peer(size: FramebufferSize, callback: (CloseReason?) -> Unit) {
        private val events = LinkedBlockingQueue<Signal>()
        private val encodings = EncodingPreferences()
        private var claimedLease: PollResult.Prepared? = null
        val viewer = encoder.openViewer(size) { reason ->
            if (reason == null) encoderWorkers.add(Thread.currentThread())
            events.add(Signal(reason))
            callback(reason)
        }
        val decoder = RfbDecoder()

        fun request(rect: UpdateRect = wholeFrame, incremental: Boolean = false) = viewer.request(rect, incremental)

        fun setEncodings(vararg ids: Int) {
            encodings.reset()
            for (id in ids) encodings.add(id)
            viewer.setEncodings(encodings)
        }

        fun awaitSignal(reason: CloseReason? = null) {
            val signal = checkNotNull(events.poll(TIMEOUT_MS, TimeUnit.MILLISECONDS)) { "No viewer signal" }
            assertEquals(reason, signal.reason)
        }

        fun awaitAndClaim(): PollResult.Prepared {
            check(claimedLease == null)
            awaitSignal()
            return pollReady()
        }

        fun pollReady(): PollResult.Prepared {
            check(claimedLease == null)
            return assertIs<PollResult.Prepared>(viewer.poll()).also { claimedLease = it }
        }

        fun awaitAndBeginWrite(): WriteResult.Ready = assertIs<WriteResult.Ready>(awaitAndClaim().beginWrite())

        fun finish(outcome: DeliveryOutcome = DeliveryOutcome.Sent) {
            val lease = checkNotNull(claimedLease)
            claimedLease = null
            lease.finish(outcome)
        }

        fun receive(format: PixelFormat = rgba): List<DecodedRectangle> {
            val bytes = awaitAndBeginWrite().readBytes()
            finish()
            return decoder.decode(bytes, format)
        }

        fun assertClosed(reason: CloseReason) {
            awaitSignal(reason)
            assertEquals(reason, assertIs<PollResult.Closed>(viewer.poll()).reason)
        }

        fun release() {
            claimedLease?.finish(DeliveryOutcome.Failed)
            decoder.close()
        }
    }

    override fun close() {
        encoder.close()
        peers.forEach { it.release() }
        encoderWorkers.forEach { it.awaitExit() }
    }

    internal companion object {
        val wholeFrame = UpdateRect(0, 0, 65535, 65535)
        fun standbyLogo(): VncLogo = VncLogo(1, 1, IntArray(1), 0xff123456.toInt())
    }
}
