package io.screenstream.capture

import android.content.Context
import android.media.projection.MediaProjection
import androidx.annotation.CheckResult
import io.screenstream.capture.internal.metrics.DisplayMetricsSource
import io.screenstream.capture.internal.metrics.SessionMetricsSourceSelection
import io.screenstream.capture.internal.runtime.AndroidCaptureRuntime
import io.screenstream.capture.internal.session.SessionCoordinator
import io.screenstream.capture.internal.session.SessionLifecycle
import io.screenstream.capture.internal.session.SinkAdmission
import io.screenstream.capture.sink.RgbaSession
import io.screenstream.capture.sink.RgbaSink
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * A single capture run with one [MediaProjection] and one attached [RgbaSession].
 *
 * The host obtains fresh user consent and an unused [MediaProjection] for each run, meets permission and
 * foreground-service requirements, and protects captured data. The engine declares and starts no application
 * component.
 *
 * A successful [create] transfers projection ownership to the idle session. The session accepts at most one
 * [start]. During startup, the engine registers its projection callback before attempting to create the virtual
 * display. It makes at most one creation attempt. Call [requestStop] when done, even if startup never begins.
 * Use [awaitStopped] to check logical shutdown. A terminal session cannot restart.
 *
 * Operations and Flow getters are thread-safe. Each Flow property returns a stable read-only view that stays
 * open after shutdown. Reading it does not start capture. [start] publishes the initial transition on the calling
 * thread. Before the control thread takes over, [start] and [requestStop] can invoke sink cutoff and publish
 * terminal values inline. A throwable outside [Exception] from cutoff or publication escapes.
 *
 * With an immediate or unconfined dispatcher, callers suspended in [start] or [awaitStopped] can resume
 * inline on the thread reporting completion. Blocking that thread can stall capture or cleanup.
 * When [awaitStopped] resumes inline, the engine's EGL context may still be current. Leave the context
 * and binding untouched. Run graphics work on your own thread with your own context.
 *
 * [ScreenCaptureProblem] supplies the stable failure classification. Throwable details are optional diagnostic
 * context. Uncontained throwables follow ordinary Kotlin/JVM propagation without a recovery guarantee.
 */
