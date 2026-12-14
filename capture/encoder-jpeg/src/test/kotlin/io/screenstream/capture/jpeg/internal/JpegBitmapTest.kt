package io.screenstream.capture.jpeg.internal

import android.graphics.Bitmap
import android.graphics.ColorSpace
import io.mockk.every
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.jpeg.JpegBackendMode
import io.screenstream.capture.jpeg.RgbaSessionFixture
import io.screenstream.capture.jpeg.TIMEOUT_MS
import io.screenstream.capture.jpeg.awaitSignal
import io.screenstream.capture.jpeg.latest
import io.screenstream.capture.jpeg.withSession
import io.screenstream.capture.sink.Handback
import io.screenstream.capture.sink.Rgba8888Layout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
internal class JpegBitmapTest {
    @Test
    fun paddedBitmapReceivesOpaqueArgbRowsInOrder() = withSession(JpegBackendMode.FrameworkOnly) {
        val stride = layout.rowByteCount + 4
        every { bitmap.rowBytes } returns stride
        every { bitmap.byteCount } returns stride * layout.heightPx
        every { bitmap.allocationByteCount } returns stride * layout.heightPx
        val rows = mutableListOf<Pair<Int, List<Int>>>()
        every { bitmap.setPixels(any(), 0, layout.widthPx, 0, any(), layout.widthPx, 1) } answers {
            // The scratch row is overwritten for the next call.
            rows.add(arg<Int>(4) to firstArg<IntArray>().toList())
        }
        start()
        val loan = input.loan()
        val colors = listOf(0x1234ef, 0xa503ff, 0x77e6ba, 0xff8053, 0x0314ec, 0xfab001)
        for (rgb in colors) {
            loan.buffer.put((rgb shr 16).toByte()).put((rgb shr 8).toByte()).put(rgb.toByte()).put(0xff.toByte())
        }
        loan.buffer.flip()
        submitPixels(loan, grantNs = 123)
        awaitCounts(1, 1)
        val expected = colors.map { it or 0xff000000.toInt() }.chunked(layout.widthPx)
        assertEquals(listOf(0 to expected[0], 1 to expected[1]), rows)
    }

    @Test
    fun cutoffDuringBitmapRetirementRejectsReplacementBeforeRecycleReturns() = withSession(JpegBackendMode.FrameworkOnly) {
        val retiring = barrier()
        beforeRecycle = { retiring.stopHere() }
        start()
        submit(1)
        awaitCounts(1, 1)
        pause(lost = true, rateChanged = false)
        val pending = requestPreparation(Rgba8888Layout.create(layout.heightPx, layout.widthPx))
        retiring.awaitEntry()
        cutoff()
        pending.assertClosedRejection()
        retiring.release()
        joinWorker()
        assertTrue(bitmap.isRecycled)
    }

    @Test
    fun admissionClosingDuringBitmapRetirementRejectsReplacementAfterRecycleReturns() = withSession(JpegBackendMode.FrameworkOnly) {
        val retiring = barrier()
        beforeRecycle = { retiring.stopHere() }
        start()
        submit(1)
        awaitCounts(1, 1)
        pause(lost = true, rateChanged = false)
        val pending = requestPreparation(Rgba8888Layout.create(layout.heightPx, layout.widthPx))
        retiring.awaitEntry()
        closeAdmission()
        assertEquals(0, pending.reports.get())
        retiring.release()
        pending.assertClosedRejection()
        joinWorker()
        assertTrue(bitmap.isRecycled)
    }

    @Test
    fun cutoffDuringBitmapCopyAllowsEncodingWithoutPublication() = withSession(JpegBackendMode.FrameworkOnly) {
        val copying = barrier()
        beforeCopy = { copying.stopHere() }
        start()
        submit(7)
        copying.awaitEntry()
        cutoff()
        copying.release()
        joinWorker()
        assertEquals(listOf(7 to 80), frameworkCalls.toList())
        awaitCounts(1, 0)
    }

