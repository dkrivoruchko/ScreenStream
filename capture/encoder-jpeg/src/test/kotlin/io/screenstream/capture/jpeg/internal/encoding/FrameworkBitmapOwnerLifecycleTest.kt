package io.screenstream.capture.jpeg.internal.encoding

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.os.Build
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.spyk
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.jpeg.internal.encoding.resources.EncodingRetirement
import io.screenstream.capture.jpeg.internal.encoding.resources.FrameworkBitmapOwner
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
internal class FrameworkBitmapOwnerLifecycleTest {
    // Verification: ENC-06
    @Test
    fun bitmapCreationClassifiesExhaustionAndInternalFailureWithoutResidue() {
        fun assertFailure(failure: Throwable, expectedProblem: ScreenCaptureProblem) {
            val owner = FrameworkBitmapOwner(Rgba8888Layout.create(widthPx = 2, heightPx = 2))

            val creation = owner.allocateIntoPendingOwner(
                createArgb8888Bitmap = { _, _ -> throw failure },
            ) as FrameworkBitmapOwner.Creation.Failed

            assertSame(expectedProblem, creation.problem)
            assertSame(failure, creation.cause)
            assertNull(creation.retainedOwner)
        }

        assertFailure(OutOfMemoryError("bitmap allocation exhausted"), ScreenCaptureProblem.ResourceExhausted)
        assertFailure(IllegalStateException("bitmap allocation failed"), ScreenCaptureProblem.InternalFailure)
    }

    // Verification: ENC-06
    @Test
    fun rowScratchAllocationClassifiesFailuresAndRetainsBitmapForRetirement() {
        fun assertFailure(failure: Throwable, expectedProblem: ScreenCaptureProblem) {
            val layout = Rgba8888Layout.create(widthPx = 2, heightPx = 2)
            val bitmap = bitmapReportingRowPadding(layout)
            val owner = FrameworkBitmapOwner(layout)

            try {
                val creation = owner.allocateIntoPendingOwner(
                    createArgb8888Bitmap = { _, _ -> bitmap },
                ) { throw failure } as FrameworkBitmapOwner.Creation.Failed

                assertSame(expectedProblem, creation.problem)
                assertSame(failure, creation.cause)
                assertSame(owner, creation.retainedOwner)
                assertFalse(owner.beginUse())
                assertFalse(bitmap.isRecycled)
            } finally {
                assertSame(EncodingRetirement.Closed, owner.retireIfIdle())
            }
            assertTrue(bitmap.isRecycled)
        }

        assertFailure(OutOfMemoryError("row scratch allocation exhausted"), ScreenCaptureProblem.ResourceExhausted)
        assertFailure(IllegalStateException("row scratch allocation failed"), ScreenCaptureProblem.InternalFailure)
    }

    // Verification: ENC-06
    @Test
    fun transferToBitmapWithReportedRowPaddingPreservesExactVisiblePixels() {
        val layout = Rgba8888Layout.create(3, 2)
        val bitmap = bitmapReportingRowPadding(layout)
        // Only the reported storage is padded. Reject a raw copy even if the host backing could accept one.
        every { bitmap.copyPixelsFromBuffer(any()) } throws AssertionError("Padded Bitmap used a raw copy")
        val owner = FrameworkBitmapOwner(layout)
        val carrier = ByteBuffer.allocateDirect(layout.byteCount)
        val rgba = byteArrayOf(
            0xE0.toByte(), 0x20, 0x60, -1, 0x10, 0xC0.toByte(), 0x40, -1, 0x20, 0x50, 0xE0.toByte(), -1,
            0x90.toByte(), 0x20, 0x10, -1, 0x30, 0x80.toByte(), 0x60, -1, 0x60, 0x40, 0xA0.toByte(), -1,
        )
        val expected = intArrayOf(
            0xFFE02060.toInt(), 0xFF10C040.toInt(), 0xFF2050E0.toInt(),
            0xFF902010.toInt(), 0xFF308060.toInt(), 0xFF6040A0.toInt(),
        )
        rgba.forEachIndexed { offset, byte -> carrier.put(offset, byte) }

        try {
            val creation = owner.allocateIntoPendingOwner(createArgb8888Bitmap = { _, _ -> bitmap })
                    as FrameworkBitmapOwner.Creation.Created
            assertSame(owner, creation.owner)
            for (byteOrder in listOf(ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN)) {
                bitmap.eraseColor(0)
                assertTrue(owner.beginUse())
                owner.copyRgbaFromCarrier(carrier.order(byteOrder))

                val actual = IntArray(expected.size)
                bitmap.getPixels(actual, 0, layout.widthPx, 0, 0, layout.widthPx, layout.heightPx)
                assertContentEquals(expected, actual)
                assertEquals(0, carrier.position())
                assertEquals(layout.byteCount, carrier.limit())
                assertTrue(owner.finishUse())
            }
        } finally {
            if (owner.isInUse) owner.finishUse()
            assertSame(EncodingRetirement.Closed, owner.retireIfIdle())
        }
        assertTrue(bitmap.isRecycled)
    }

    // Verification: ENC-06
    @Test
    fun recycleWithoutRecycledStateRetainsOwnerAndDoesNotRetry() {
        val layout = Rgba8888Layout.create(2, 2)
        val bitmap = spyk(newValidBitmap(layout))
        var attempts = 0
        every { bitmap.recycle() } answers {
            attempts++
        }
        val owner = FrameworkBitmapOwner(layout)
        try {
            assertTrue(owner.allocateIntoPendingOwner(createArgb8888Bitmap = { _, _ -> bitmap }) is FrameworkBitmapOwner.Creation.Created)
            val retained = owner.retireIfIdle() as EncodingRetirement.Retained
            assertTrue(retained.cause is IllegalStateException)
            assertFalse(bitmap.isRecycled)
            assertFalse(owner.beginUse())

            val retried = owner.retireIfIdle() as EncodingRetirement.Retained
            assertSame(retained.cause, retried.cause)
            assertEquals(1, attempts)
        } finally {
            clearMocks(bitmap, answers = true)
            bitmap.recycle()
        }
    }

