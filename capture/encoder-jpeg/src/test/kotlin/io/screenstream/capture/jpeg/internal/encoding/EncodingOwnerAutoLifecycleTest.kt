package io.screenstream.capture.jpeg.internal.encoding

import android.graphics.Bitmap
import android.os.Build
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkStatic
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.encoder.EncoderInputFailure
import io.screenstream.capture.encoder.EncodingInputSettlement
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.jpeg.internal.output.JpegOutput
import io.screenstream.capture.testutil.ControlledNonInlineDispatcher
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
internal class EncodingOwnerAutoLifecycleTest {
    private val layout = Rgba8888Layout.create(widthPx = 4, heightPx = 2)

    // Verification: ENC-02
    // Verification: ENC-06
    // Verification: ENC-09
    @Test
    fun sameShapeFallbackKeepsExactNativeCarrierThroughFrameworkCompression() {
        val bitmap = spyk(Bitmap.createBitmap(layout.widthPx, layout.heightPx, Bitmap.Config.ARGB_8888))
        val bitmapFailure = IllegalStateException("fallback Bitmap allocation failed")
        val native = rejectingNativeFacade()
        var bitmapRequests = 0
        var frameworkEncodes = 0
        val encoded = try {
            mockkStatic(Bitmap::class)
            every { Bitmap.createBitmap(any<Int>(), any<Int>(), Bitmap.Config.ARGB_8888) } answers {
                assertEquals(layout.widthPx, firstArg<Int>())
                assertEquals(layout.heightPx, secondArg<Int>())
                if (bitmapRequests++ == 0) throw bitmapFailure
                bitmap
            }
            every { bitmap.compress(Bitmap.CompressFormat.JPEG, 80, any()) } answers {
                frameworkEncodes++
                assertSame(native.allocatedCarrier, native.compressedCarriers.single())
                assertTrue(native.freeAttempts.isEmpty())
                assertFalse(bitmap.isRecycled)
                callOriginal()
            }
            ControlledNonInlineDispatcher().use { dispatcher ->
                val owner = EncodingOwner(dispatcher, { 0L }, JpegOutput(), native)
                try {
                    prepareReadyJpegLayout(owner, dispatcher, layout)
                    val original = owner.borrowJpegInputForTest()
                    assertSame(EncodingResult.TargetReadinessInvalidated, original.encodeOpaqueRgbaForTest(dispatcher))
                    assertEquals(0, bitmapRequests)
                    assertEquals(0, frameworkEncodes)
                    assertBorrowFails(owner)

                    val failed = checkNotNull(prepareJpegLayout(owner, dispatcher, layout))
                    assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
                    assertSame(bitmapFailure, failed.cause)
                    assertBorrowFails(owner)
                    assertTrue(native.freeAttempts.isEmpty())

                    prepareReadyJpegLayout(owner, dispatcher, layout)
                    val fallback = owner.borrowJpegInputForTest()
                    val result = fallback.encodeOpaqueRgbaForTest(dispatcher)
                    assertSame(original.carrier, fallback.carrier)
                    assertSame(original.buffer, fallback.buffer)
                    assertSame(original.buffer, native.allocatedCarrier)
                    assertEquals(1, frameworkEncodes)

                    retire(owner, dispatcher) {
                        assertTrue(bitmap.isRecycled)
                        assertSame(original.buffer, native.freeAttempts.single())
                    }
                    result
                } finally {
                    owner.requestRetirement()
                    dispatcher.drainJpegWorkForTest()
                }
            }
        } finally {
            unmockkStatic(Bitmap::class)
            if (!bitmap.isRecycled) bitmap.recycle()
        }
        encoded.assertHostJpegDimensions(layout)
    }