    @Test
    fun pixelCopyFailureBelongsToOriginalPreparation() = withSession(JpegBackendMode.FrameworkOnly) {
        start()
        submit(1)
        awaitCounts(1, 1)

        val original = input
        val failure = IllegalStateException("pixel copy")
        val copying = barrier()
        beforeCopy = {
            copying.stopHere()
            throw failure
        }
        submit(2)
        copying.awaitEntry()
        val replacement = requestPreparation()
        copying.release()
        val report = checkNotNull(original.failures.poll(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        assertSame(ScreenCaptureProblem.InternalFailure, report.problem)
        assertSame(failure, report.cause)
        replacement.reported.awaitSignal()
        assertNull(replacement.rejection)
        latest().checkFrame(1, 80, revision.info)

        // The cached JPEG survived, but the failed copy may have overwritten part of the bitmap.
        beforeCopy = {}
        pause()
        assertTrue(encoder.tryUpdateQuality(65))
        resumeAndDrain()
        awaitCounts(1, 1, failed = 1)
        assertEquals(listOf(1 to 80), frameworkCalls.toList())

        submit(3)
        awaitCounts(2, 2, failed = 1)
        assertEquals(listOf(1 to 80, 3 to 65), frameworkCalls.toList())
        latest().checkFrame(3, 65, revision.info)
    }

    @Test
    fun bitmapAllocationFailureReportsResourceExhaustion() = withSession(JpegBackendMode.FrameworkOnly) {
        val failure = OutOfMemoryError("bitmap allocation")
        every { Bitmap.createBitmap(layout.widthPx, layout.heightPx, Bitmap.Config.ARGB_8888) } throws failure
        assertSame(failure, checkFrameworkFailure(ScreenCaptureProblem.ResourceExhausted))
    }

    @Test
    fun bitmapValidationFailuresAreInternalAndRecycleTheBitmap() {
        withSession(JpegBackendMode.FrameworkOnly) {
            val failure = OutOfMemoryError("bitmap validation")
            every { bitmap.rowBytes } throws failure
            assertSame(failure, checkFrameworkFailure(ScreenCaptureProblem.InternalFailure))
            assertTrue(bitmap.isRecycled)
        }

        fun checkInvalidBitmap(configure: RgbaSessionFixture.() -> Unit) = withSession(JpegBackendMode.FrameworkOnly) {
            configure()
            assertIs<IllegalStateException>(checkFrameworkFailure(ScreenCaptureProblem.InternalFailure))
            assertTrue(bitmap.isRecycled)
        }

        checkInvalidBitmap {
            // Keep both sizes consistent with the short stride so only the stride check can reject it.
            val stride = layout.rowByteCount - 4
            every { bitmap.rowBytes } returns stride
            every { bitmap.byteCount } returns stride * layout.heightPx
            every { bitmap.allocationByteCount } returns stride * layout.heightPx
        }
        checkInvalidBitmap { every { bitmap.byteCount } returns layout.byteCount - 1 }
        checkInvalidBitmap { every { bitmap.allocationByteCount } returns layout.byteCount - 1 }
        checkInvalidBitmap { every { bitmap.colorSpace } returns ColorSpace.get(ColorSpace.Named.DISPLAY_P3) }
    }

    @Test
    fun pixelCopyOutOfMemoryIsInternal() = withSession(JpegBackendMode.FrameworkOnly) {
        val failure = OutOfMemoryError("pixel copy")
        beforeCopy = { throw failure }
        assertSame(failure, checkFrameworkFailure(ScreenCaptureProblem.InternalFailure))
    }

    @Test
    fun recycleFailureTakesPrecedenceOverBitmapValidationFailure() = withSession(JpegBackendMode.FrameworkOnly) {
        val validation = IllegalStateException("bitmap validation")
        val cleanup = OutOfMemoryError("bitmap cleanup")
        every { bitmap.rowBytes } throws validation
        every { bitmap.recycle() } throws cleanup
        assertSame(cleanup, checkFrameworkFailure(ScreenCaptureProblem.InternalFailure))
        assertSame(validation, cleanup.suppressed.single())
    }

    private fun RgbaSessionFixture.checkFrameworkFailure(problem: ScreenCaptureProblem): Throwable? {
        start()
        val first = input.loan()
        submit(1, loan = first)
        val report = checkNotNull(input.failures.poll(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        assertSame(problem, report.problem)
        val returned = input.loan()
        assertSame(first.buffer, returned.buffer)
        assertSame(Handback.Done, returned.discard())
        awaitCounts(0, 0, failed = 1)
        assertTrue(frameworkCalls.isEmpty())
        return report.cause
    }
}