public class ScreenCaptureSession private constructor(
    private val coordinator: SessionCoordinator,
) {
    /**
     * Latest lifecycle state, initially [ScreenCaptureState.NotStarted].
     *
     * Rapid assignments may be conflated. The three flows have no combined snapshot or cross-flow delivery order.
     * An immediate dispatcher can run collectors inline. Keep collectors nonblocking and avoid synchronous reentry
     * into operations that depend on publication. A collector dispatcher failure can fail the run during ordinary
     * publication. A dispatcher [Exception] assigning final statistics or terminal state fails [awaitStopped].
     * The engine still attempts both assignments, settles pending startup with the selected outcome and requests
     * independent retirement. Affected collectors may stop receiving updates even if the latest value changed.
     */
    public val state: StateFlow<ScreenCaptureState>
        get() = coordinator.state

    /**
     * Latest coherent statistics, initially zero counts and no readback sample. Rapid assignments may be conflated.
     * Collectors have the same nonblocking and reentry obligations as [state] collectors.
     */
    public val stats: StateFlow<ScreenCaptureStats>
        get() = coordinator.stats

    /**
     * Best-effort diagnostic events with a bounded, lossy buffer and no replay. Collectors have the same nonblocking
     * and reentry obligations as [state] collectors. Events can arrive after terminal publication. Their presence,
     * text, cause, count, order or loss cannot establish lifecycle or cleanup progress.
     */
    public val diagnosticEvents: SharedFlow<ScreenCaptureDiagnosticEvent>
        get() = coordinator.diagnosticEvents

    /**
     * Starts the run with [initial] settings and waits for readiness or a terminal outcome.
     *
     * [ScreenCaptureStart.Ready] requires an [ScreenCaptureState.Active] assignment followed by a successful
     * readiness recheck. If the recheck fails, startup waits for a later usable assignment or a terminal outcome.
     * A normal owner or projection stop that settles admitted startup returns [ScreenCaptureStart.Stopped].
     * Neither result waits for a source image, sink processing or physical cleanup.
     *
     * Keep the application's main Looper responsive. On API 34 and later, readiness requires the first valid
     * captured-content resize callback, which the engine receives on that Looper.
     *
     * First `Active` requires an elapsed-realtime eligibility sample before the ten-second deadline measured
     * from the sample taken before admission. A current check at or after expiry can fail startup with
     * [ScreenCaptureProblem.CaptureUnavailable]. Reserving the first `Active` consumes the deadline even if
     * readiness changes before startup settles. If required work never runs, startup can remain pending.
     *
     * Caller cancellation observed while this invocation is still eligible for a fresh start or after it wins
     * admission requests stop and propagates to the caller. A cancelled repeated or losing invocation cannot
     * stop the admitted run. The session retains the projection if startup fails before admission.
     *
     * @throws kotlinx.coroutines.CancellationException if the caller is cancelled.
     * @throws IllegalStateException if a start was already accepted, admission closed or another start wins.
     * @throws ScreenCaptureException for startup failure, including clock or deadline arithmetic failure before
     *     admission. A pre-admission failure can leave [state] at [ScreenCaptureState.NotStarted].
     */
    public suspend fun start(initial: ScreenCaptureParameters = ScreenCaptureParameters()): ScreenCaptureStart =
        coordinator.start(initial)

    /**
     * Offers [parameters] as the complete desired settings for a running session.
     *
     * Accepting an unequal request immediately prevents new submission decisions for older work. Already reserved
     * submissions can still proceed. Accepting an equal request leaves the retained object in place and never
     * retries a suspension. Use [tryRetrySuspended] to retry. The session can accept updates while [state] still
     * shows [ScreenCaptureState.Starting].
     *
     * A true result acknowledges admission before dispatch. Dispatch can fail and later requests can supersede
     * this one. Observe [state] for reconciliation. Invalid geometry reports [ScreenCaptureProblem.InvalidRequest]
     * and a valid size beyond RGBA capacity reports [ScreenCaptureProblem.ResourceExhausted].
     *
     * Applying settings does not force a new frame. Without a pending frame notification, a quiet source
     * can leave the sink waiting indefinitely.
     *
     * @return false before the running phase or once a stop or failure closes admission, true otherwise.
     * @throws ScreenCaptureException with [ScreenCaptureProblem.InternalFailure] if revision allocation fails.
     *     The engine also offers this failure as the run outcome, subject to terminal priority.
     */
    public fun tryUpdate(parameters: ScreenCaptureParameters): Boolean = coordinator.tryUpdate(parameters)

    /**
     * Requests one reevaluation of the retained settings if the running session has settled in
     * [ScreenCaptureState.Suspended] with no pending successor and admission remains open.
     *
     * [expected] must equal the retained request including frame rate. A later suspension with equal settings also
     * qualifies. The engine keeps the retained object. A true result acknowledges admission before dispatch.
     * Dispatch can fail, a later update or shutdown can supersede the retry before an attempt, and a persistent
     * problem can suspend the run again. There is no automatic retry timer.
     * An accepted retry can leave [state] unchanged and produce no new emission.
     *
     * @return true if the retry was admitted, false if any condition failed.
     * @throws ScreenCaptureException with [ScreenCaptureProblem.InternalFailure] if revision allocation fails.
     *     The engine also offers this failure as the run outcome, subject to terminal priority.
     */
    public fun tryRetrySuspended(expected: ScreenCaptureParameters): Boolean = coordinator.tryRetrySuspended(expected)

    /**
     * Idempotently closes admission to startup, updates, retries and new session work before returning.
     *
     * This can invoke sink cutoff and publish terminal values inline before control-thread takeover.
     * Outstanding work and cleanup can continue. Use [awaitStopped] to observe shutdown completion or failure.
     */
    public fun requestStop(): Unit = coordinator.requestStop()

    /**
     * Waits for logical shutdown without requesting it. To initiate shutdown, call [requestStop] separately.
     *
     * Normal return confirms that final [stats] and terminal [state] were assigned, startup settled and the
     * session's projection stop call returned normally. A [ScreenCaptureState.Failed] run can shut down successfully.
     * Outstanding reads, sink work, graphics cleanup and thread retirement can outlive this wait.
     *
     * Callers share the shutdown result. Cancellation affects only this wait. If the session stays open or required
     * work never completes, the wait can remain pending indefinitely. A required dispatch failure can take priority
     * before terminal selection, leaving startup pending. A terminal assignment failure ends the wait without
     * waiting for projection stop. Neither failure changes the capture outcome.
     *
     * Shutdown can fail before the session attempts to stop the projection. The session retains ownership
     * on failure. Do not use or stop the projection yourself.
     *
     * @return the selected [ScreenCaptureState.Stopped] or [ScreenCaptureState.Failed] outcome.
     * @throws kotlinx.coroutines.CancellationException if the caller is cancelled.
     * @throws ScreenCaptureShutdownException for a required shutdown dispatch, terminal assignment or projection
     *     stop failure.
     */
    public suspend fun awaitStopped(): ScreenCaptureState.Terminal = coordinator.awaitStopped()

    public companion object {
        /**
         * Creates an idle session using [context]'s application context to observe the default display.
         *
         * [sink] attaches synchronously before capture starts. A throwable from [RgbaSink.attach] propagates
         * unchanged. On any factory failure the caller retains [projection] and must stop it. On success only the
         * session may use or stop it. Call [ScreenCaptureSession.requestStop] even if the session never starts.
         *
         * @throws IllegalArgumentException if an application context or display service is unavailable.
         */
        @CheckResult
        public fun create(context: Context, projection: MediaProjection, sink: RgbaSink): ScreenCaptureSession {
            val metricsSource = DisplayMetricsSource.forDefaultDisplay(context, AndroidCaptureRuntime.workerDispatcher)
            return attachSinkAndCreateSession(SessionMetricsSourceSelection.DefaultDisplay(metricsSource), projection, sink)
        }

        /**
         * Creates an idle session retaining the exact [metricsSource]. The session can subscribe and close on an
         * engine worker. Use [CaptureMetricsSource.fromDisplay] to follow a specific display.
         *
         * [sink] attaches synchronously before capture starts. A throwable from [RgbaSink.attach] propagates
         * unchanged. On any factory failure the caller retains [projection] and must stop it. On success only the
         * session may use or stop it. Call [ScreenCaptureSession.requestStop] even if the session never starts.
         */
        @CheckResult
        public fun create(metricsSource: CaptureMetricsSource, projection: MediaProjection, sink: RgbaSink): ScreenCaptureSession =
            attachSinkAndCreateSession(SessionMetricsSourceSelection.Explicit(metricsSource), projection, sink)

        private fun attachSinkAndCreateSession(
            metricsSourceSelection: SessionMetricsSourceSelection,
            projection: MediaProjection,
            sink: RgbaSink,
        ): ScreenCaptureSession {
            val sessionGate = Any()
            val lifecycle = SessionLifecycle()
            val sinkAdmission = SinkAdmission(sessionGate, lifecycle)
            var sinkSession: RgbaSession? = null
            try {
                sinkSession = sink.attach(sinkAdmission)
                val coordinator = SessionCoordinator(
                    metricsSourceSelection,
                    sinkSession = sinkSession,
                    sinkAdmission = sinkAdmission,
                    sessionGate = sessionGate,
                    lifecycle = lifecycle,
                )
                val session = create(coordinator)
                coordinator.adoptProjection(projection)
                return session
            } catch (creationFailure: Throwable) {
                // The sink can retain the admission check even when attach throws.
                synchronized(sessionGate) { sinkAdmission.closeLocked() }
                try {
                    sinkSession?.requestClose()
                } catch (closeFailure: Exception) {
                    if (closeFailure !== creationFailure) creationFailure.addSuppressed(closeFailure)
                } catch (closeFailure: Throwable) {
                    if (closeFailure !== creationFailure) closeFailure.addSuppressed(creationFailure)
                    throw closeFailure
                }
                throw creationFailure
            }
        }

        @JvmSynthetic
        internal fun create(coordinator: SessionCoordinator): ScreenCaptureSession = ScreenCaptureSession(coordinator)
    }
}

/** Settlement of an admitted [ScreenCaptureSession.start] call, independent of later session changes. */
public enum class ScreenCaptureStart {
    /** The engine confirmed capture readiness after publication. The run can already have changed or ended. */
    Ready,

    /** An owner or projection stop settled startup before readiness was confirmed. */
    Stopped,
}

/**
 * A failure of logical shutdown reported by [ScreenCaptureSession.awaitStopped].
 *
 * Each waiter receives its own exception with the same underlying [ScreenCaptureException] for
 * [ScreenCaptureProblem.InternalFailure]. The outcome is fixed when shutdown failure is recorded, even if a
 * later terminal publication reaches observers.
 *
 * @property outcome claimed capture outcome, or `null` if a required dispatch failed before terminal selection.
 */
public class ScreenCaptureShutdownException private constructor(
    public val outcome: ScreenCaptureState.Terminal?,
    cause: ScreenCaptureException,
) : Exception(cause) {
    internal companion object {
        @JvmSynthetic
        internal fun create(outcome: ScreenCaptureState.Terminal?, cause: ScreenCaptureException): ScreenCaptureShutdownException =
            ScreenCaptureShutdownException(outcome, cause)
    }
}
