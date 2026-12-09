package io.screenstream.capture.internal.capture

import io.screenstream.capture.ColorMode
import io.screenstream.capture.ImageRect
import io.screenstream.capture.Mirror
import io.screenstream.capture.Rotation
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.encoder.Rgba8888Layout

internal class CapturePhysicalException(message: String) : Exception(message)

internal class CaptureBoundaryFailure(internal val problem: ScreenCaptureProblem, internal val physicalCause: Throwable) : Exception(physicalCause)

internal enum class CaptureTargetMode { Full, Downscaled, }

/**
 * One physical capture configuration. [sourceWidthPx] and [sourceHeightPx] define logical crop space.
 * [minimumTargetWidthPx] and [minimumTargetHeightPx] specify the required producer surface extent, while
 * [rgbaLayout] specifies the final readback range. On compatible reuse the virtual display uses the retained
 * target extent, which may be larger than the plan minimum. Actual producer-buffer dimensions are unmeasured.
 * [hasSameCaptureConfigurationAs] checks physical equivalence. Requests still correlate by exact plan instance.
 */
internal class CapturePlan(
    internal val appliedSourceRect: ImageRect,
    internal val rotation: Rotation,
    internal val mirror: Mirror,
    internal val colorMode: ColorMode,
    internal val sourceWidthPx: Int,
    internal val sourceHeightPx: Int,
    internal val densityDpi: Int,
    internal val targetMode: CaptureTargetMode,
    internal val minimumTargetWidthPx: Int,
    internal val minimumTargetHeightPx: Int,
    internal val rgbaLayout: Rgba8888Layout,
) {
    internal val outputWidthPx: Int
        get() = rgbaLayout.widthPx

    internal val outputHeightPx: Int
        get() = rgbaLayout.heightPx

    internal val rgbaCarrierByteCount: Int
        get() = rgbaLayout.byteCount

    internal fun hasSameCaptureConfigurationAs(other: CapturePlan): Boolean =
        (appliedSourceRect == other.appliedSourceRect) &&
                (rotation == other.rotation) && (mirror == other.mirror) && (colorMode == other.colorMode) &&
                (sourceWidthPx == other.sourceWidthPx) && (sourceHeightPx == other.sourceHeightPx) &&
                (densityDpi == other.densityDpi) && (targetMode == other.targetMode) &&
                (minimumTargetWidthPx == other.minimumTargetWidthPx) && (minimumTargetHeightPx == other.minimumTargetHeightPx) &&
                rgbaLayout.hasSameDimensionsAs(other.rgbaLayout)

    init {
        require(sourceWidthPx > 0)
        require(sourceHeightPx > 0)
        require(densityDpi > 0)
        require(minimumTargetWidthPx > 0)
        require(minimumTargetHeightPx > 0)
    }
}

/**
 * Correlates one Capture owner and one target's [SourceAvailability] instance across notifications and reads.
 * The identity stays the same as the target supplies new images.
 */
internal class CaptureSourceIdentity(private val owner: SessionCaptureOwner, private val sourceAvailability: SourceAvailability) {
    internal fun names(expectedOwner: SessionCaptureOwner, expectedSourceAvailability: SourceAvailability): Boolean =
        (owner === expectedOwner) && (sourceAvailability === expectedSourceAvailability)
}

/** Correlates projection notifications with one Capture owner and the token of its adopted registration. */
internal class CaptureProjectionIdentity(private val owner: SessionCaptureOwner, private val projectionToken: ProjectionOwner.Token) {
    internal fun names(expectedOwner: SessionCaptureOwner, expectedProjectionToken: ProjectionOwner.Token): Boolean =
        (owner === expectedOwner) && (projectionToken === expectedProjectionToken)
}

internal sealed interface CaptureOpenResult {
    data object CutoffInert : CaptureOpenResult
    class Opened(
        internal val plan: CapturePlan,
        internal val sourceIdentity: CaptureSourceIdentity,
        internal val projectionIdentity: CaptureProjectionIdentity,
    ) : CaptureOpenResult

    /**
     * For a typed Open failure, [retirementFailure] carries the selected cleanup failure, or otherwise the unsafe
     * residue, from inline retirement when it is a different throwable from [cause]. [problem] already includes its
     * escalation to `InternalFailure`.
     */
    class Failed(
        internal val problem: ScreenCaptureProblem,
        internal val cause: Throwable,
        internal val retirementFailure: Throwable? = null,
    ) : CaptureOpenResult
}

