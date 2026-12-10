package io.screenstream.vnc.rfb.framebuffer

import io.screenstream.capture.ImageSize
import io.screenstream.capture.vnc.VncCaptureEncoder
import io.screenstream.capture.vnc.VncFrameInfo

/** A live frame or idle image. The encoder identifies the attempt through temporary frame withdrawal. */
internal class RfbFramebuffer(val captureEncoder: VncCaptureEncoder?, val frame: VncFrameInfo?, val size: ImageSize?) {
    init {
        require(frame == null || captureEncoder != null)
        require(frame == null || size == frame.finalImageSize)
    }

    fun hasSameEncodingSource(other: RfbFramebuffer): Boolean =
        captureEncoder === other.captureEncoder && size == other.size && (frame == null) == (other.frame == null)
}