    // Verification: ENC-06
    @Test
    fun retryAfterFirstBitmapAllocationFailureReentersBackendSelection() {
        val bitmap = Bitmap.createBitmap(layout.widthPx, layout.heightPx, Bitmap.Config.ARGB_8888)
        val bitmapFailure = IllegalStateException("initial Bitmap allocation failed")
        val unavailable = NativeJpegProcess.LibraryLoadStatus.CleanUnavailable
        val native = RecordingNativeJpegFacade(
            libraryStatus = unavailable,
            probe = { throw AssertionError("Clean-unavailable load attempted a capability probe") },
        )
        var bitmapRequests = 0
        val encoded = try {
            mockkStatic(Bitmap::class)
            every { Bitmap.createBitmap(layout.widthPx, layout.heightPx, Bitmap.Config.ARGB_8888) } answers {
                if (bitmapRequests++ == 0) throw bitmapFailure
                bitmap
            }
            ControlledNonInlineDispatcher().use { dispatcher ->
                val owner = EncodingOwner(dispatcher, { 0L }, JpegOutput(), native)
                try {
                    val failed = checkNotNull(prepareJpegLayout(owner, dispatcher, layout))
                    assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
                    assertSame(bitmapFailure, failed.cause)
                    assertBorrowFails(owner)
                    assertEquals(listOf(unavailable), native.loads)

                    prepareReadyJpegLayout(owner, dispatcher, layout)
                    val result = owner.borrowJpegInputForTest().encodeOpaqueRgbaForTest(dispatcher)
                    assertEquals(listOf(unavailable, unavailable), native.loads)
                    assertEquals(0, native.capabilityChecks)
                    retire(owner, dispatcher)
                    assertTrue(bitmap.isRecycled)
                    result
                } finally {
                    owner.requestRetirement()
                    dispatcher.drainJpegWorkForTest()
                }
            }
        } finally {
            unmockkStatic(Bitmap::class)
            if (!bitmap.isRecycled) bitmap.recycle()
        }
        encoded.assertHostJpegDimensions(layout)
    }

    // Verification: ENC-02
    // Verification: ENC-09
    @Test
    fun autoSafeRejectionInvalidatesReadinessUntilFrameworkPreparation() {
        val replacement = Rgba8888Layout.create(widthPx = 2, heightPx = 4)
        val bitmap = Bitmap.createBitmap(replacement.widthPx, replacement.heightPx, Bitmap.Config.ARGB_8888)
        val native = rejectingNativeFacade()
        var frameworkPrepared = false
        val encoded = try {
            mockkStatic(Bitmap::class)
            every { Bitmap.createBitmap(any<Int>(), any<Int>(), Bitmap.Config.ARGB_8888) } answers {
                assertEquals(replacement.widthPx, firstArg<Int>())
                assertEquals(replacement.heightPx, secondArg<Int>())
                assertSame(native.allocatedCarrier, native.freeAttempts.single())
                frameworkPrepared = true
                bitmap
            }
            ControlledNonInlineDispatcher().use { dispatcher ->
                val owner = EncodingOwner(dispatcher, { 0L }, JpegOutput(), native)
                try {
                    prepareReadyJpegLayout(owner, dispatcher, layout)
                    val original = owner.borrowJpegInputForTest()
                    assertSame(EncodingResult.TargetReadinessInvalidated, original.encodeOpaqueRgbaForTest(dispatcher))
                    assertFalse(frameworkPrepared)
                    assertTrue(native.freeAttempts.isEmpty())
                    assertBorrowFails(owner)

                    prepareReadyJpegLayout(owner, dispatcher, replacement)
                    assertTrue(frameworkPrepared)
                    assertSame(original.buffer, native.freeAttempts.single())
                    val successor = owner.borrowJpegInputForTest()
                    val result = successor.encodeOpaqueRgbaForTest(dispatcher)
                    assertNotSame(original.buffer, successor.buffer)
                    assertTrue(successor.carrier.layout.hasSameDimensionsAs(replacement))
                    assertEquals(replacement.byteCount, successor.buffer.capacity())
                    assertEquals(1, native.capabilityChecks)
                    assertSame(original.buffer, native.compressedCarriers.single())

                    retire(owner, dispatcher) {
                        assertTrue(bitmap.isRecycled)
                        assertSame(original.buffer, native.freeAttempts.single())
                    }
                    result
                } finally {
                    owner.requestRetirement()
                    dispatcher.drainJpegWorkForTest()
                }
            }
        } finally {
            unmockkStatic(Bitmap::class)
            if (!bitmap.isRecycled) bitmap.recycle()
        }
        encoded.assertHostJpegDimensions(replacement)
    }

