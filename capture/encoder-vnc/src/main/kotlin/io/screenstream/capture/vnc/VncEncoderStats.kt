package io.screenstream.capture.vnc

import kotlin.time.Duration

/**
 * Cumulative screen encoding work for one [CaptureRun], across all viewers. Each sealed screen
 * update recorded before input cutoff counts once, even if invalidated before publication or never
 * sent. A frame can supply several updates or none. Standby images and DesktopSize are excluded.
 * An encode aborted before sealing contributes nothing to the update counts or averages.
 *
 * Counts saturate at [Long.MAX_VALUE]. Both averages are null before the first successful encode
 * and stop changing when [encodedUpdateCount] saturates.
 *
 * @property rawUpdateCount Updates encoded as Raw.
 * @property zrleUpdateCount Updates encoded as ZRLE.
 * @property averageEncodingDuration Mean elapsed time from encoding through sealing, excluding
 * queueing, frame comparison and delivery.
 * @property averageUpdateByteCount Mean size in bytes, including RFB headers and excluding TLS.
 * @property encodingFailureCount Failures while encoding or sealing screen updates. Cancellation,
 * reservation failures and delivery failures do not count.
 */
public class VncEncoderStats internal constructor(
    public val rawUpdateCount: Long,
    public val zrleUpdateCount: Long,
    public val averageEncodingDuration: Duration?,
    public val averageUpdateByteCount: Double?,
    public val encodingFailureCount: Long,
) {
    /** Total successfully encoded screen updates. */
    public val encodedUpdateCount: Long = rawUpdateCount + minOf(zrleUpdateCount, Long.MAX_VALUE - rawUpdateCount)

    internal companion object {
        val EMPTY = VncEncoderStats(0L, 0L, null, null, 0L)
    }
}
