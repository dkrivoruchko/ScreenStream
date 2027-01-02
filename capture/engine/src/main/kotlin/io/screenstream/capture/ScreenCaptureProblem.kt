package io.screenstream.capture

/**
 * Stable caller-facing failure semantics for screen capture operations and states.
 *
 * Branch on these values. Messages and [Throwable] details provide optional diagnostic context.
 */
public enum class ScreenCaptureProblem {
    /** The current geometry and parameters cannot produce the requested result. */
    InvalidRequest,

    /**
     * Projection authority, the capture source, required capture metrics, or a required graphics capability is
     * unavailable, or a current startup check reaches expiry.
     */
    CaptureUnavailable,

    /** A deterministic capacity or required creation or allocation boundary denied the request. */
    ResourceExhausted,

    /** Platform, rendering, sink, ownership, or engine evidence became unsafe or inconsistent. */
    InternalFailure,

    /**
     * An observed captured buffer explicitly declared Display P3, which the nominal SDR/sRGB output rejects before
     * readback. The engine checks for exact Display P3 on device API 33 and later. Sinks can also report
     * `UnsupportedColorSpace`. This classification does not imply generic gamut or HDR validation.
     */
    UnsupportedColorSpace,

    /**
     * The engine reports this problem only when the initial `MediaProjection.createVirtualDisplay` call returns
     * `null`. Sinks must not report it.
     */
    VirtualDisplayUnavailable,
}

/**
 * An operation failure with stable [problem] semantics.
 *
 * Inherited throwable details are optional best-effort diagnostic context with no stable content guarantee.
 *
 * @property problem the authoritative caller-facing failure classification.
 */
public class ScreenCaptureException private constructor(
    public val problem: ScreenCaptureProblem,
    cause: Throwable?,
) : Exception(problem.name, cause) {
    internal companion object {
        @JvmSynthetic
        internal fun create(problem: ScreenCaptureProblem, cause: Throwable? = null): ScreenCaptureException =
            ScreenCaptureException(problem, cause)
    }
}
