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
import io.screenstream.capture.internal.runtime.ElapsedRealtimeClock
import io.screenstream.capture.internal.runtime.SerialTaskSlot
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong

/**
 * Scripted encoder session for ordering tests. It lends a real writable RGBA buffer and returns synthetic results
 * through the worker, including readiness changes and fixture payloads.
 */
internal class ControlledEncoderSession(
    private val worker: SerialTaskSlot,
    private val clock: ElapsedRealtimeClock,
    private val encodeResult: (CaptureOutputInfo) -> TransferredInputResult? = { null },
    private val onDiscard: () -> Unit = {},
    private val onPrepare: () -> Unit = {},
) : EncoderSession {
    @Volatile
    private var closed = false

    @Volatile
    private var observer: ((TestFrame) -> Unit)? = null
    private val sequence = AtomicLong(0L)
    private var preparedBuffer: ByteBuffer? = null

    internal fun observeSubmittedRgba(consumer: (TestFrame) -> Unit): RgbaObservation {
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
                var result: TransferredInputResult? = null
                var frame: TestFrame? = null
                val attempt = worker.trySubmit(
                    task = {
                        result = if (closed) EncodingInputSettlement.Settled else {
                            encodeResult(revision.outputInfo) ?: EncodingInputSettlement.Settled.also {
                                frame = TestFrame(revision.outputInfo, sequence.incrementAndGet(), clock.nowNanos(), buffer[0])
                            }
                        }
                    },
                    afterSlotReleased = {
                        val submitted = frame
                        if ((submitted != null) && !closed && (revision.status == CaptureRevision.Status.Active)) {
                            observer?.invoke(submitted)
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

/** Legacy worker observation containing fixture dimensions and one raw sample byte. */
internal class TestFrame(
    val outputInfo: CaptureOutputInfo,
    val sequence: Long,
    val outputTimestampElapsedRealtimeNanos: Long,
    sample: Byte,
) {
    private val bytes = ByteBuffer.allocate(9).putInt(outputInfo.finalImageSize.widthPx).putInt(outputInfo.finalImageSize.heightPx).put(sample).array()
    val byteCount: Int get() = bytes.size
    fun toByteArray(): ByteArray = bytes.copyOf()
}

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
