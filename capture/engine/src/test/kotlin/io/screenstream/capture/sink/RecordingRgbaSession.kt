package io.screenstream.capture.sink

import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals

/** A same-thread read could reenter a session lock held by the hook's caller. */
internal class SinkReadProbe(private val isAdmissionOpen: () -> Boolean) {
    data class Sample(val hook: String, val admissionOpen: Boolean, val status: CaptureRevision.Status? = null)

    private val sinkLock = Any()
    private val samples = CopyOnWriteArrayList<Result<Sample>>()

    fun record(hook: String, revision: CaptureRevision? = null) {
        val read = FutureTask { synchronized(sinkLock) { Sample(hook, isAdmissionOpen(), revision?.status) } }
        Thread(read, "Sink reader").apply { isDaemon = true }.start()
        // Preserve timeouts outside hook handling. A read that finishes after hook return cannot count.
        samples += try {
            Result.success(read.get(5, TimeUnit.SECONDS))
        } catch (failure: Exception) {
            read.cancel(true)
            Result.failure(AssertionError("Sink checks did not finish successfully during $hook", failure))
        }
    }

    fun assertSamples(vararg expected: Sample) {
        assertEquals(expected.toList(), samples.map { it.getOrThrow() })
    }
}

/** Records hook entry before running the script. A held or throwing hook has a record too. */
internal class RecordingRgbaSession(
    private val prepareInput: (RgbaPreparation, () -> BorrowResult) -> Unit = { input, lend -> input.ready(lend) },
    private val submitInput: (RgbaSubmission) -> Handback = { Handback.Done },
    private val borrowedByte: Byte? = null,
    private val discardInput: (RgbaLoan) -> Handback.Immediate = { Handback.Done },
    private val borrowInput: (RgbaPreparation, () -> RgbaLoan) -> BorrowResult = { _, lend -> lend() },
    private val onInputChanged: (CaptureInputChange) -> Unit = {},
    private val onCutoff: () -> Unit = {},
    private val onClose: () -> Unit = {},
) : RgbaSession {
    private val preparationLog = CopyOnWriteArrayList<RgbaPreparation>()
    private val borrowAttemptCount = AtomicInteger()
    private val cutoffRequests = AtomicInteger()
    private val closeRequests = AtomicInteger()
    private val borrowLog = CopyOnWriteArrayList<RgbaLoan>()
    private val discardLog = CopyOnWriteArrayList<RgbaLoan>()
    private val submissionLog = CopyOnWriteArrayList<RgbaSubmission>()
    private val changeLog = CopyOnWriteArrayList<CaptureInputChange>()

    val preparations: List<RgbaPreparation> get() = preparationLog.toList()

    /** Layouts passed to prepare, including outstanding and rejected preparations. */
    val preparedLayouts: List<Rgba8888Layout> get() = preparationLog.map { it.layout }

    val borrowAttempts: Int get() = borrowAttemptCount.get()
    val cutoffRequestCount: Int get() = cutoffRequests.get()
    val closeRequestCount: Int get() = closeRequests.get()
    val borrowed: List<RgbaLoan> get() = borrowLog.toList()
    val discarded: List<RgbaLoan> get() = discardLog.toList()
    val submissions: List<RgbaSubmission> get() = submissionLog.toList()
    val inputChanges: List<CaptureInputChange> get() = changeLog.toList()

    override fun prepare(input: RgbaPreparation) {
        preparationLog += input
        // A stale lender must still describe its own layout, even after a later prepare.
        prepareInput(input) {
            borrowAttemptCount.incrementAndGet()
            borrowInput(input) { newLoan(input.layout) }.also { if (it is RgbaLoan) borrowLog += it }
        }
    }

    /** Direct loan for a physical read test without a session or a preparation callback. */
    fun lend(layout: Rgba8888Layout): RgbaLoan = newLoan(layout).also { borrowLog += it }

    private fun newLoan(layout: Rgba8888Layout): RgbaLoan {
        val buffer = ByteBuffer.allocateDirect(layout.byteCount)
        borrowedByte?.let { sentinel ->
            for (index in 0 until buffer.capacity()) buffer.put(index, sentinel)
        }
        return object : RgbaLoan(buffer) {
            override fun discard(): Handback.Immediate {
                discardLog += this
                return discardInput(this)
            }

            override fun submit(frame: FrameSubmission): Handback {
                val observation = RgbaSubmission(this, frame)
                submissionLog += observation
                return submitInput(observation)
            }
        }
    }

    override fun onCaptureInputChanged(change: CaptureInputChange) {
        changeLog += change
        onInputChanged(change)
    }

    override fun requestCutoff() {
        cutoffRequests.incrementAndGet()
        onCutoff()
    }

    override fun requestClose() {
        closeRequests.incrementAndGet()
        onClose()
    }
}

/** Snapshot at submit entry. The revision and frame remain live for status checks and deferred reports. */
internal class RgbaSubmission(val loan: RgbaLoan, val frame: FrameSubmission) {
    val revision = frame.revision
    val readGrantTimeNs = frame.readGrantTimeNs
    val statusAtSubmit = revision.status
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
