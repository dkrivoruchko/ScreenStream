package io.screenstream.capture.jpeg

import android.content.Context
import android.graphics.Bitmap
import android.media.projection.MediaProjection
import android.os.Build
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkStatic
import io.mockk.verify
import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.ScreenCaptureEngine
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.encoder.CaptureInputChange
import io.screenstream.capture.encoder.CaptureRevision
import io.screenstream.capture.encoder.EncoderInputEvents
import io.screenstream.capture.encoder.EncoderInputFailure
import io.screenstream.capture.encoder.EncoderInputResult
import io.screenstream.capture.encoder.EncoderSession
import io.screenstream.capture.encoder.EncodingInputSettlement
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.encoder.TransferredInputResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.OutputStream
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
internal class JpegEncoderTest {
    // Verification: API-01
    @Test
    fun jpegOptionsValidateQualityAndUseValueEquality() {
        assertEquals(80, JpegOptions().quality)
        assertEquals(0, JpegOptions(quality = 0).quality)
        assertEquals(100, JpegOptions(quality = 100).quality)
        assertFailsWith<IllegalArgumentException> { JpegOptions(quality = -1) }
        assertFailsWith<IllegalArgumentException> { JpegOptions(quality = 101) }

        val options = JpegOptions(quality = 43)
        val equalOptions = JpegOptions(quality = 43)
        assertEquals(options, equalOptions)
        assertEquals(options.hashCode(), equalOptions.hashCode())
        assertNotEquals(options, JpegOptions(quality = 80))
    }

    // Verification: SES-06
    @Test
    @Config(sdk = [Build.VERSION_CODES.CINNAMON_BUN])
    fun filledInputUsesTheOptionsCurrentAtSubmissionForCodecAndFrame() = runBlocking {
        val layout = Rgba8888Layout.create(2, 2)
        val compressorQualities = Collections.synchronizedList(mutableListOf<Int>())
        withFrameworkBitmap(
            layout,
            compress = { quality, output ->
                compressorQualities += quality
                output.write(quality)
            },
        ) { bitmap, retired ->
            val jpeg = JpegEncoder(backendMode = JpegBackendMode.FrameworkOnly, initialOptions = JpegOptions(42))
            jpeg.updateOptions(JpegOptions(55))
            val session = jpeg.createSession { true }
            val revision = activeRevision()
            val received = CompletableDeferred<FrameSnapshot>()
            val entries = AtomicInteger()
            val settlements = mutableListOf<TransferReceipt>()
            var registration: JpegFrameRegistration? = null
            var openLoan: EncoderInputResult.Borrowed? = null
            var prepared = false
            try {
                session.prepareReady(layout)
                prepared = true
                session.onCaptureInputChanged(CaptureInputChange.Active(revision))

                for ((index, quality) in listOf(55, 65).withIndex()) {
                    val loan = assertIs<EncoderInputResult.Borrowed>(session.tryBorrow())
                    openLoan = loan
                    loan.fillOpaque(layout, red = 0x20 + index)
                    if (index == 1) {
                        // The first frame committed without a consumer. Change the quality of the second fill before handback.
                        jpeg.updateOptions(JpegOptions(quality))
                        registration = jpeg.registerFrameConsumer { frame ->
                            entries.incrementAndGet()
                            runCatching { frame.snapshot() }.fold(received::complete, received::completeExceptionally)
                        }
                    }
                    val receipt = TransferReceipt()
                    settlements += receipt
                    val submitted = loan.submit(revision, presentationTimeNs = 0L, receipt::record)
                    openLoan = null
                    assertSame(EncodingInputSettlement.Transferred, submitted)
                    assertSame(EncodingInputSettlement.Settled, withTimeout(TIMEOUT) { receipt.result.await() })
                }

                val (bytes, outputInfo, options, sequence) = withTimeout(TIMEOUT) { received.await() }
                assertEquals(2L, sequence)
                assertEquals(JpegOptions(65), options)
                assertEquals(listOf(65.toByte()), bytes)
                assertSame(revision.outputInfo, outputInfo)
            } finally {
                openLoan?.discard()
                session.requestClose()
                registration?.let { withTimeout(TIMEOUT) { it.unregister() } }
                if (prepared) {
                    withTimeout(TIMEOUT) { retired.await() }
                    assertTrue(bitmap.isRecycled)
                }
            }
            assertEquals(1, entries.get())
            assertEquals(listOf(55, 65), synchronized(compressorQualities) { compressorQualities.toList() })
            assertEquals(listOf(1, 1), settlements.map { it.count.get() })
        }
    }

