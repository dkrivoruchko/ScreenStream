package io.screenstream.capture.jpeg.projection

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.screenstream.capture.jpeg.DeviceJpegFixture
import io.screenstream.capture.sink.BorrowResult
import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.sink.FrameSubmission
import io.screenstream.capture.sink.Handback
import io.screenstream.capture.sink.RgbaLoan
import io.screenstream.capture.sink.RgbaPreparation
import io.screenstream.capture.sink.RgbaSession
import io.screenstream.capture.sink.RgbaSink
import org.junit.runner.RunWith
import kotlin.test.Test

@RunWith(AndroidJUnit4::class)
internal class FrameworkOnlyTest {
    @Test
    fun frameworkCompressorEncodesTilePattern() = ProjectionCaptureFixture.history(
        "framework-only", listOf("tile-pattern"),
    ) {
        verifyFrameworkPattern("tile-pattern")
    }
}

/** Only the codec test replaces the captured pixels. Auto histories always encode the real scene. */
internal fun frameworkPatternSink(encoder: RgbaSink, reportFailure: (Throwable) -> Unit): RgbaSink {
    val pixels = DeviceJpegFixture.tilePattern()
    return RgbaSink { isAdmissionOpen ->
        val session = encoder.attach(isAdmissionOpen)
        object : RgbaSession by session {
            override fun prepare(input: RgbaPreparation) {
                session.prepare(object : RgbaPreparation by input {
                    override fun ready(tryBorrow: () -> BorrowResult) {
                        input.ready {
                            val result = tryBorrow()
                            if (result is RgbaLoan) PatternLoan(result, pixels, reportFailure) else result
                        }
                    }
                })
            }
        }
    }
}

private class PatternLoan(
    private val loan: RgbaLoan,
    private val pixels: ByteArray,
    private val reportFailure: (Throwable) -> Unit,
) : RgbaLoan(loan.buffer) {
    override fun discard(): Handback.Immediate = loan.discard()

    override fun submit(frame: FrameSubmission): Handback {
        if (frame.revision.status == CaptureRevision.Status.Active) {
            // Access resumes on entry to submit and ends when we hand the original loan back to JPEG.
            try {
                buffer.duplicate().put(pixels)
            } catch (failure: Throwable) {
                return loan.discard().also { reportFailure(failure) }
            }
        }
        return loan.submit(frame)
    }
}
