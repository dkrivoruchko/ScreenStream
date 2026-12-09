package io.screenstream.capture.testutil

import io.screenstream.capture.encoder.CaptureInputChange
import io.screenstream.capture.encoder.CaptureRevision
import io.screenstream.capture.encoder.EncoderInputEvents
import io.screenstream.capture.encoder.EncoderInputResult
import io.screenstream.capture.encoder.EncoderSession
import io.screenstream.capture.encoder.EncodingInputSettlement
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.encoder.TransferredInputResult
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Records the Engine's calls before any scripted plugin processing or output policy can hide them. */
internal class RecordingRgbaEncoderSession(
    private val prepareInput: (Rgba8888Layout, EncoderInputEvents) -> Unit = { _, events -> events.prepared() },
    private val submitInput: (RgbaSubmission, (TransferredInputResult) -> Unit) -> EncodingInputSettlement =
        { _, _ -> EncodingInputSettlement.Settled },
    private val discardInput: (EncoderInputResult.Borrowed) -> EncodingInputSettlement.Immediate =
        { EncodingInputSettlement.Settled },
) : EncoderSession {
    private val preparationLog = CopyOnWriteArrayList<Rgba8888Layout>()
    private val borrowAttemptCount = AtomicInteger()
    private val borrowLog = CopyOnWriteArrayList<EncoderInputResult.Borrowed>()
    private val discardLog = CopyOnWriteArrayList<EncoderInputResult.Borrowed>()
    private val submissionLog = CopyOnWriteArrayList<RgbaSubmission>()
    private val changeLog = CopyOnWriteArrayList<CaptureInputChange>()

    val preparations: List<Rgba8888Layout> get() = preparationLog.toList()
    val borrowAttempts: Int get() = borrowAttemptCount.get()
    val borrowed: List<EncoderInputResult.Borrowed> get() = borrowLog.toList()
    val discarded: List<EncoderInputResult.Borrowed> get() = discardLog.toList()
    val submissions: List<RgbaSubmission> get() = submissionLog.toList()
    val inputChanges: List<CaptureInputChange> get() = changeLog.toList()

    override fun prepare(layout: Rgba8888Layout, events: EncoderInputEvents) {
        preparationLog += layout
        prepareInput(layout, events)
    }

    override fun tryBorrow(): EncoderInputResult.Borrowed {
        // The recorder deliberately lends even if a test is holding readiness or a transferred result.
        borrowAttemptCount.incrementAndGet()
        val layout = preparationLog.last()
        return object : EncoderInputResult.Borrowed(ByteBuffer.allocateDirect(layout.byteCount)) {
            override fun discard(): EncodingInputSettlement.Immediate {
                discardLog += this
                return discardInput(this)
            }

            override fun submit(
                revision: CaptureRevision,
                presentationTimeNs: Long,
                onComplete: (TransferredInputResult) -> Unit,
            ): EncodingInputSettlement {
                val observation = RgbaSubmission(this, revision, presentationTimeNs)
                submissionLog += observation
                return submitInput(observation, onComplete)
            }
        }.also { borrowLog += it }
    }

    override fun onCaptureInputChanged(change: CaptureInputChange) {
        changeLog += change
    }

    override fun requestClose() = Unit
}

internal class RgbaSubmission(
    val loan: EncoderInputResult.Borrowed,
    val revision: CaptureRevision,
    val presentationTimeNs: Long,
) {
    val statusAtSubmit: CaptureRevision.Status = revision.status
    val positionAtSubmit: Int
    val limitAtSubmit: Int
    val capacityAtSubmit: Int
    private val pixels: ByteArray

    init {
        val submittedRange = loan.buffer.duplicate()
        positionAtSubmit = submittedRange.position()
        limitAtSubmit = submittedRange.limit()
        capacityAtSubmit = submittedRange.capacity()
        pixels = ByteArray(submittedRange.remaining()).also { submittedRange.get(it) }
    }

    fun copyPixels(): ByteArray = pixels.copyOf()
}