    // Verification: UNR-06
    @Test
    @Config(sdk = [Build.VERSION_CODES.CINNAMON_BUN])
    fun codecRetiresWhileConsumerHoldsTheSharedWorkerHandoff() = runBlocking {
        val layout = Rgba8888Layout.create(2, 2)
        withFrameworkBitmap(layout, compress = { _, output -> output.write(1) }) { bitmap, retired ->
            val jpeg = JpegEncoder(backendMode = JpegBackendMode.FrameworkOnly)
            val session = jpeg.createSession(isAdmissionOpen = { true })
            val revision = activeRevision()
            val receipt = TransferReceipt()
            val callbackEntered = CompletableDeferred<Thread>()
            val callbackSnapshots = CompletableDeferred<Pair<FrameSnapshot, FrameSnapshot>>()
            val releaseCallback = CountDownLatch(1)
            val registration = jpeg.registerFrameConsumer { frame ->
                val observations = runCatching {
                    val before = frame.snapshot()
                    callbackEntered.complete(Thread.currentThread())
                    check(releaseCallback.await(15L, TimeUnit.SECONDS)) { "Held JPEG callback was not released" }
                    before to frame.snapshot()
                }
                observations.onFailure { callbackEntered.completeExceptionally(it) }
                observations.fold(callbackSnapshots::complete, callbackSnapshots::completeExceptionally)
            }
            var prepared = false
            try {
                session.prepareReady(layout)
                prepared = true
                session.onCaptureInputChanged(CaptureInputChange.Active(revision))
                val loan = assertIs<EncoderInputResult.Borrowed>(session.tryBorrow())
                loan.fillOpaque(layout, red = 0x20)
                assertSame(EncodingInputSettlement.Transferred, loan.submit(revision, 0L, receipt::record))
                assertSame(EncodingInputSettlement.Settled, withTimeout(TIMEOUT) { receipt.result.await() })
                val callbackThread = withTimeout(TIMEOUT) { callbackEntered.await() }

                val unregistered = this@runBlocking.async(start = CoroutineStart.UNDISPATCHED) { registration.unregister() }
                session.requestCutoff()

                assertNotSame(callbackThread, withTimeout(TIMEOUT) { retired.await() })
                yield()
                assertTrue(bitmap.isRecycled)
                assertFalse(callbackSnapshots.isCompleted)
                assertFalse(unregistered.isCompleted)
                assertFailsWith<IllegalStateException> { jpeg.registerFrameConsumer {} }

                releaseCallback.countDown()
                val (before, after) = withTimeout(TIMEOUT) { callbackSnapshots.await() }
                assertEquals(listOf(1.toByte()), before.bytes)
                assertEquals(before, after)
                withTimeout(TIMEOUT) { unregistered.await() }
            } finally {
                releaseCallback.countDown()
                session.requestClose()
                withTimeout(TIMEOUT) { registration.unregister() }
                if (prepared) withTimeout(TIMEOUT) { retired.await() }
            }
        }
    }

