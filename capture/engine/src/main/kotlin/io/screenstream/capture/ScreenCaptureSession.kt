package io.screenstream.capture

import android.media.projection.MediaProjection
import io.screenstream.capture.internal.session.SessionCoordinator
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * A single-use screen-capture lifecycle and its observations.
 *
 * A session accepts at most one [MediaProjection], can accept parameter changes while running, and uses one fixed
 * encoder session. A terminal session cannot restart. Create a new session with
 * host-provided projection authority for later capture. Terminal state ends capture authority and new work but is not
 * a receipt for physical cleanup. Call [stop] when the session is no longer needed. Each Flow property retains and
 * returns one stable read-only facade, and those flows remain open for the lifetime of this object.
 *
 * [start] and [stop] are main-safe suspending operations. [updateParameters] and [requestStop] are thread-safe
 * synchronous operations. [requestStop] can run the encoder cutoff hook and Flow publication on the calling
 * thread. Flow getters may be accessed from any thread and do not start capture.
 *
 * [ScreenCaptureProblem] is the only stable failure classification. Throwable details are optional best-effort
 * diagnostic context. Uncontained throwables retain ordinary Kotlin/JVM propagation and do not gain a fabricated
 * session problem or recovery guarantee.
 */
public class ScreenCaptureSession internal constructor(
    private val coordinator: SessionCoordinator,
) {
    /**
     * Latest lifecycle state, initially [ScreenCaptureState.NotStarted].
     *
     * Rapid assignments may be conflated. This flow is independent from [stats] and [diagnosticEvents], so there is no
     * guaranteed cross-flow collector ordering or atomic combined snapshot. An immediate dispatcher can run
     * collectors inline. Keep collectors nonblocking and avoid synchronous reentry into operations that depend
     * on publication. A collector dispatch failure can fail the run during ordinary publication or interrupt
     * shutdown during terminal publication.
     */
    public val state: StateFlow<ScreenCaptureState>
        get() = coordinator.state

    /**
     * Latest coherent capture statistics. Initially, counters are zero and no readback duration has been measured.
     *
     * Rapid assignments may be conflated. This flow is independent from [state] and [diagnosticEvents], so there is no
     * guaranteed cross-flow collector ordering or atomic combined snapshot. Collectors have the same nonblocking and
     * non-reentrant responsibilities as [state] collectors.
     */
    public val stats: StateFlow<ScreenCaptureStats>
        get() = coordinator.stats

    /**
     * Best-effort, non-authoritative diagnostic events for this session.
     *
     * This flow has no replay and uses a bounded, lossy buffer. Collectors have the same nonblocking and non-reentrant
     * responsibilities as [state] collectors. Event presence, text, cause, count, order, or loss is not correctness
     * evidence or a lifecycle or cleanup receipt. Sources and event names are extensible.
     */
    public val diagnosticEvents: SharedFlow<ScreenCaptureDiagnosticEvent>
        get() = coordinator.diagnosticEvents

    /**
     * Starts capture with the projection authority transferred by [ScreenCaptureEngine.createSession].
     *
     * Normal return confirms that [ScreenCaptureState.Active] was assigned and the engine revalidated capture
     * readiness after publication. If that recheck fails, start remains pending until a later usable Active
     * assignment or a terminal outcome. Once success is settled, it remains settled even if the session stops
     * before the caller resumes.
     *
     * This operation does not wait for a source frame, target processing, or physical cleanup.
     * The first Active assignment can be reserved within 10 seconds of the pre-admission elapsed-realtime sample,
     * including deep sleep. A current check at or after expiry can fail startup with
     * [ScreenCaptureProblem.CaptureUnavailable]. Reserving first Active ends the window, even if the subsequent
     * readiness check fails.
     *
     * If this invocation enters while the session is fresh and observes caller cancellation before admission, it
     * atomically requests owner stop and propagates cancellation. Cancellation after admission likewise requests
     * owner stop and propagates to this caller. A cancelled repeated or losing invocation has no authority to stop the
     * admitted run. The session retains projection ownership if start never enters or fails before admission.
     *
     * @param initialParameters initial desired parameters. Omitting the request uses [ScreenCaptureParameters.DEFAULT].
     * @throws kotlinx.coroutines.CancellationException if the caller is cancelled, or if a normal stop or Android
     *     projection stop resolves startup before success has been settled, even if [ScreenCaptureState.Active] was
     *     already observed. Cancellation caused by a normal stop can be caught while the caller's Job remains active.
     * @throws IllegalStateException if this session has already accepted a start, a stop or failure has closed start
     *     admission (even before terminal [state] is published), or it loses a concurrent start race.
     * @throws ScreenCaptureException for preparation or startup failure, including clock or deadline arithmetic
     *     failure before admission. A pre-admission failure can leave [state] at [ScreenCaptureState.NotStarted].
     */
    public suspend fun start(
        initialParameters: ScreenCaptureParameters = ScreenCaptureParameters.DEFAULT,
    ): Unit = coordinator.start(initialParameters)

    /**
     * Durably requests the newest parameters for a running session.
     *
     * This operation is accepted once the engine enters its running phase and before the first stop or failure closes
     * admission. The published [state] can briefly still be [ScreenCaptureState.Starting] when update admission opens;
     * a state snapshot is not an atomic admission check. Callers should await successful [start] or observe
     * [ScreenCaptureState.Running] before submitting updates, and still handle a shutdown race. A state-based wait
     * should also handle an early [ScreenCaptureState.Stopped] or [ScreenCaptureState.Failed] without updating.
     *
     * [parameters] is the complete desired snapshot. The engine retains it as supplied and reports geometry-dependent
     * rejection through [state]. Invalid geometry reports [ScreenCaptureProblem.InvalidRequest]. Valid dimensions
     * beyond RGBA capacity report [ScreenCaptureProblem.ResourceExhausted].
     *
     * An equal request is usually a no-op. If the latest accepted request is [ScreenCaptureState.Suspended] and
     * no newer request or reevaluation is pending, resubmitting it admits one reevaluation. A later update or terminal
     * outcome can supersede it before a physical attempt. A persistent problem can suspend it again, with no
     * automatic retry. Return acknowledges the request or reevaluation. Use [state] to observe reconciliation.
     *
     * @param parameters deeply immutable desired capture parameters.
     * @throws IllegalStateException if the engine has not entered its running phase or a stop or failure has closed
     *     admission.
     * @throws ScreenCaptureException with [ScreenCaptureProblem.InternalFailure] if the request cannot receive a
     *     required session identity. The same failure is offered as the run outcome, subject to terminal priority.
     */
    public fun updateParameters(parameters: ScreenCaptureParameters): Unit =
        coordinator.updateParameters(parameters)

    /**
     * Requests shutdown as in [requestStop], then suspends as needed to await logical session completion.
     *
     * Normal return means terminal [state] and final [stats] are assigned, startup is settled, and admission to new
     * session work is closed. The session's projection stop call has returned normally and will not repeat.
     * A session already in [ScreenCaptureState.Failed] can still stop successfully.
     *
     * This operation may return before physical resource cleanup has completed.
     *
     * Repeated callers share the same shutdown result. Each entered invocation requests stop even if already
     * cancelled; cancellation affects only that caller's wait. Required work that never completes can leave the wait
     * pending indefinitely.
     *
     * A required shutdown dispatch can fail before terminal [state] and final [stats] are assigned, startup is settled,
     * or the projection stop call is made.
     *
     * @throws kotlinx.coroutines.CancellationException if the caller is cancelled.
     * @throws ScreenCaptureException with [ScreenCaptureProblem.InternalFailure] if required shutdown dispatch or
     *     projection stop fails, independently of the capture outcome.
     */
    public suspend fun stop(): Unit = coordinator.stop()

    /**
     * Requests stop without awaiting completion when a suspending [stop] call is unsuitable.
     *
     * This function is idempotent. It closes admission to start, parameter updates, and new session work before
     * returning, including when called before [start]. Before Control transfer it can invoke the encoder cutoff
     * hook and publish terminal state inline. Outstanding work and cleanup can continue after it returns.
     */
    public fun requestStop(): Unit = coordinator.requestStop()
}