    // Verification: ENC-06
    @Test
    @Config(
        manifest = Config.NONE,
        sdk = [Build.VERSION_CODES.N, Build.VERSION_CODES.O, Build.VERSION_CODES.CINNAMON_BUN],
    )
    fun invalidBitmapAdoptionShapesAreRejectedOnApplicableApiBands() {
        val layout = Rgba8888Layout.create(2, 4)
        val exactByteCount = layout.byteCount
        val cases = mutableListOf(
            InvalidBitmapCase("wrong width") {
                Bitmap.createBitmap(layout.widthPx + 1, layout.heightPx, Bitmap.Config.ARGB_8888)
            },
            InvalidBitmapCase("wrong height") {
                Bitmap.createBitmap(layout.widthPx, layout.heightPx + 1, Bitmap.Config.ARGB_8888)
            },
            InvalidBitmapCase("non-ARGB_8888 config") {
                Bitmap.createBitmap(layout.widthPx, layout.heightPx, Bitmap.Config.RGB_565)
            },
            InvalidBitmapCase("immutable") {
                newValidBitmap(layout).also { bitmap -> shadowOf(bitmap).setMutable(false) }
            },
            InvalidBitmapCase("recycled") {
                newValidBitmap(layout).apply { recycle() }
            },
            InvalidBitmapCase("negative row byte count") {
                spyk(newValidBitmap(layout)).also { bitmap -> every { bitmap.rowBytes } returns -1 }
            },
            InvalidBitmapCase("negative byte count") {
                spyk(newValidBitmap(layout)).also { bitmap -> every { bitmap.byteCount } returns -1 }
            },
            InvalidBitmapCase("negative allocation byte count") {
                spyk(newValidBitmap(layout)).also { bitmap -> every { bitmap.allocationByteCount } returns -1 }
            },
            InvalidBitmapCase("row narrower than tight RGBA") {
                spyk(newValidBitmap(layout)).also { bitmap -> every { bitmap.rowBytes } returns (layout.rowByteCount - 1) }
            },
            InvalidBitmapCase("row storage exceeds Int range") {
                spyk(newValidBitmap(layout)).also { bitmap ->
                    // A narrowed Int product wraps to 8 and would match both reported byte counts.
                    every { bitmap.rowBytes } returns (Int.MAX_VALUE / 2 + 3)
                    every { bitmap.byteCount } returns 8
                    every { bitmap.allocationByteCount } returns 8
                }
            },
            InvalidBitmapCase("byte count differs from row storage") {
                spyk(newValidBitmap(layout)).also { bitmap ->
                    every { bitmap.byteCount } returns exactByteCount + 1
                    every { bitmap.allocationByteCount } returns exactByteCount + 1
                }
            },
            InvalidBitmapCase("allocation is smaller than byte count") {
                spyk(newValidBitmap(layout)).also { bitmap -> every { bitmap.allocationByteCount } returns exactByteCount - 1 }
            },
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            cases += InvalidBitmapCase("non-sRGB color space") {
                Bitmap.createBitmap(
                    layout.widthPx,
                    layout.heightPx,
                    Bitmap.Config.ARGB_8888,
                    true,
                    ColorSpace.get(ColorSpace.Named.DISPLAY_P3),
                ).also { bitmap -> assertEquals(ColorSpace.get(ColorSpace.Named.DISPLAY_P3), bitmap.colorSpace) }
            }
            cases += InvalidBitmapCase("null color space") {
                spyk(newValidBitmap(layout)).also { bitmap -> every { bitmap.colorSpace } returns null }
            }
        }

        for (case in cases) {
            val bitmap = case.createBitmap()
            val owner = FrameworkBitmapOwner(layout)
            try {
                val creation = owner.allocateIntoPendingOwner(createArgb8888Bitmap = { _, _ -> bitmap })
                        as? FrameworkBitmapOwner.Creation.Failed ?: error("${case.name}: invalid Bitmap was adopted")

                assertSame(ScreenCaptureProblem.InternalFailure, creation.problem, case.name)
                assertSame(owner, creation.retainedOwner, case.name)
                assertFalse(owner.beginUse(), case.name)
            } finally {
                assertSame(EncodingRetirement.Closed, owner.retireIfIdle(), case.name)
            }
            assertTrue(bitmap.isRecycled, "${case.name}: Bitmap was not recycled")
        }
    }

    private fun newValidBitmap(layout: Rgba8888Layout): Bitmap =
        Bitmap.createBitmap(layout.widthPx, layout.heightPx, Bitmap.Config.ARGB_8888)

    private fun bitmapReportingRowPadding(layout: Rgba8888Layout): Bitmap {
        val paddedRowBytes = layout.rowByteCount + Rgba8888Layout.BYTES_PER_PIXEL
        val paddedByteCount = paddedRowBytes * layout.heightPx
        return spyk(newValidBitmap(layout)).also { bitmap ->
            every { bitmap.rowBytes } returns paddedRowBytes
            every { bitmap.byteCount } returns paddedByteCount
            every { bitmap.allocationByteCount } returns paddedByteCount
        }
    }

    private class InvalidBitmapCase(
        val name: String,
        val createBitmap: () -> Bitmap,
    )
}
