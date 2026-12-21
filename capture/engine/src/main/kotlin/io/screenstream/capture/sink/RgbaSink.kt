package io.screenstream.capture.sink

import io.screenstream.capture.ScreenCaptureProblem

/** Supplies storage and consumes transformed RGBA frames. A sink may restrict an instance to a single capture run. */
public fun interface RgbaSink {
    /**
     * Attaches an idle sink session synchronously during capture session creation. Allocate input resources in
     * [RgbaSession.prepare]. If attachment throws, the exception propagates to the caller and the sink must
     * clean up any state it created.
     *
     * @param isAdmissionOpen Live, read-only check of session admission. It can return true before startup or
     * while input is paused. Check [CaptureRevision.status] when reserving work for a specific revision.
     * You can make both checks while briefly holding a private sink lock. Each can wait for the session lock
     * and returns a separate snapshot that can become stale immediately. Neither calls into the sink.
     * Release your lock before reporting frame completion.
     */
    public fun attach(isAdmissionOpen: () -> Boolean): RgbaSession
}

/**
 * Owns input storage, processing, scheduling and cleanup for one capture run. The engine borrows at most
 * one buffer at a time per session.
 *
 * Calls may arrive on different threads. Return promptly from each hook and bound any deferred work.
 * Throwables outside [Exception] escape the engine's hook handling and give no assurance of cleanup.
 */
public interface RgbaSession {
    /**
     * Receives input changes on the session's control thread outside engine locks. Revision status can change
     * before the next notification. An [Exception] here offers [ScreenCaptureProblem.InternalFailure] for the run.
     */
    public fun onCaptureInputChanged(change: CaptureInputChange): Unit = Unit

    /**
     * Starts one preparation, possibly with the same dimensions as before. Report [RgbaPreparation.ready] or
     * [RgbaPreparation.reject] exactly once, inline or later, even if shutdown intervenes. Admission may close
     * between the engine's decision and entry to this call. A pending preparation can delay close indefinitely.
     *
     * Within one capture run, `prepare` calls never overlap. If a call returns normally, the engine waits for
     * that input's [RgbaPreparation.ready] or [RgbaPreparation.reject] report before calling `prepare` again,
     * even if a newer request supersedes the old one. The next `prepare` can begin before the reporting call returns.
     *
     * The engine acts on the result only after a normal return. If this call throws, it ignores readiness and
     * rejection reports. An [Exception] fails the preparation with [ScreenCaptureProblem.InternalFailure].
     * The sink retains responsibility for any resources left by a failed or late preparation.
     */
    public fun prepare(input: RgbaPreparation)

    /**
     * Fences new work without waiting for outstanding operations. Override the default no-op if work can start
     * independently of engine calls, including queued processing, delivery or later preparation setup. Recheck
     * cutoff after retiring an old layout and before entering successor setup. Already entered work can finish.
     * Settle every deferred frame, including one whose queued work was cancelled.
     *
     * Cutoff can run on a caller or startup thread before the control thread takes over. An [Exception] allows
     * logical shutdown to proceed but prevents [requestClose]. A blocked cutoff can stall logical shutdown.
     */
    public fun requestCutoff(): Unit = Unit

    /**
     * Requests physical release, even for an unstarted session. Normal shutdown dispatches close off the control
     * thread after [requestCutoff] returns normally, pending preparation settles and the engine's loan returns.
     * If capture session creation fails after attachment, the engine closes admission and calls this method
     * directly on the creating thread without calling [requestCutoff].
     *
     * Close is attempted at most once and dispatch can fail. Keep displaced resources and deferred work until
     * they actually settle. Both close and logical shutdown can precede deferred completion.
     */
    public fun requestClose()
}

/**
 * Signals for one preparation and the layout it establishes. Calls can come from any thread. Make the state
 * required by each report visible before calling. Once [RgbaSession.prepare] has returned, the engine can act
 * on a report before the reporting call returns.
 */
public interface RgbaPreparation {
    /** Exact pixel layout to prepare. Matching dimensions alone do not establish readiness for this preparation. */
    public val layout: Rgba8888Layout

    /**
     * Report success only once [layout] is ready to lend and all incompatible resources have retired.
     * Compatible resources may be reused. The engine installs the lender for this preparation only after
     * [RgbaSession.prepare] returns normally. Replacement or readiness invalidation revokes it for new
     * reservations. Closing admission also revokes it before [RgbaSession.requestCutoff] runs.
     *
     * @param tryBorrow Return promptly with an exclusive [RgbaLoan], [BorrowResult.Busy] or [InputFailure].
     * An already reserved call may enter after admission closes. An [Exception] counts as a borrowing failure
     * with [ScreenCaptureProblem.InternalFailure].
     */
    public fun ready(tryBorrow: () -> BorrowResult)

    /** Reports a failed preparation instead of [ready]. Failure of a current request can end the run. */
    public fun reject(failure: InputFailure)

    /**
     * Signal when this prepared layout can lend again after [BorrowResult.Busy]. The engine can coalesce
     * signals and recheck the latest available image. Signals from displaced preparations have no effect.
     */
    public fun inputAvailable()

    /**
     * Offers a terminal failure for this layout only while admission is open and this preparation is pending
     * or installed, even after a newer request. A pending preparation still requires [ready] or [reject].
     *
     * Use [reject] alone when only the preparation attempt failed.
     */
    public fun reportLayoutFailure(failure: InputFailure)
}
