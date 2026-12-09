package io.screenstream.capture

/**
 * An immutable lifecycle snapshot of a screen capture session.
 *
 * Each value is internally coherent and uses structural equality. Rapid [ScreenCaptureSession.state]
 * assignments may be conflated, and a state value is not an atomic snapshot with [ScreenCaptureSession.stats].
 * A terminal state confirms that ordinary engine admission is closed. Session owners retain their outstanding work
 * and cleanup obligations. Use [ScreenCaptureSession.stop] to await logical shutdown and the local projection-stop
 * result.
 * Before terminal state freezes, selection prioritizes [ScreenCaptureStopReason.ProjectionStopped], then
 * [ScreenCaptureStopReason.Requested], then the first failure represented by [Failed].
 */
public sealed interface ScreenCaptureState {
    /** The initial state of a session for which capture has not been accepted. */
    public data object NotStarted : ScreenCaptureState

    /**
     * A session whose start was accepted and which has not yet reached its first [Active] or a terminal state.
     *
     * The engine assigns this state exactly once for an accepted start. This intermediate value may be conflated.
     * The engine reports startup independently of source frame arrival, processing, and encoded output delivery.
     */
    public data object Starting : ScreenCaptureState

    /**
     * A nonterminal session that has reached [Active] at least once.
     *
     * @property requestedParameters the settings represented by this snapshot. [Active] exposes the applied settings.
     *     [Reconfiguring] and [Suspended] expose the adopted request.
     * @property isCapturedContentVisible the latest informational visibility observation, or `null` when no
     *     observation is available. Visibility is `null` on API 24 through 33. A false value does not itself pause or
     *     stop capture.
     */
    public sealed interface Running : ScreenCaptureState {
        public val requestedParameters: ScreenCaptureParameters

        public val isCapturedContentVisible: Boolean?
    }

    /**
     * The applied output configuration. The engine can open production after it rechecks that the assignment is
     * current and capture is ready. The first frame can still be pending.
     *
     * A visibility-only update may publish another structurally different `Active` snapshot without changing
     * capture or statistics.
     *
     * @property outputInfo the capture parameters and geometry for the currently applied output plan.
     * @property isCapturedContentVisible the latest informational visibility observation, or `null` when no
     *     observation is available.
     */
    public class Active private constructor(
        public val outputInfo: CaptureOutputInfo,
        public override val isCapturedContentVisible: Boolean?,
    ) : Running {
        /**
         * The applied capture parameters, equal to [CaptureOutputInfo.parameters] of
         * [outputInfo].
         */
        public override val requestedParameters: ScreenCaptureParameters
            get() = outputInfo.parameters

        public override fun equals(other: Any?): Boolean {
            return this === other || (other is Active) && (outputInfo == other.outputInfo) && (isCapturedContentVisible == other.isCapturedContentVisible)
        }

        public override fun hashCode(): Int {
            var result: Int = outputInfo.hashCode()
            result = (31 * result) + isCapturedContentVisible.hashCode()
            return result
        }

        public override fun toString(): String =
            "Active(outputInfo=$outputInfo, isCapturedContentVisible=$isCapturedContentVisible)"

        internal companion object {
            @JvmSynthetic
            internal fun create(
                outputInfo: CaptureOutputInfo,
                isCapturedContentVisible: Boolean?,
            ): Active = Active(outputInfo, isCapturedContentVisible)
        }
    }

    /**
     * Capture is reconciling a request or engine-observed change that invalidated the committed output plan.
     *
     * An adopted parameter update that takes capture out of [Active] assigns a paused state before resulting physical
     * reconfiguration. It can assign [Suspended] directly when a current readiness problem is already known. Fresh
     * production is paused. Previously admitted work can still finish with its earlier frame.
     *
     * @property requestedParameters the adopted request being reconciled. A newer accepted update can still be pending.
     * @property lastOutputInfo the output plan of the last assigned [Active] state, kept as history; it does
     *     not describe current availability or prove that a frame was submitted or encoded.
     * @property isCapturedContentVisible the latest informational visibility observation, or `null` when no
     *     observation is available.
     */
    public class Reconfiguring private constructor(
        public override val requestedParameters: ScreenCaptureParameters,
        public val lastOutputInfo: CaptureOutputInfo,
        public override val isCapturedContentVisible: Boolean?,
    ) : Running {
        public override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Reconfiguring) return false

