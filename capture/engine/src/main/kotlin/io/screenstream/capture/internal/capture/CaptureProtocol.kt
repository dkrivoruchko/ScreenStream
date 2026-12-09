package io.screenstream.capture.internal.capture

import io.screenstream.capture.ScreenCaptureProblem

internal class CapturePhysicalException(message: String) : Exception(message)

internal class CaptureBoundaryFailure(internal val problem: ScreenCaptureProblem, internal val physicalCause: Throwable) : Exception(physicalCause)

/**
 * Validation failure or closed admission rejects ordinary work before posting. A failed post yields [Rejected]
 * only if Capture revokes the exact command before entry. If entry wins a race with a poster exception, the
 * command remains [Accepted]. [Rejected.cause] carries the validation or dispatch exception, if any.
 *
 * Call [Rejected.acknowledgeSettlement] after settling the rejected request or Read loan. Capture acknowledges
 * a rejected Retire after settling the shared stop result. Until acknowledgement a revoked command blocks a new
 * Capture thread quit claim. Acknowledgement has no effect for work rejected before reservation.
 */
internal sealed interface CapturePostResult {
    data object Accepted : CapturePostResult

    class Rejected(
        val cause: Exception?,
        private val onSettled: (() -> Unit)? = null,
    ) : CapturePostResult {
        fun acknowledgeSettlement() {
            onSettled?.invoke()
        }
    }
}

/**
 * Correlates one Capture owner and one target's [SourceAvailability] instance across notifications and reads.
 * The identity stays the same as the target supplies new images.
 */
internal class CaptureSourceIdentity(private val owner: CaptureOwner, private val sourceAvailability: SourceAvailability) {
    internal fun matches(expectedOwner: CaptureOwner, expectedSourceAvailability: SourceAvailability): Boolean =
        (owner === expectedOwner) && (sourceAvailability === expectedSourceAvailability)
}

/** Correlates projection notifications with one Capture owner and the token of its adopted registration. */
internal class CaptureProjectionIdentity(private val owner: CaptureOwner, private val projectionToken: ProjectionOwner.Token) {
    internal fun matches(expectedOwner: CaptureOwner, expectedProjectionToken: ProjectionOwner.Token): Boolean =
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
     * [cause] preserves the primary Open failure, including an ordinary setup exception. Inline retirement selects
     * a cleanup failure before unsafe residue. Either makes [problem] `InternalFailure`. [retirementFailure] carries
     * the selected throwable only when it differs by identity from [cause].
     */
    class Failed(
        internal val problem: ScreenCaptureProblem,
        internal val cause: Throwable,
        internal val retirementFailure: Throwable? = null,
    ) : CaptureOpenResult
}

/**
 * [CaptureFailureScope.OperationLocal] means Capture proved the owner still usable or fully rolled back.
 * [CaptureFailureScope.OwnerInvalidated] means Capture can no longer prove its graph usable. Later Apply and
 * Read commands that pass the retirement cutoff fail before platform work. Session treats the owner as failed
 * even when the triggering request is no longer current.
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
