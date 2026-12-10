package io.screenstream.vnc.rfb.protocol

import io.screenstream.capture.ImageSize
import io.screenstream.capture.vnc.RfbEncoding
import io.screenstream.capture.vnc.RfbRectangle
import io.screenstream.capture.vnc.RfbTrueColorPixelFormat

internal sealed interface RfbClientMessage {
    class SetPixelFormat(val format: RfbTrueColorPixelFormat) : RfbClientMessage
    class SetEncodings(
        val pixelEncoding: RfbEncoding,
        val supportsDesktopSize: Boolean,
        val usesAppleCompactPixels: Boolean,
    ) : RfbClientMessage

    class FramebufferUpdateRequest(
        val incremental: Boolean,
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
    ) : RfbClientMessage {
        fun clipTo(size: ImageSize): RfbRectangle? {
            val clippedWidth = minOf(width, size.widthPx - x)
            val clippedHeight = minOf(height, size.heightPx - y)
            if (clippedWidth <= 0 || clippedHeight <= 0) return null
            return RfbRectangle(x, y, clippedWidth, clippedHeight)
        }
    }
}
