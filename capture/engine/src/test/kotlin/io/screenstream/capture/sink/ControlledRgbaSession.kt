package io.screenstream.capture.sink

import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.internal.runtime.SerialTaskSlot
import java.nio.ByteBuffer

/** Uses one worker slot for both readiness and deferred completion so tests can enter them separately. */
internal class ControlledRgbaSession(
    private val worker: SerialTaskSlot,
) : RgbaSession {
    @Volatile
    private var cutoff = false

    override fun prepare(input: RgbaPreparation) {
        var storage: ByteBuffer? = null
        val submission = worker.trySubmit(
            task = {
                if (!cutoff) storage = ByteBuffer.allocateDirect(input.layout.byteCount)
            },
            afterSlotReleased = {
                val buffer = storage
                if (cutoff || buffer == null) {
                    input.reject(InputFailure(ScreenCaptureProblem.InternalFailure))
                } else {
                    input.ready {
                        if (cutoff) InputFailure(ScreenCaptureProblem.InternalFailure)
                        else Loan(buffer)
                    }
                }
            },
        )
        if (submission !is SerialTaskSlot.Submission.Accepted) input.reject(dispatchFailure(submission))
    }

    private inner class Loan(buffer: ByteBuffer) : RgbaLoan(buffer) {
        override fun discard(): Handback.Immediate = Handback.Done

        override fun submit(frame: FrameSubmission): Handback {
            if (cutoff || frame.revision.status != CaptureRevision.Status.Active) return Handback.Done
            val attempt = worker.trySubmit(
                // Queue a completion even if cutoff intervenes. Reporting it can immediately start another preparation.
                task = {},
                afterSlotReleased = { frame.complete(Handback.Done) },
            )
            return if (attempt is SerialTaskSlot.Submission.Accepted) Handback.Deferred else dispatchFailure(attempt)
        }
    }

    private fun dispatchFailure(submission: SerialTaskSlot.Submission): InputFailure =
        InputFailure(ScreenCaptureProblem.InternalFailure, (submission as? SerialTaskSlot.Submission.Rejected)?.cause)

    override fun requestCutoff() {
        cutoff = true
    }

    override fun requestClose() {
        cutoff = true
    }
}