    // Verification: SES-08
    @Test
    fun engineStopsAnUnstartedJpegSessionAndReleasesRegistration() = runBlocking {
        val projection = mockk<MediaProjection>(relaxed = true)
        val jpeg = JpegEncoder()
        val session = ScreenCaptureEngine.createSession(
            context = mockk<Context>(),
            mediaProjection = projection,
            encoder = jpeg,
            captureMetricsSource = { error("No subscription before start") },
        )
        assertSame(ScreenCaptureState.NotStarted, session.state.value)
        val entries = AtomicInteger()
        val registration = jpeg.registerFrameConsumer { entries.incrementAndGet() }

        withTimeout(TIMEOUT) {
            session.stop()
            registration.unregister()
        }

        val stopped = assertIs<ScreenCaptureState.Stopped>(session.state.value)
        assertSame(ScreenCaptureStopReason.Requested, stopped.reason)
        assertEquals(0L, jpeg.stats.value.committedFrameCount)
        assertEquals(0, entries.get())
        assertFailsWith<IllegalStateException> { jpeg.registerFrameConsumer {} }
        verify(exactly = 1) { projection.stop() }
    }

    private suspend fun withFrameworkBitmap(
        layout: Rgba8888Layout,
        compress: (Int, OutputStream) -> Unit,
        block: suspend (Bitmap, CompletableDeferred<Thread>) -> Unit,
    ) {
        val bitmap = spyk(Bitmap.createBitmap(layout.widthPx, layout.heightPx, Bitmap.Config.ARGB_8888))
        val retired = CompletableDeferred<Thread>()
        every { bitmap.compress(Bitmap.CompressFormat.JPEG, any(), any()) } answers {
            compress(secondArg(), thirdArg())
            true
        }
        every { bitmap.recycle() } answers {
            callOriginal()
            retired.complete(Thread.currentThread())
        }
        mockkStatic(Bitmap::class)
        try {
            every { Bitmap.createBitmap(layout.widthPx, layout.heightPx, Bitmap.Config.ARGB_8888) } returns bitmap
            block(bitmap, retired)
        } finally {
            unmockkStatic(Bitmap::class)
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    private suspend fun EncoderSession.prepareReady(layout: Rgba8888Layout) {
        val caller = Thread.currentThread()
        val receipt = CompletableDeferred<Pair<EncoderInputFailure?, Thread>>()
        prepare(layout, object : EncoderInputEvents {
            override fun prepared(failure: EncoderInputFailure?) {
                check(receipt.complete(failure to Thread.currentThread()))
            }

            override fun inputAvailable() = error("Unexpected availability signal")

            override fun failed(cause: Exception) = error("Unexpected failure: $cause")
        })
        val (failure, worker) = withTimeout(TIMEOUT) { receipt.await() }
        assertNull(failure)
        assertNotSame(caller, worker)
    }

    private fun activeRevision(): CaptureRevision {
        val info = mockk<CaptureOutputInfo>()
        every { info.parameters } returns ScreenCaptureParameters.DEFAULT
        return mockk<CaptureRevision>().also {
            every { it.outputInfo } returns info
            every { it.status } returns CaptureRevision.Status.Active
        }
    }

    private fun EncoderInputResult.Borrowed.fillOpaque(layout: Rgba8888Layout, red: Int) {
        for (offset in 0 until layout.byteCount step Rgba8888Layout.BYTES_PER_PIXEL) {
            buffer.put(offset, red.toByte())
            buffer.put(offset + 1, 0x70)
            buffer.put(offset + 2, 0x50)
            buffer.put(offset + 3, 0xFF.toByte())
        }
    }

    private fun EncodedJpegFrame.snapshot() =
        FrameSnapshot(toByteArray().toList(), outputInfo, encoderOptions, sequence, outputTimestampElapsedRealtimeNanos)

    private data class FrameSnapshot(
        val bytes: List<Byte>,
        val outputInfo: CaptureOutputInfo,
        val options: JpegOptions,
        val sequence: Long,
        val timestampNanos: Long,
    )

    private class TransferReceipt {
        val count = AtomicInteger()
        val result = CompletableDeferred<TransferredInputResult>()

        fun record(settlement: TransferredInputResult) {
            count.incrementAndGet()
            result.complete(settlement)
        }
    }

    private companion object {
        val TIMEOUT = 5.seconds
    }
}
