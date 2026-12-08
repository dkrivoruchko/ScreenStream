package io.screenstream.capture.jpeg.internal.encoding

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.screenstream.capture.encoder.EncoderInputFailure
import io.screenstream.capture.encoder.EncodingInputSettlement
import io.screenstream.capture.jpeg.JpegBackendMode
import io.screenstream.capture.jpeg.JpegOptions
import io.screenstream.capture.jpeg.internal.ElapsedRealtimeClock
import io.screenstream.capture.jpeg.internal.output.JpegOutput
import io.screenstream.capture.jpeg.internal.storage.ImmutableEncodedPayload
import io.screenstream.capture.testutil.QueuedNonInlineDispatcher
import org.junit.runner.RunWith
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Checks the platform Framework JPEG codec's decoded output and exact carrier reuse with controlled timing samples. */
@RunWith(AndroidJUnit4::class)
internal class EncodingOwnerFrameworkJpegTest {
    // Verification: ENC-01
    @Test
    fun frameworkOnlyEncodesFixtureAndRelendsExactCarrier() {
        val dispatcher = QueuedNonInlineDispatcher()
        val clock = TwoSampleClock(startNanos = 100L, finishNanos = 137L)
        val owner = EncodingOwner(dispatcher, clock, JpegOutput(JpegOptions()), backendMode = JpegBackendMode.FrameworkOnly)
        var unsettledInput: JpegEncodingInput? = null
        try {
            prepareDeviceJpegLayout(owner, dispatcher)

            val encodingResults = mutableListOf<EncodingResult>()
            val input = assertIs<JpegEncodingInput>(owner.tryBorrow(), "Framework owner did not lend its exact input")
            unsettledInput = input
            DeviceJpegFixture.fillRgbaTilePattern(input.buffer)
            assertSame(
                EncodingInputSettlement.Transferred,
                input.submitForEncoding(DeviceJpegFixture.JPEG_QUALITY) { result ->
                    encodingResults += result
                },
            )
            unsettledInput = null
            assertEquals(emptyList(), encodingResults, "Encoding reported before worker entry")
            dispatcher.runNext()

            val encoded = assertIs<EncodingResult.Encoded>(
                encodingResults.single(),
                "Framework production did not return Encoded",
            )
            assertEquals(37L, encoded.encodeDurationNanos)
            DeviceJpegFixture.assertDecodedJpegMatchesPattern(assertIs<ImmutableEncodedPayload>(encoded.payload))

            val reusable = assertIs<JpegEncodingInput>(owner.tryBorrow(), "Framework owner did not relend its exact input")
            unsettledInput = reusable
            assertNotSame(input, reusable)
            assertSame(input.carrier, reusable.carrier)
            assertSame(input.buffer, reusable.buffer)
            assertSame(EncodingInputSettlement.Settled, reusable.discard())
            unsettledInput = null

            val retirements = mutableListOf<Result<Unit>>()
            owner.requestRetirement { retirements += it }
            assertEquals(emptyList(), retirements, "Retirement reported before worker entry")
            dispatcher.drain()
            retirements.single().getOrThrow()
            assertIs<EncoderInputFailure>(owner.tryBorrow())
            assertNull(input.carrier.lend(owner))
            assertSame(encoded, encodingResults.single())
        } finally {
            unsettledInput?.discard()
            owner.requestRetirement()
            dispatcher.drain()
        }
    }

    private class TwoSampleClock(
        private val startNanos: Long,
        private val finishNanos: Long,
    ) : ElapsedRealtimeClock {
        private var calls: Int = 0

        override fun nowNanos(): Long = when (calls++) {
            0 -> startNanos
            1 -> finishNanos
            else -> error("Framework production read more than two clock samples")
        }
    }
}

internal fun prepareDeviceJpegLayout(owner: EncodingOwner, dispatcher: QueuedNonInlineDispatcher) {
    var preparationReported = false
    var preparationFailure: EncoderInputFailure? = null
    owner.prepare(DeviceJpegFixture.layout) { failure ->
        check(!preparationReported) { "JPEG preparation completed more than once" }
        preparationReported = true
        preparationFailure = failure
    }
    assertFalse(preparationReported)
    dispatcher.runNext()
    assertTrue(preparationReported)
    preparationFailure?.let { failure ->
        throw AssertionError("JPEG preparation failed with ${failure.problem}", failure.cause)
    }
}
