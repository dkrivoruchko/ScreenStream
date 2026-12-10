package io.screenstream.vnc.rfb.framebuffer

import io.screenstream.capture.ImageSize
import io.screenstream.capture.vnc.RfbEncoding
import io.screenstream.capture.vnc.RfbRectangle
import io.screenstream.capture.vnc.RfbTrueColorPixelFormat
import io.screenstream.capture.vnc.VncFrameInfo
import io.screenstream.vnc.rfb.protocol.RfbClientMessage
import io.screenstream.vnc.rfb.protocol.RfbProtocolStream
import java.io.IOException

/** Request and delivery state, owned by the peer's writer. */
internal class RfbUpdateRequestTracker(initialSize: ImageSize) {
    var advertisedSize: ImageSize = initialSize
        private set
    var pixelEncoding: RfbEncoding = RfbEncoding.Raw
        private set
    var supportsDesktopSize: Boolean = false
        private set

    private var pixelFormat = RfbProtocolStream.DEFAULT_PIXEL_FORMAT
    private var zrlePixelFormat = pixelFormat
    private var usesAppleCompactPixels = false
    private val pendingRequests = LinkedHashMap<RfbRectangle?, PendingRequest>()
    private val deliveredRegions = LinkedHashSet<RfbRectangle>()
    private var deliveredFrame: VncFrameInfo? = null

    val hasPendingRequests: Boolean get() = pendingRequests.isNotEmpty()

    fun pixelFormatFor(encoding: RfbEncoding): RfbTrueColorPixelFormat =
        if (encoding == RfbEncoding.Zrle) zrlePixelFormat else pixelFormat

    fun applyClientMessage(message: RfbClientMessage) {
        when (message) {
            is RfbClientMessage.SetPixelFormat -> {
                if (hasPendingRequests) throw IOException("Pixel format changed with an outstanding RFB update request")
                if (pixelFormat != message.format) {
                    deliveredRegions.clear()
                    pixelFormat = message.format
                    updateZrlePixelFormat()
                }
            }

            is RfbClientMessage.SetEncodings -> {
                pixelEncoding = message.pixelEncoding
                supportsDesktopSize = message.supportsDesktopSize
                if (usesAppleCompactPixels != message.usesAppleCompactPixels) {
                    usesAppleCompactPixels = message.usesAppleCompactPixels
                    updateZrlePixelFormat()
                }
            }

            is RfbClientMessage.FramebufferUpdateRequest -> {
                val rectangle = message.clipTo(advertisedSize)
                val existingRequest = pendingRequests[rectangle]
                if (existingRequest == null && pendingRequests.size >= MAX_PENDING_REQUESTS) {
                    throw IOException("Too many pending RFB update requests")
                }
                val incremental = message.incremental && existingRequest?.incremental != false
                pendingRequests[rectangle] = PendingRequest(rectangle, incremental)
            }
        }
    }

    private fun updateZrlePixelFormat() {
        zrlePixelFormat = if (usesAppleCompactPixels) pixelFormat.forAppleZrle() else pixelFormat
    }

    private fun RfbTrueColorPixelFormat.forAppleZrle(): RfbTrueColorPixelFormat {
        // Apple Screen Sharing expects three-byte ZRLE pixels for padded RGB888 even when reporting depth 32.
        if (bitsPerPixel != 32 || depth != 32 || redMax != 255 || greenMax != 255 || blueMax != 255) return this
        val rgbMask = (0xffL shl redShift) or (0xffL shl greenShift) or (0xffL shl blueShift)
        if (rgbMask != 0x00ff_ffffL && rgbMask != 0xffff_ff00L) return this
        return RfbTrueColorPixelFormat(
            bitsPerPixel = bitsPerPixel,
            byteOrder = byteOrder,
            redMax = redMax,
            greenMax = greenMax,
            blueMax = blueMax,
            redShift = redShift,
            greenShift = greenShift,
            blueShift = blueShift,
            depth = 24,
        )
    }

    fun nextDeliverableRequest(frame: VncFrameInfo?): PendingRequest? {
        updateDeliveredFrame(frame)
        return pendingRequests.values.firstOrNull { request ->
            val rectangle = request.rectangle
            rectangle == null || !request.incremental || deliveredRegions.none { it.contains(rectangle) }
        }
    }

    fun recordDelivery(request: PendingRequest, frame: VncFrameInfo?) {
        updateDeliveredFrame(frame)
        val rectangle = request.rectangle
        pendingRequests.remove(rectangle)
        if (rectangle != null) {
            deliveredRegions.removeAll { rectangle.contains(it) }
            if (deliveredRegions.size >= MAX_DELIVERED_REGIONS) deliveredRegions.remove(deliveredRegions.first())
            deliveredRegions.add(rectangle)
        }
    }

    fun recordAdvertisedResize(size: ImageSize) {
        advertisedSize = size
        deliveredRegions.clear()
        // The resize-only update answers the requests aimed at the old framebuffer.
        pendingRequests.clear()
    }

    private fun updateDeliveredFrame(frame: VncFrameInfo?) {
        if (deliveredFrame !== frame) {
            deliveredFrame = frame
            deliveredRegions.clear()
        }
    }

    class PendingRequest(val rectangle: RfbRectangle?, val incremental: Boolean)

    private fun RfbRectangle.contains(other: RfbRectangle): Boolean =
        x <= other.x && y <= other.y && x + width >= other.x + other.width && y + height >= other.y + other.height

    private companion object {
        const val MAX_PENDING_REQUESTS = 16
        const val MAX_DELIVERED_REGIONS = 32
    }
}
