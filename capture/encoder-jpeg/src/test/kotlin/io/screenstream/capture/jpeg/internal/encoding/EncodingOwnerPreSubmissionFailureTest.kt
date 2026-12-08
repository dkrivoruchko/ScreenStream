package io.screenstream.capture.jpeg.internal.encoding

import android.os.Build
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.encoder.EncoderInputFailure
import io.screenstream.capture.encoder.EncodingInputSettlement
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.jpeg.JpegBackendMode
import io.screenstream.capture.jpeg.internal.encoding.production.DefaultEncodingProductionFactory
import io.screenstream.capture.jpeg.internal.encoding.production.EncodingProductionFactory
import io.screenstream.capture.jpeg.internal.encoding.production.FrameworkJpegProduction
import io.screenstream.capture.jpeg.internal.encoding.production.NativeJpegProduction
import io.screenstream.capture.jpeg.internal.encoding.transaction.FrameworkEncodedTransaction
import io.screenstream.capture.jpeg.internal.encoding.transaction.NativeEncodedTransaction
import io.screenstream.capture.jpeg.internal.output.JpegOutput
import io.screenstream.capture.testutil.ControlledNonInlineDispatcher
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Injects constructor failures before worker submission and checks the exact loan's settlement and callback behavior. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
internal class EncodingOwnerPreSubmissionFailureTest {
    // Verification: ENC-03
    @Test
    fun frameworkTransactionConstructionExhaustionSettlesInputSynchronously() {
        exerciseConstructionFailure(
            JpegBackendMode.FrameworkOnly,
            FailurePoint.FrameworkTransaction,
            OutOfMemoryError("Framework transaction allocation exhausted"),
            ScreenCaptureProblem.ResourceExhausted,
        )
    }

    // Verification: ENC-03
    @Test
    fun nativeTransactionConstructionExhaustionSettlesInputSynchronously() {
        exerciseConstructionFailure(
            JpegBackendMode.Auto,
            FailurePoint.NativeTransaction,
            OutOfMemoryError("Native transaction allocation exhausted"),
            ScreenCaptureProblem.ResourceExhausted,
        )
    }

    // Verification: ENC-03
    @Test
    fun frameworkAndNativeProductionConstructionExceptionsFailInternallyAfterInputSettlement() {
        exerciseConstructionFailure(
            JpegBackendMode.FrameworkOnly,
            FailurePoint.FrameworkProduction,
            IllegalStateException("Framework production construction failed"),
            ScreenCaptureProblem.InternalFailure,
        )
        exerciseConstructionFailure(
            JpegBackendMode.Auto,
            FailurePoint.NativeProduction,
            IllegalStateException("Native production construction failed"),
            ScreenCaptureProblem.InternalFailure,
        )
    }

    // Verification: ENC-03
    @Test
    fun ordinaryTransactionConstructionExceptionEscapesBeforeSubmission() {
        exerciseConstructionFailure(
            JpegBackendMode.FrameworkOnly,
            FailurePoint.FrameworkTransaction,
            IllegalStateException("Framework transaction construction failed"),
            expectedProblem = null,
        )
    }

    // Verification: ENC-03
    @Test
    fun frameworkProductionConstructionOutOfMemoryEscapesWithoutTypedSettlement() {
        exerciseConstructionFailure(
            JpegBackendMode.FrameworkOnly,
            FailurePoint.FrameworkProduction,
            OutOfMemoryError("Framework production allocation exhausted"),
            expectedProblem = null,
        )
    }

    // Verification: ENC-03
    @Test
    fun nativeProductionConstructionThrowableEscapesWithoutTypedSettlement() {
        exerciseConstructionFailure(
            JpegBackendMode.Auto,
            FailurePoint.NativeProduction,
            object : Throwable("Native production construction failed") {},
            expectedProblem = null,
        )
    }

