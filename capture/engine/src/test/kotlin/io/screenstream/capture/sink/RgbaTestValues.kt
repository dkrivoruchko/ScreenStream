package io.screenstream.capture.sink

import io.screenstream.capture.CaptureGeometry
import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.ImageRect
import io.screenstream.capture.ImageSize
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import java.nio.ByteBuffer

internal fun testOutput(): CaptureOutputInfo = CaptureOutputInfo.create(
    parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0)),
    captureGeometry = CaptureGeometry.create(widthPx = 2, heightPx = 2, densityDpi = 320),
    appliedSourceRect = ImageRect.create(leftPx = 0, topPx = 0, rightPx = 2, bottomPx = 2),
    finalImageSize = ImageSize.create(widthPx = 2, heightPx = 2),
)

internal class TestRgbaLoan(byteCount: Int = 16) : RgbaLoan(ByteBuffer.allocateDirect(byteCount)) {
    override fun discard(): Handback.Immediate = Handback.Done
    override fun submit(frame: FrameSubmission): Handback = Handback.Done
}

internal fun activeTestRevision(): CaptureRevision = CaptureRevision(testOutput(), 1L, object : CaptureRevision.Callbacks {
    override fun readStatus(configRevision: Long, revision: CaptureRevision): CaptureRevision.Status = CaptureRevision.Status.Active
    override fun reportSessionFailure(problem: ScreenCaptureProblem, cause: Throwable?) = Unit
    override fun reportDiagnostic(source: String, eventName: String, message: String, cause: Throwable?) = Unit
})
