package io.screenstream.capture.jpeg.internal.encoding

import io.screenstream.capture.encoder.CaptureRevision
import io.screenstream.capture.encoder.EncoderInputResult
import io.screenstream.capture.encoder.EncodingInputSettlement
import io.screenstream.capture.encoder.TransferredInputResult
import io.screenstream.capture.jpeg.internal.encoding.resources.RgbaCarrier
import java.nio.ByteBuffer

/**
 * Exclusive write loan for the carrier's RGBA buffer. Only this loan's identity authorizes discard or submission
 * of the filled input.
 */
internal class JpegEncodingInput(
    private val owner: EncodingOwner,
    internal val carrier: RgbaCarrier,
    buffer: ByteBuffer,
) : EncoderInputResult.Borrowed(buffer) {

    override fun discard(): EncodingInputSettlement.Immediate = owner.discardInput(this)

    /**
     * JPEG selects quality at handback and derives the output timestamp from elapsed realtime at commit.
     */
    override fun submit(
        revision: CaptureRevision,
        presentationTimeNs: Long,
        onComplete: (TransferredInputResult) -> Unit,
    ): EncodingInputSettlement = owner.output.submit(this, revision, onComplete)

    internal fun submitForEncoding(jpegQuality: Int, onEncodingResult: EncodingResultCallback): EncodingInputSettlement =
        owner.submitEncoding(this, jpegQuality, onEncodingResult)
}
