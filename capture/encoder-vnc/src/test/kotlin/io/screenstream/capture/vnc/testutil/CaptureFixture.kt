package io.screenstream.capture.vnc.testutil

import io.mockk.every
import io.mockk.mockk
import io.screenstream.capture.CaptureGeometry
import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.ImageRect
import io.screenstream.capture.ImageSize
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.encoder.CaptureInputChange
import io.screenstream.capture.encoder.CaptureRevision
import io.screenstream.capture.encoder.EncoderInputEvents
import io.screenstream.capture.encoder.EncoderInputFailure
import io.screenstream.capture.encoder.EncoderInputResult
import io.screenstream.capture.encoder.EncodingInputSettlement
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.vnc.RfbEncoding
import io.screenstream.capture.vnc.RfbRectangle
import io.screenstream.capture.vnc.RfbTrueColorPixelFormat
import io.screenstream.capture.vnc.VncCaptureEncoder
import io.screenstream.capture.vnc.VncEncodingSession
import io.screenstream.capture.vnc.VncFrameInfo
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class CaptureFixture(
    width: Int,
    height: Int,
    private val worker: QueuedExecutor? = null,
    allocate: (Int) -> ByteBuffer = ByteBuffer::allocateDirect,
) : AutoCloseable {
    val layout = Rgba8888Layout.create(width, height)
    val captureEncoder = if (worker == null) VncCaptureEncoder() else VncCaptureEncoder(worker, allocate)
    var admissionOpen = true
    val session = captureEncoder.createSession { admissionOpen }

    private val geometry = mockk<CaptureGeometry>()
    private val sourceRect = mockk<ImageRect>()
    private val imageSize = mockk<ImageSize> {
        every { widthPx } returns width
        every { heightPx } returns height
    }

    fun revision(
        captureParameters: ScreenCaptureParameters = ScreenCaptureParameters.DEFAULT,
        layout: Rgba8888Layout = this.layout,
    ): TestRevision {
        val size = if (layout.hasSameDimensionsAs(this.layout)) imageSize else mockk<ImageSize> {
            every { widthPx } returns layout.widthPx
            every { heightPx } returns layout.heightPx
        }
        return TestRevision(mockk<CaptureOutputInfo> {
            every { parameters } returns captureParameters
            every { captureGeometry } returns geometry
            every { appliedSourceRect } returns sourceRect
            every { finalImageSize } returns size
        })
    }

    fun prepareAndActivate(revision: TestRevision = revision(), events: TestInputEvents = TestInputEvents()): TestRevision {
        session.prepare(layout, events)
        dispatchPending()
        assertNull(events.awaitPreparation())
        activate(revision)
        dispatchPending()
        return revision
    }

    fun activate(revision: TestRevision) {
        session.onCaptureInputChanged(CaptureInputChange.Active(revision.engineRevision))
    }

    fun borrow(): EncoderInputResult.Borrowed = assertIs<EncoderInputResult.Borrowed>(session.tryBorrow())

    fun submit(
        revision: TestRevision,
        timeNs: Long = 100L,
        loan: EncoderInputResult.Borrowed = borrow(),
        layout: Rgba8888Layout = this.layout,
        rgbAt: (x: Int, y: Int) -> Int,
    ): VncFrameInfo {
        val before = captureEncoder.latestFrameInfo.value
        fillLoan(loan, layout, rgbAt)
        assertSame(EncodingInputSettlement.Settled, submitLoan(loan, revision, timeNs))
        dispatchPending()
        return runBlocking {
            withTimeout(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS)) {
                assertNotNull(captureEncoder.latestFrameInfo.first { it != null && it !== before })
            }
        }
    }

    fun fillLoan(
        loan: EncoderInputResult.Borrowed,
        layout: Rgba8888Layout = this.layout,
        rgbAt: (x: Int, y: Int) -> Int,
    ) {
        for (y in 0 until layout.heightPx) {
            for (x in 0 until layout.widthPx) {
                val rgb = rgbAt(x, y)
                val offset = y * layout.rowByteCount + x * Rgba8888Layout.BYTES_PER_PIXEL
                loan.buffer.put(offset, (rgb ushr 16).toByte())
                loan.buffer.put(offset + 1, (rgb ushr 8).toByte())
                loan.buffer.put(offset + 2, rgb.toByte())
                loan.buffer.put(offset + 3, 0xff.toByte())
            }
        }
    }

    fun submitLoan(loan: EncoderInputResult.Borrowed, revision: TestRevision, timeNs: Long): EncodingInputSettlement =
        loan.submit(revision.engineRevision, timeNs) { error("Synchronous handback has no deferred completion") }

    fun assertCompatibleLoan(loan: EncoderInputResult.Borrowed, layout: Rgba8888Layout = this.layout) {
        assertTrue(loan.buffer.isDirect)
        assertFalse(loan.buffer.isReadOnly)
        assertEquals(0, loan.buffer.position())
        assertEquals(layout.byteCount, loan.buffer.limit())
        assertEquals(layout.byteCount, loan.buffer.capacity())
    }

    fun encodeRaw(
        peer: VncEncodingSession,
        frame: VncFrameInfo,
        rectangle: RfbRectangle = RfbRectangle(0, 0, 1, 1),
    ): ByteArray? = peer.encode(captureEncoder, frame, rectangle, rgb888(), RfbEncoding.Raw)

    fun encodeZrle(
        peer: VncEncodingSession,
        frame: VncFrameInfo,
        rectangle: RfbRectangle = RfbRectangle(0, 0, layout.widthPx, layout.heightPx),
        pixelFormat: RfbTrueColorPixelFormat = rgb888(),
    ): ByteArray = assertNotNull(peer.encode(captureEncoder, frame, rectangle, pixelFormat, RfbEncoding.Zrle))

    fun withBusyInput(revision: TestRevision, onBusy: (VncFrameInfo) -> Unit) {
        fun holdEarlierFrames(current: VncFrameInfo, red: Int, remaining: Int) {
            when (val result = session.tryBorrow()) {
                EncoderInputResult.Busy -> onBusy(current)
                is EncoderInputResult.Borrowed -> GatedZrleEncode(this, current).use { reader ->
                    assertTrue(remaining > 0, "The capture run never reported input backpressure")
                    reader.awaitEntry()
                    val next = submit(revision, loan = result) { _, _ -> ((red + 1) shl 16) or 0x3456 }
                    holdEarlierFrames(next, red + 1, remaining - 1)
                    reader.finishAndAssertSinglePixel(bytes(red, 0x34, 0x56))
                }

                else -> error("Unexpected borrow result: $result")
            }
        }

        val first = submit(revision) { _, _ -> 0x123456 }
        // Create legal, ordered handbacks until the Engine sees backpressure.
        holdEarlierFrames(first, red = 0x12, remaining = 16)
    }

    fun dispatchPending() {
        worker?.drain()
    }

    override fun close() {
        session.requestClose()
        dispatchPending()
    }
}