/**
 * [CaptureFailureScope.OperationLocal]: Capture proved the owner still usable or fully rolled back; only this
 * request failed. [CaptureFailureScope.OwnerInvalidated]: Capture can no longer prove its graph usable; later Apply
 * and Read that pass the retirement cutoff fail before platform work, and Session treats the owner as failed even
 * when the request is no longer current.
 */
internal enum class CaptureFailureScope { OperationLocal, OwnerInvalidated, }

internal sealed interface CaptureApplyResult {
    data object CutoffInert : CaptureApplyResult
    class Applied(internal val plan: CapturePlan, internal val sourceIdentity: CaptureSourceIdentity) : CaptureApplyResult
    class ResourceDenied(internal val cause: Throwable) : CaptureApplyResult
    class Failed(
        internal val problem: ScreenCaptureProblem,
        internal val cause: Throwable,
        internal val scope: CaptureFailureScope,
    ) : CaptureApplyResult
}

internal sealed interface CaptureReadResult {
    /**
     * A completed write to the RGBA loan. [readbackDurationNanos] is the difference in nanoseconds between
     * elapsed-realtime samples taken immediately before and after the pixel read.
     */
    class Filled(internal val readbackDurationNanos: Long) : CaptureReadResult {
        init {
            require(readbackDurationNanos >= 0L)
        }
    }

    data object CutoffInert : CaptureReadResult

    /**
     * [sourceMayHaveBeenConsumed] includes a latch attempt that threw. [sourceOpportunityAvailable] is separate
     * evidence that the exact usable source still has an opportunity after this Read. Session restores its
     * opportunity only from that evidence on an operation-local failure. A failed Read can leave bytes in the loan.
     * Session submits only a current, successful fill.
     */
    class Failed(
        internal val problem: ScreenCaptureProblem,
        internal val cause: Throwable,
        internal val sourceMayHaveBeenConsumed: Boolean,
        internal val scope: CaptureFailureScope,
        internal val sourceOpportunityAvailable: Boolean = false,
    ) : CaptureReadResult
}

/**
 * Receives the result of one accepted read, including pre-entry cutoff, after Capture attempts any source
 * reservation settlement and releases its command slot. If settlement throws an ordinary exception, Capture attempts
 * retirement and returns an owner-invalidating failure that keeps the problem and cause of any failure this Read
 * already produced.
 */
internal fun interface CaptureReadReturnPort {
    fun onReadReturned(result: CaptureReadResult)
}

/** Carries physical results and correlated notifications to Session, which decides their currentness. */
internal interface SessionCaptureFactPort {
    fun onOpenReturned(result: CaptureOpenResult)

    fun onApplyReturned(result: CaptureApplyResult)

    fun onSourceAvailable(sourceIdentity: CaptureSourceIdentity)

    fun onProjectionStopped(projectionIdentity: CaptureProjectionIdentity)

    fun onCapturedContentResize(projectionIdentity: CaptureProjectionIdentity, widthPx: Int, heightPx: Int)

    fun onCapturedContentVisibilityChanged(projectionIdentity: CaptureProjectionIdentity, isVisible: Boolean)

    /** Reports an ordinary exception from a capture callback or while forwarding a result or fact. */
    fun onCaptureNotificationException(failure: Exception)
}

/**
 * Coalesces frame signals into a single read opportunity for one target. Signals while available or reserved
 * leave that opportunity unchanged. A successful or possibly consuming read clears the reservation. [settleReservation]
 * restores availability when `sourceMayHaveBeenConsumed` is false. A later listener turn may signal another
 * opportunity even if the last read already latched the image it announced.
 */
internal class SourceAvailability {
    internal class Token

    private enum class State { Unavailable, Available, Reserved, }

    internal val token: Token = Token()
    private var state: State = State.Unavailable

    internal val isAvailable: Boolean
        get() = state == State.Available

    internal fun markAvailable(): Boolean {
        if (state != State.Unavailable) return false
        state = State.Available
        return true
    }

    internal fun tryReserve(): Boolean {
        if (state != State.Available) return false
        state = State.Reserved
        return true
    }

    internal fun settleReservation(sourceMayHaveBeenConsumed: Boolean) {
        check(state == State.Reserved)
        state = if (sourceMayHaveBeenConsumed) State.Unavailable else State.Available
    }
}
