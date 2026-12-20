package io.screenstream.capture.sink

import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.ScreenCaptureProblem

/** A change to the input of an attached [RgbaSession]. */
public sealed interface CaptureInputChange {
    /** The applied [revision], possibly before the first frame. Check its live [CaptureRevision.status] before use. */
    public class Active(public val revision: CaptureRevision) : CaptureInputChange

    /**
     * Capture input is paused. Pauses can repeat before the next [Active]. The flags are independent.
     * For settings changes, they compare consecutive adopted requests, including ones that never become active.
     *
     * @property imageContinuityLost An image setting changed or the capture path lost continuity, for example
     * on source or target invalidation. Dimensions and pixels can still match. A false value alone cannot
     * authorize reuse of earlier pixels.
     * @property frameRateChanged The adopted frame rate changed.
     */
    public class Paused(
        public val imageContinuityLost: Boolean,
        public val frameRateChanged: Boolean,
    ) : CaptureInputChange
}

/**
 * Identifies an applied configuration. Check [status] while reserving work, even if the most recent notification
 * was [CaptureInputChange.Active]. Before reusing earlier pixels, also verify uninterrupted image continuity,
 * compare plans with [CaptureOutputInfo.hasSameImageConfigurationAs] and check the sink's own settings.
 *
 * @property outputInfo Immutable description of the pixels produced under this revision.
 */
public class CaptureRevision internal constructor(
    public val outputInfo: CaptureOutputInfo,
    private val configRevision: Long,
    private val callbacks: Callbacks,
) {
    internal interface Callbacks {
        fun readStatus(configRevision: Long, revision: CaptureRevision): Status
        fun reportSessionFailure(problem: ScreenCaptureProblem, cause: Throwable?)
        fun reportDiagnostic(source: String, eventName: String, message: String, cause: Throwable?)
    }

    /** Whether the sink can reserve new work for this revision. */
    public enum class Status {
        /** The revision is current and the session admits new work. */
        Active,

        /** Superseded or otherwise ineligible for new work. A superseded configuration stays obsolete after stop. */
        Obsolete,

        /** Admission has closed and the configuration has not been superseded. */
        Closed,
    }

    /**
     * Only [Status.Active] authorizes a new reservation. Work already admitted still needs to settle.
     *
     * You can read this status while briefly holding a private sink lock. The read can wait for the session
     * lock and never calls into the sink. It gives a separate snapshot from the admission check supplied
     * to [RgbaSink.attach]. Either result can become stale immediately. Release your lock before reporting
     * frame completion.
     */
    public val status: Status get() = callbacks.readStatus(configRevision, this)

    /**
     * Offers a session-wide terminal failure, even through an obsolete revision. For one operation,
     * report [InputFailure] through that operation. For a pending or installed layout, use
     * [RgbaPreparation.reportLayoutFailure].
     */
    public fun reportSessionFailure(problem: ScreenCaptureProblem, cause: Throwable? = null): Unit =
        callbacks.reportSessionFailure(problem, cause)

    /**
     * Offers best-effort diagnostic context for the session. Empty source, event name, or message values and
     * messages longer than 224 UTF-16 code units are dropped.
     */
    public fun reportDiagnostic(source: String, eventName: String, message: String, cause: Throwable?): Unit =
        callbacks.reportDiagnostic(source, eventName, message, cause)
}
