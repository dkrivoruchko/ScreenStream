package io.screenstream.capture.sink

import io.screenstream.capture.ScreenCaptureProblem
import java.nio.ByteBuffer

/** A lender returns one [RgbaLoan], [Busy] or [InputFailure] for each borrow attempt. */
public sealed interface BorrowResult {
    /**
     * No buffer is available yet. The engine retains the source opportunity without polling or advancing
     * capture cadence. A newer image can replace it. Call [RgbaPreparation.inputAvailable] when able to lend.
     */
    public data object Busy : BorrowResult
}

/**
 * Exclusive engine access to sink-owned storage for one [Rgba8888Layout] image. Keep the buffer and backing
 * storage accessible. Until [submit] or [discard], do not access the pixels, change the buffer's position
 * or limit, or access the storage through duplicates, slices or other aliases.
 *
 * If the buffer fails validation before read installation, the engine calls [discard] without reading,
 * advancing cadence or counting a frame or drop. While admission is open and the operation is current,
 * this can fail the run with [ScreenCaptureProblem.InternalFailure]. An [InputFailure] returned by
 * that [discard] takes priority.
 *
 * Once a read is installed, handback requires the matching read return or definite rejection before entry.
 * Reconfiguration, cancellation and shutdown can leave the loan outstanding. Return promptly from either hook.
 * A normal return releases the engine's loan even on failure. A throw leaves it unresolved and prevents close.
 * A thrown [Exception] can fail the run even for an obsolete frame.
 *
 * @property buffer The exact writable direct buffer lent at position zero, with limit and capacity both equal
 * to [Rgba8888Layout.byteCount].
 */
public abstract class RgbaLoan protected constructor(
    public val buffer: ByteBuffer,
) : BorrowResult {
    /**
     * Returns an unused loan, including after a failed or obsolete read. Settle synchronously. A late discard
     * can run on the thread reporting the read return, even after logical shutdown. The engine's EGL context
     * may still be current. Leave the context and binding untouched. Use your own thread and context for
     * graphics work.
     */
    public abstract fun discard(): Handback.Immediate

    /**
     * Returns filled pixels with their exact [frame] metadata. The engine decides to submit while the revision
     * is current, then calls this hook outside its lock. Check [CaptureRevision.status] when reserving work.
     * If the revision is no longer active, the sink can return [Handback.Done] without processing the pixels.
     *
     * Return [Handback.Deferred] only when taking responsibility for reporting the outcome through [frame].
     * An immediate result must have no completion report. To retain pixels, exclude their storage from lending
     * while in use or copy them before reuse. Keep the matching output information and read grant time.
     */
    public abstract fun submit(frame: FrameSubmission): Handback
}

/** Result of returning an [RgbaLoan] to its sink. */
public sealed interface Handback {
    /** A final outcome with no further completion report for this loan. */
    public sealed interface Immediate : Handback

    /** Successful settlement. The sink decides when the storage can be lent again. */
    public data object Done : Immediate

    /**
     * [RgbaLoan.submit] has transferred responsibility for settlement to the sink. During ordinary capture,
     * further borrowing and physical reconfiguration wait until the engine consumes the matching completion.
     * The sink still owns the work if the session ends first.
     */
    public data object Deferred : Handback
}

/**
 * A rejection, borrow failure, handback failure or deferred frame failure can end the run if the operation
 * is current. [RgbaPreparation.reportLayoutFailure] can end the run across revisions while that preparation
 * is pending or installed. The sink remains responsible for resources whose release is unconfirmed.
 *
 * @property problem Stable capture problem.
 * @property cause Optional diagnostic context.
 */
public class InputFailure(
    public val problem: ScreenCaptureProblem,
    public val cause: Throwable? = null,
) : BorrowResult, Handback.Immediate

/**
 * Identifies a filled loan's pixels and receives its deferred result. For [Handback.Deferred], report exactly
 * once using [complete] or [completeAndInvalidateReadiness], from any thread, even after cutoff. Early reports
 * count only after [RgbaLoan.submit] returns [Handback.Deferred] normally. Duplicate reports or a report
 * paired with an immediate return can fail the run.
 *
 * Make the reported state visible before calling. Once submission has returned, the engine can act on a
 * report before the reporting call returns.
 */
public interface FrameSubmission {
    /** Applied revision for these pixels. Its [CaptureRevision.outputInfo] is immutable and its status is live. */
    public val revision: CaptureRevision

    /**
     * Elapsed-realtime nanoseconds, including deep sleep, sampled for the installed read before borrowing
     * the buffer. The engine latches the source image later.
     */
    public val readGrantTimeNs: Long

    /**
     * Report [Handback.Done] when work settles successfully, including after cancellation by cutoff.
     * Report an [InputFailure] as soon as failure is known.
     */
    public fun complete(result: Handback.Immediate = Handback.Done)

    /**
     * Reports finished work that invalidates the matching layout's readiness. Use instead of [complete].
     * Even an obsolete frame can require fresh preparation before the engine borrows again.
     */
    public fun completeAndInvalidateReadiness()
}