    private fun exerciseConstructionFailure(
        backendMode: JpegBackendMode,
        failurePoint: FailurePoint,
        failure: Throwable,
        expectedProblem: ScreenCaptureProblem?,
    ) {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val native = AvailableNativeJpegFacade()
            val owner = EncodingOwner(
                dispatcher = dispatcher,
                clock = { throw AssertionError("Construction failure entered codec work") },
                output = JpegOutput(),
                nativeJpeg = native,
                productionFactory = failingFactory(failurePoint, failure),
                backendMode = backendMode,
            )
            prepareReadyJpegLayout(owner, dispatcher, Rgba8888Layout.create(2, 2))
            val input = assertIs<JpegEncodingInput>(owner.tryBorrow())
            val attemptsBefore = dispatcher.dispatchAttempts()
            val results = mutableListOf<EncodingResult>()
            val submit = { input.submitForEncoding(jpegQuality = 80) { results += it } }

            if (expectedProblem == null) {
                assertSame(failure, assertFailsWith<Throwable> { submit() })
                assertInternalFailure(assertIs<EncoderInputFailure>(owner.tryBorrow()))
                assertInternalFailure(assertIs<EncoderInputFailure>(input.discard()))
                assertTrue(input.carrier.ownsReadyLoan(input))
            } else {
                val failed = assertIs<EncoderInputFailure>(submit())
                assertSame(expectedProblem, failed.problem)
                assertSame(failure, failed.cause)

                val successor = assertIs<JpegEncodingInput>(owner.tryBorrow())
                assertNotSame(input, successor)
                assertSame(input.carrier, successor.carrier)
                assertSame(input.buffer, successor.buffer)
                assertSame(EncodingInputSettlement.Settled, successor.discard())
            }
            assertEquals(attemptsBefore, dispatcher.dispatchAttempts())
            assertTrue(results.isEmpty())

            val retirements = mutableListOf<Result<Unit>>()
            owner.requestRetirement { retirements += it }
            if (expectedProblem == null) {
                assertEquals(attemptsBefore, dispatcher.dispatchAttempts())
                assertTrue(retirements.isEmpty())
                if (backendMode == JpegBackendMode.Auto) assertSame(input.buffer, native.ownedCarrier)
            } else {
                checkNotNull(dispatcher.scheduleNextAcceptedTask()).awaitSuccessfulCompletion()
                retirements.single().getOrThrow()
                assertNull(native.ownedCarrier)
            }
            assertTrue(results.isEmpty())
        }
    }

    private fun assertInternalFailure(failure: EncoderInputFailure) {
        assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
        assertNull(failure.cause)
    }

    private enum class FailurePoint {
        NativeTransaction,
        FrameworkTransaction,
        NativeProduction,
        FrameworkProduction,
    }

    private fun failingFactory(point: FailurePoint, failure: Throwable): EncodingProductionFactory = when (point) {
        FailurePoint.NativeTransaction -> object : EncodingProductionFactory by DefaultEncodingProductionFactory {
            override fun createNativeTransaction(): NativeEncodedTransaction = throw failure
        }

        FailurePoint.FrameworkTransaction -> object : EncodingProductionFactory by DefaultEncodingProductionFactory {
            override fun createFrameworkTransaction(): FrameworkEncodedTransaction = throw failure
        }

        FailurePoint.NativeProduction -> object : EncodingProductionFactory by DefaultEncodingProductionFactory {
            override fun createNativeProduction(
                runtime: EncoderRuntime,
                expectedInput: JpegEncodingInput,
                transaction: NativeEncodedTransaction,
                jpegQuality: Int,
                healthCell: NativeHealthCell,
                nativeJpeg: NativeJpegFacade,
            ): NativeJpegProduction = throw failure
        }

        FailurePoint.FrameworkProduction -> object : EncodingProductionFactory by DefaultEncodingProductionFactory {
            override fun createFrameworkProduction(
                runtime: EncoderRuntime,
                expectedInput: JpegEncodingInput,
                transaction: FrameworkEncodedTransaction,
                jpegQuality: Int,
            ): FrameworkJpegProduction = throw failure
        }
    }

    private class AvailableNativeJpegFacade : NativeJpegFacade {
        var ownedCarrier: ByteBuffer? = null
            private set

        override fun resolveLibraryLoadStatus(): NativeJpegProcess.LibraryLoadStatus = NativeJpegProcess.LibraryLoadStatus.Loaded

        override fun isPlatformCompressorAvailable(): Boolean = true

        override fun newResultBlock(): ByteBuffer = throw AssertionError("Native result block unexpectedly allocated")

        override fun allocateCarrier(carrierByteCount: Long): ByteBuffer {
            check(ownedCarrier == null)
            val carrier = ByteBuffer.allocateDirect(Math.toIntExact(carrierByteCount))
            ownedCarrier = carrier
            return carrier
        }

        override fun freeCarrier(carrierBuffer: ByteBuffer) {
            check(ownedCarrier === carrierBuffer)
            ownedCarrier = null
        }

        override fun compress(
            carrierBuffer: ByteBuffer,
            rgbaByteCount: Long,
            widthPx: Int,
            heightPx: Int,
            rowByteCount: Int,
            quality: Int,
            sink: NativeSegmentSink,
            resultBlock: ByteBuffer,
        ): Unit = throw AssertionError("Native compression unexpectedly entered")
    }
}
