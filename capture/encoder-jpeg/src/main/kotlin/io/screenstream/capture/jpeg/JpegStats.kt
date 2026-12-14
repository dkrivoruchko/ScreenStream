package io.screenstream.capture.jpeg

import kotlin.time.Duration

/**
 * An immutable snapshot of one [JpegEncoder]. Cumulative counts start at zero and stop at
 * [Long.MAX_VALUE]. Re-encoding the same pixels after a quality change or a capture pause counts
 * as a separate encode. Replaying a cached JPEG affects only callback counts. Work can finish
 * after capture stops and appear in later snapshots.
 *
 * @property encodedFrameCount Successful encodes, including JPEGs discarded before publication.
 * @property encodingFailureCount Failed encodes. A native attempt and its framework retry count
 * as one encode. A native rejection counts as a failure if the retry fails or is no longer allowed.
 * @property staleFrameCount Successful JPEGs invalidated before their first selection for delivery.
 * Each counts once, even if never published. A quality change or loss of image continuity invalidates
 * an unselected cached JPEG and any in-progress encode that succeeds. A pause can preserve the cached
 * JPEG, but a successful encode that finishes during it can count as stale even if the same pixels are
 * published later. Stopping during such a pause can also count an unselected cached JPEG. Replacement
 * or shutdown alone does not count.
 * @property deliveredFrameCount Callbacks that returned normally, including replays.
 * @property callbackFailureCount Deliveries that failed after selecting a JPEG, including replays.
 * @property publishedFrameCount JPEGs placed in the cache, even without a subscriber.
 * @property encodedFps Successful encodes completed in the last full one-second window, including
 * discarded JPEGs. Windows start at attachment and include deep sleep. A completion on a boundary
 * belongs to the next window. A later snapshot for the same window can include an encode that
 * finished before the boundary but was counted afterward. The value is `null` until the first
 * window ends and zero for an empty window, even after capture stops.
 * @property averageEncodingDuration Mean elapsed time of successful encodes, including discarded
 * JPEGs, or `null` before the first success. Timing starts after backend selection and ends when
 * the JPEG is complete, before publication. It includes any framework pixel copy and native attempt
 * before a successful retry. It excludes waiting for input and delivery callbacks. The mean stops
 * changing when [encodedFrameCount] saturates.
 * @property lastEncodedByteCount Size in bytes of the last successful encode, even if discarded,
 * or `null` before the first success.
 */
public class JpegStats internal constructor(
    public val encodedFrameCount: Long,
    public val encodingFailureCount: Long,
    public val staleFrameCount: Long,
    public val deliveredFrameCount: Long,
    public val callbackFailureCount: Long,
    public val publishedFrameCount: Long,
    public val encodedFps: Double?,
    public val averageEncodingDuration: Duration?,
    public val lastEncodedByteCount: Int?,
)