            return (requestedParameters == other.requestedParameters) &&
                    (lastOutputInfo == other.lastOutputInfo) &&
                    (isCapturedContentVisible == other.isCapturedContentVisible)
        }

        public override fun hashCode(): Int {
            var result: Int = requestedParameters.hashCode()
            result = (31 * result) + lastOutputInfo.hashCode()
            result = (31 * result) + isCapturedContentVisible.hashCode()
            return result
        }

        public override fun toString(): String =
            "Reconfiguring(" +
                    "requestedParameters=$requestedParameters, " +
                    "lastOutputInfo=$lastOutputInfo, " +
                    "isCapturedContentVisible=$isCapturedContentVisible)"

        internal companion object {
            @JvmSynthetic
            internal fun create(
                requestedParameters: ScreenCaptureParameters,
                lastOutputInfo: CaptureOutputInfo,
                isCapturedContentVisible: Boolean?,
            ): Reconfiguring = Reconfiguring(
                requestedParameters = requestedParameters,
                lastOutputInfo = lastOutputInfo,
                isCapturedContentVisible = isCapturedContentVisible,
            )
        }
    }

    /**
     * Capture is paused because of a recoverable problem and may resume when the problem is resolved.
     *
     * This state occurs only after the first [Active] assignment; [ScreenCaptureSession.start] may still be pending.
     * [problem] is one of [ScreenCaptureProblem.InvalidRequest],
     * [ScreenCaptureProblem.CaptureUnavailable], or [ScreenCaptureProblem.ResourceExhausted]. There is no retry timer;
     * changed metrics, a projection resize, or [ScreenCaptureSession.updateParameters] may request reevaluation. An
     * equal settled request can request one reevaluation under the conditions documented by
     * [ScreenCaptureSession.updateParameters]. A previously admitted callback may still enter or finish with its
     * earlier immutable frame.
     *
     * @property requestedParameters the adopted request retained while paused. A newer accepted update can still be
     *     pending.
     * @property problem the stable, caller-facing reason capture is currently unavailable.
     * @property lastOutputInfo the output plan of the last assigned [Active] state, kept as history; it does
     *     not describe current availability or prove that a frame was submitted or encoded.
     * @property isCapturedContentVisible the latest informational visibility observation, or `null` when no
     *     observation is available.
     */
    public class Suspended private constructor(
        public override val requestedParameters: ScreenCaptureParameters,
        public val problem: ScreenCaptureProblem,
        public val lastOutputInfo: CaptureOutputInfo,
        public override val isCapturedContentVisible: Boolean?,
    ) : Running {
        public override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Suspended) return false

            return (requestedParameters == other.requestedParameters) &&
                    (problem == other.problem) &&
                    (lastOutputInfo == other.lastOutputInfo) &&
                    (isCapturedContentVisible == other.isCapturedContentVisible)
        }

        public override fun hashCode(): Int {
            var result: Int = requestedParameters.hashCode()
            result = (31 * result) + problem.hashCode()
            result = (31 * result) + lastOutputInfo.hashCode()
            result = (31 * result) + isCapturedContentVisible.hashCode()
            return result
        }

        public override fun toString(): String =
            "Suspended(" +
                    "requestedParameters=$requestedParameters, " +
                    "problem=$problem, " +
                    "lastOutputInfo=$lastOutputInfo, " +
                    "isCapturedContentVisible=$isCapturedContentVisible)"

        internal companion object {
            @JvmSynthetic
            internal fun create(
                requestedParameters: ScreenCaptureParameters,
                problem: ScreenCaptureProblem,
                lastOutputInfo: CaptureOutputInfo,
                isCapturedContentVisible: Boolean?,
            ): Suspended = Suspended(
                requestedParameters = requestedParameters,
                problem = problem,
                lastOutputInfo = lastOutputInfo,
                isCapturedContentVisible = isCapturedContentVisible,
            )
        }
    }

    /**
     * A permanent, non-failure terminal state.
     *
     * The value freezes the requested parameters and the last [Active] output plan, even if no preceding
     * [Running] value exposed those parameters. A terminal state confirms that ordinary engine admission is closed.
     * Session owners retain their outstanding work and cleanup obligations. Use [ScreenCaptureSession.stop] to await
     * logical shutdown and the local projection-stop result.
     *
     * @property reason the stable reason the session stopped.
     * @property requestedParameters the latest durably accepted requested parameters at terminal selection, or
     *     [ScreenCaptureParameters] defaults if no start was accepted.
     * @property lastOutputInfo the output plan of the last assigned [Active] state, or `null` if none was
     *     assigned. A frame need not have been submitted or encoded for that plan.
     */
    public class Stopped private constructor(
        public val reason: ScreenCaptureStopReason,
        public val requestedParameters: ScreenCaptureParameters,
        public val lastOutputInfo: CaptureOutputInfo?,
    ) : ScreenCaptureState {
        public override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Stopped) return false

            return (reason == other.reason) &&
                    (requestedParameters == other.requestedParameters) &&
                    (lastOutputInfo == other.lastOutputInfo)
        }

        public override fun hashCode(): Int {
            var result: Int = reason.hashCode()
            result = (31 * result) + requestedParameters.hashCode()
            result = (31 * result) + lastOutputInfo.hashCode()
            return result
        }

        public override fun toString(): String =
            "Stopped(" +
                    "reason=$reason, " +
                    "requestedParameters=$requestedParameters, " +
                    "lastOutputInfo=$lastOutputInfo)"

        internal companion object {
            @JvmSynthetic
            internal fun create(
                reason: ScreenCaptureStopReason,
                requestedParameters: ScreenCaptureParameters,
                lastOutputInfo: CaptureOutputInfo?,
            ): Stopped = Stopped(reason, requestedParameters, lastOutputInfo)
        }
    }

    /**
     * A permanent terminal state selected because capture failed.
     *
     * The value freezes the requested parameters and the last [Active] output plan, even if no preceding
     * [Running] value exposed those parameters. A terminal state confirms that ordinary engine admission is closed.
     * Session owners retain their outstanding work and cleanup obligations. Use [ScreenCaptureSession.stop] to await
     * logical shutdown and the local projection-stop result.
     *
     * @property problem the stable, caller-facing failure semantics.
     * @property requestedParameters the latest durably accepted requested parameters at terminal selection, or
     *     [ScreenCaptureParameters] defaults if no start was accepted.
     * @property lastOutputInfo the output plan of the last assigned [Active] state, or `null` if none was
     *     assigned. A frame need not have been submitted or encoded for that plan.
     */
    public class Failed private constructor(
        public val problem: ScreenCaptureProblem,
        public val requestedParameters: ScreenCaptureParameters,
        public val lastOutputInfo: CaptureOutputInfo?,
    ) : ScreenCaptureState {
        public override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Failed) return false

            return (problem == other.problem) &&
                    (requestedParameters == other.requestedParameters) &&
                    (lastOutputInfo == other.lastOutputInfo)
        }

        public override fun hashCode(): Int {
            var result: Int = problem.hashCode()
            result = (31 * result) + requestedParameters.hashCode()
            result = (31 * result) + lastOutputInfo.hashCode()
            return result
        }

        public override fun toString(): String =
            "Failed(" +
                    "problem=$problem, " +
                    "requestedParameters=$requestedParameters, " +
                    "lastOutputInfo=$lastOutputInfo)"

        internal companion object {
            @JvmSynthetic
            internal fun create(
                problem: ScreenCaptureProblem,
                requestedParameters: ScreenCaptureParameters,
                lastOutputInfo: CaptureOutputInfo?,
            ): Failed = Failed(problem, requestedParameters, lastOutputInfo)
        }
    }
}

/** The stable reason represented by a terminal [ScreenCaptureState.Stopped] value. */
public enum class ScreenCaptureStopReason {
    /**
     * Stop was requested by the session owner, including through [ScreenCaptureSession.stop],
     * [ScreenCaptureSession.requestStop], or cancellation
     * observed by an entered fresh or already admitted [ScreenCaptureSession.start] invocation.
     */
    Requested,

    /**
     * The Android projection-stop callback reported that the projection session was stopped.
     *
     * This reason has priority over [Requested] and a competing [ScreenCaptureState.Failed] outcome.
     */
    ProjectionStopped,
}

/**
 * Stable caller-facing failure semantics for screen capture operations and states.
 *
 * Callers should branch on these values rather than on optional diagnostic messages or [Throwable] context.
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

    /** Platform, rendering, encoder, ownership, or engine evidence became unsafe or inconsistent. */
    InternalFailure,

    /**
     * On API 33 or later, an observed captured buffer explicitly declared Display P3, which the nominal SDR/sRGB
     * output rejects before readback. This classification does not imply generic gamut or HDR validation.
     */
    UnsupportedColorSpace,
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
