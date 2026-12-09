package io.screenstream.capture.testutil

import io.screenstream.capture.CaptureGeometry
import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.ImageRect
import io.screenstream.capture.ImageSize
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.encoder.CaptureRevision
import io.screenstream.capture.encoder.EncoderInputEvents
import io.screenstream.capture.encoder.EncoderInputFailure
import io.screenstream.capture.encoder.EncoderInputResult
import io.screenstream.capture.encoder.EncoderSession
import io.screenstream.capture.encoder.EncodingInputSettlement
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.encoder.TransferredInputResult
import io.screenstream.capture.internal.encoding.EncodingInput
import io.screenstream.capture.internal.runtime.SerialTaskSlot
import java.nio.ByteBuffer

/**
 * Scripted encoder session for ordering tests. It lends a writable RGBA buffer, reports readiness and accepted-work
 * settlement through the worker, settles submissions for a closed or obsolete revision immediately, and exposes a
 * sample of delivered pixels.
 */
internal class ControlledEncoderSession(
    private val worker: SerialTaskSlot,
    private val encodeResult: (CaptureOutputInfo) -> TransferredInputResult? = { null },
    private val onDiscard: () -> Unit = {},
    private val onPrepare: () -> Unit = {},
) : EncoderSession {
    @Volatile
    private var closed = false

    @Volatile
    private var observer: ((DeliveredFrame) -> Unit)? = null
    private var preparedBuffer: ByteBuffer? = null

    internal fun observeDeliveredFrame(consumer: (DeliveredFrame) -> Unit): RgbaObservation {
        check(observer == null)
        observer = consumer
        return RgbaObservation { if (observer === consumer) observer = null }
    }

    override fun prepare(layout: Rgba8888Layout, events: EncoderInputEvents) {
        onPrepare()
        preparedBuffer = null
        val submission = worker.trySubmit(
            task = {
                if (!closed) preparedBuffer = ByteBuffer.allocateDirect(layout.byteCount)
            },
        ) {
            if (closed) events.prepared(EncoderInputFailure(ScreenCaptureProblem.InternalFailure))
            else events.prepared()
        }
        if (submission !== SerialTaskSlot.Submission.Accepted) {
            events.prepared(
                EncoderInputFailure(
                    ScreenCaptureProblem.InternalFailure,
                    IllegalStateException("Test layout preparation rejected"),
                )
            )
        }
    }

    override fun tryBorrow(): EncoderInputResult {
        if (closed) return EncoderInputFailure(ScreenCaptureProblem.InternalFailure, null)
        val buffer = checkNotNull(preparedBuffer)
        return object : EncodingInput(buffer) {
            override fun discard(): EncodingInputSettlement.Immediate {
                onDiscard()
                return EncodingInputSettlement.Settled
            }

            override fun submit(
                revision: CaptureRevision,
                presentationTimeNs: Long,
                onComplete: (TransferredInputResult) -> Unit,
            ): EncodingInputSettlement {
                if (closed || revision.status != CaptureRevision.Status.Active) return EncodingInputSettlement.Settled

                var result: TransferredInputResult? = null
                var frame: DeliveredFrame? = null
                val attempt = worker.trySubmit(
                    task = {
                        result = if (closed || revision.status != CaptureRevision.Status.Active) {
                            EncodingInputSettlement.Settled
                        } else {
                            encodeResult(revision.outputInfo) ?: EncodingInputSettlement.Settled.also {
                                frame = DeliveredFrame(revision.outputInfo, firstRgbaByte = buffer[0])
                            }
                        }
                    },
                    afterSlotReleased = {
                        val delivered = frame
                        if ((delivered != null) && !closed && (revision.status == CaptureRevision.Status.Active)) {
                            observer?.invoke(delivered)
                        }
                        onComplete(checkNotNull(result))
                    },
                )
                return when (attempt) {
                    SerialTaskSlot.Submission.Accepted -> EncodingInputSettlement.Transferred
                    else -> EncoderInputFailure(ScreenCaptureProblem.InternalFailure, null)
                }
            }
        }
    }

    override fun requestCutoff() {
        closed = true
    }

    override fun requestClose() {
        requestCutoff()
        preparedBuffer = null
    }
}

internal fun interface RgbaObservation {
    fun unregister()
}

/** Applied output information and one RGBA sample copied before the worker released the loan. */
internal class DeliveredFrame(
    val outputInfo: CaptureOutputInfo,
    val firstRgbaByte: Byte,
)

internal fun testOutput(): CaptureOutputInfo = CaptureOutputInfo.create(
    parameters = ScreenCaptureParameters.DEFAULT,
    captureGeometry = CaptureGeometry.create(widthPx = 2, heightPx = 2, densityDpi = 320),
    appliedSourceRect = ImageRect.create(leftPx = 0, topPx = 0, rightPx = 2, bottomPx = 2),
    finalImageSize = ImageSize.create(widthPx = 2, heightPx = 2),
)

internal class TestInput(byteCount: Int = 16) : EncodingInput(ByteBuffer.allocateDirect(byteCount)) {
    override fun discard(): EncodingInputSettlement.Immediate = EncodingInputSettlement.Settled
    override fun submit(
        revision: CaptureRevision,
        presentationTimeNs: Long,
        onComplete: (TransferredInputResult) -> Unit,
    ): EncodingInputSettlement =
        EncodingInputSettlement.Settled
}

internal fun testRevision(): CaptureRevision =
    CaptureRevision(testOutput(), { CaptureRevision.Status.Active }, { _, _ -> }, { _, _, _, _ -> })