internal class TestRevision(val outputInfo: CaptureOutputInfo) {
    @Volatile
    var status = CaptureRevision.Status.Active

    val engineRevision = mockk<CaptureRevision> {
        every { outputInfo } returns this@TestRevision.outputInfo
        every { status } answers { this@TestRevision.status }
    }
}

internal class TestInputEvents : EncoderInputEvents {
    private val prepared = CountDownLatch(1)
    val preparations = CopyOnWriteArrayList<EncoderInputFailure?>()
    private val available = AtomicInteger()
    val availableCount: Int get() = available.get()

    fun awaitPreparation(): EncoderInputFailure? {
        prepared.awaitSignal()
        return preparations.single()
    }

    override fun prepared(failure: EncoderInputFailure?) {
        preparations += failure
        prepared.countDown()
    }

    override fun inputAvailable() {
        available.incrementAndGet()
    }

    override fun failed(cause: Exception) {
        throw AssertionError("Unexpected Engine input failure", cause)
    }
}

internal class QueuedExecutor : Executor {
    private val pending = ConcurrentLinkedQueue<Runnable>()

    override fun execute(command: Runnable) {
        pending.add(command)
    }

    fun drain() {
        while (true) {
            val task = pending.poll() ?: return
            task.run()
        }
    }
}

internal const val TIMEOUT_SECONDS = 5L

internal fun CountDownLatch.awaitSignal() {
    assertTrue(await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "Timed out waiting for the test gate")
}