    // Verification: ENC-02
    // Verification: ENC-09
    @Test
    fun retirementWaitsForNativeCarrierLoanAndFreesItOnce() {
        val native = rejectingNativeFacade()
        ControlledNonInlineDispatcher().use { dispatcher ->
            val owner = EncodingOwner(dispatcher, { 0L }, JpegOutput(), native)
            try {
                prepareReadyJpegLayout(owner, dispatcher, layout)
                val loan = owner.borrowJpegInputForTest()
                val retirements = mutableListOf<Result<Unit>>()
                var freedAtRetirement: ByteBuffer? = null
                try {
                    assertSame(loan.buffer, native.allocatedCarrier)
                    owner.requestRetirement { result ->
                        freedAtRetirement = native.freeAttempts.singleOrNull()
                        retirements += result
                    }
                    dispatcher.drainJpegWorkForTest()
                    assertEquals(emptyList(), retirements, "Retirement reported before the active loan returned")
                    assertTrue(native.freeAttempts.isEmpty())
                } finally {
                    assertSame(EncodingInputSettlement.Settled, loan.discard())
                }

                dispatcher.drainJpegWorkForTest()
                retirements.single().getOrThrow()
                assertSame(loan.buffer, freedAtRetirement)
                assertBorrowFails(owner)
                retire(owner, dispatcher)
                assertSame(loan.buffer, native.freeAttempts.single())
            } finally {
                owner.requestRetirement()
                dispatcher.drainJpegWorkForTest()
            }
        }
    }

    // Verification: ENC-05
    @Test
    fun retirementSubmissionRejectionReportsSameCauseToWaitingAndLaterClose() {
        val native = rejectingNativeFacade()
        ControlledNonInlineDispatcher().use { dispatcher ->
            val owner = EncodingOwner(dispatcher, { 0L }, JpegOutput(), native)
            try {
                prepareReadyJpegLayout(owner, dispatcher, layout)
                val loan = owner.borrowJpegInputForTest()
                val cause = IllegalStateException("retirement dispatch failed")
                val retirements = mutableListOf<Result<Unit>>()
                try {
                    assertSame(loan.buffer, native.allocatedCarrier)
                    owner.requestRetirement { retirements += it }
                    assertEquals(emptyList(), retirements, "Retirement reported before the active loan returned")
                    dispatcher.enqueueThrow(cause)
                } finally {
                    assertSame(EncodingInputSettlement.Settled, loan.discard())
                }
                assertSame(cause, retirements.single().exceptionOrNull())

                owner.requestRetirement { retirements += it }
                assertEquals(2, retirements.size)
                assertSame(cause, retirements.last().exceptionOrNull())
                assertEquals(0, dispatcher.unscheduledAcceptedTaskCount())
                assertTrue(native.freeAttempts.isEmpty())
                assertBorrowFails(owner)
            } finally {
                owner.requestRetirement()
                dispatcher.drainJpegWorkForTest()
            }
        }
    }

    private fun rejectingNativeFacade(): RecordingNativeJpegFacade = RecordingNativeJpegFacade(layout = layout) { _, wire ->
        wire.putLong(0, 7L)
        wire.putLong(8, 1L)
    }

    private fun retire(
        owner: EncodingOwner,
        dispatcher: ControlledNonInlineDispatcher,
        onRetirement: () -> Unit = {},
    ) {
        val results = mutableListOf<Result<Unit>>()
        owner.requestRetirement { result ->
            onRetirement()
            results += result
        }
        dispatcher.drainJpegWorkForTest()
        results.single().getOrThrow()
    }

    private fun assertBorrowFails(owner: EncodingOwner) {
        val outcome = owner.tryBorrow()
        (outcome as? JpegEncodingInput)?.discard()
        val failed = assertIs<EncoderInputFailure>(outcome, "JPEG owner unexpectedly allowed a borrow")
        assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
    }
}
