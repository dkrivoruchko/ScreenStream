package io.screenstream.capture.vnc

import java.nio.ByteBuffer

/**
 * One authenticated connection. Apply reader calls in wire order. Only one writer may poll,
 * and it must finish each claimed update before polling again. Close on disconnect.
 */
public interface Viewer : AutoCloseable {
    /** ServerInit dimensions fixed at open, even if the screen changes during the handshake. */
    public val initialSize: FramebufferSize

    /** ServerInit pixel format, unchanged by later negotiation. */
    public val initialFormat: PixelFormat

    /** Returns false if already closed or if an unsupported format closes this viewer. */
    public fun setPixelFormat(format: PixelFormat): Boolean

    /**
     * Applies one complete SetEncodings list, including an empty one. The viewer snapshots
     * [preferences] before returning and never retains them.
     */
    public fun setEncodings(preferences: EncodingPreferences)

    /**
     * Merges requests within framebuffer bounds. An empty intersection has no effect.
     * An incremental request can wait for a change. A nonincremental request forces a refresh.
     * Both can wait while capture is paused with the published image preserved.
     *
     * A size mismatch can trigger a standalone DesktopSize update or close the viewer
     * with [CloseReason.ResizeUnsupported]. After a successful resize, pixels require a
     * request within the new bounds. Such a request may already be pending.
     *
     * Requests arriving during DesktopSize are clipped independently to the old and proposed
     * bounds. A request can intersect just one of the two. Successful delivery adopts the new
     * bounds. Cancellation preserves the old bounds.
     */
    public fun request(rect: UpdateRect, incremental: Boolean)

    /** Claims prepared output without waiting for an image, an encoder or a socket. */
    public fun poll(): PollResult

    /** Prevents new work immediately. A claimed update remains the writer's responsibility. */
    public override fun close()
}

/** Framebuffer dimensions in pixels. [VncEncoder.openViewer] validates the fallback only when it is needed. */
public class FramebufferSize(public val width: Int, public val height: Int) {
    /** True if both dimensions are in `1..65535` and the RGBA byte count fits in an `Int`. */
    public val isSupported: Boolean
        get() = width in 1..65535 && height in 1..65535 && width.toLong() * height * 4 <= Int.MAX_VALUE

    public override fun equals(other: Any?): Boolean =
        this === other || (other is FramebufferSize && width == other.width && height == other.height)

    public override fun hashCode(): Int = 31 * width + height
}

/**
 * Coordinates and extents in the unsigned 16-bit fields of a FramebufferUpdateRequest.
 *
 * @throws IllegalArgumentException if any value is outside `0..65535`.
 */
public class UpdateRect(public val x: Int, public val y: Int, public val width: Int, public val height: Int) {
    init {
        require(x in 0..65535 && y in 0..65535 && width in 0..65535 && height in 0..65535)
    }
}

/** Why a viewer closed permanently. */
public enum class CloseReason {
    /** [Viewer.setPixelFormat] rejected the format. */
    UnsupportedPixelFormat,

    /** A request required a resize without negotiated DesktopSize. */
    ResizeUnsupported,

    /** Preparation failed, including a request that needs more than 65,535 rectangles. */
    EncodingFailed,

    /** The writer reported a failed or mismatched outcome, or the callback threw an [Exception]. */
    DeliveryFailed,

    /** [PendingWrite.expire] found its update still unfinished. */
    Expired,

    /** The host closed the viewer or the encoder. */
    Closed,
}

/** Pixel encoding used for a framebuffer update, including the standby image. */
public enum class PixelEncoding { Raw, ZRLE }

public sealed interface PollResult {
    /** Nothing to claim now. Poll again on the next wakeup or immediately if one is already pending. */
    public data object Wait : PollResult

    /** Permanent closure, even if an earlier wakeup arrives later. */
    public class Closed internal constructor(public val reason: CloseReason) : PollResult

    /** The writer owns this update until [PollResult.Prepared.finish], even if the connection closes. */
    public interface Prepared : PollResult {
        /** Encoding of this update regardless of later negotiation. Null for DesktopSize or when unknown. */
        public val pixelEncoding: PixelEncoding? get() = null

        /**
         * Call once, immediately before the first write or TLS wrap. A ready result commits
         * Raw and DesktopSize. ZRLE commits before compression, so it can still use the
         * earlier pixel format and encoding after renegotiation.
         */
        public fun beginWrite(): WriteResult

        /** Call exactly once after all transport access ends, including after cancellation or closure. */
        public fun finish(outcome: DeliveryOutcome)
    }
}

public sealed interface WriteResult {
    /** Send no bytes and finish the claim with [DeliveryOutcome.Cancelled]. */
    public data object Cancelled : WriteResult

    /** Ordered read-only ranges. Advance their positions as needed and release all references before finish. */
    public class Ready internal constructor(public val buffers: List<ByteBuffer>) : WriteResult
}

public enum class DeliveryOutcome {
    /** The socket accepted the entire update, including any TLS ciphertext. */
    Sent,

    /** [PollResult.Prepared.beginWrite] returned [WriteResult.Cancelled]. */
    Cancelled,

    /** The writer can no longer deliver this update. */
    Failed,
}
