package io.screenstream.capture.encoder

import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.ScreenCaptureProblem

/** A capture input plugin. A concrete instance may bind itself to a single capture run. */
public interface CaptureEncoder {
    /**
     * Attaches idle processing state to one capture session. Allocate physical resources during input preparation.
     * If creation throws, settle any state you created. The plugin schedules its own work.
     *
     * @param isAdmissionOpen live, read-only check of ordinary session admission, including before capture starts.
     */
    public fun createSession(isAdmissionOpen: () -> Boolean): EncoderSession
}

/**
 * Owns a plugin's prepared input layout and processing resources for one capture session.
 * Calls may arrive on different threads.
 */
public interface EncoderSession {
    /**
     * Receives capture input changes on the control lane, outside engine locks. A revision's live status can
     * change before its next notification arrives. Check it when reserving work and return promptly.
     */
    public fun onCaptureInputChanged(change: CaptureInputChange): Unit = Unit

    /**
     * Starts one input preparation and returns promptly. Report its result once, inline or later. The engine waits
     * for the invocation to return normally before acting on an inline result.
     *
     * Report readiness only after any incompatible old resources have physically settled and the requested layout
     * is ready to lend. Compatible resources can be reused. If replacement fails, retain and settle any remaining
     * old resources. A preparation that returns after cutoff still belongs to this session for retirement.
     *
     * @param layout required tightly packed RGBA input layout.
     * @param events completion and other signals scoped to this exact preparation and its prepared input layout.
     */
    public fun prepare(layout: Rgba8888Layout, events: EncoderInputEvents)

    /**
     * Borrows input from the prepared layout and returns promptly. The engine decides to call this while admission is
     * open, after [prepare] returns normally and [EncoderInputEvents.prepared] reports success; admission can close
     * before the call enters.
     *
     * @return an exclusive loan, temporary unavailability, or a borrowing failure.
     */
    public fun tryBorrow(): EncoderInputResult

    /**
     * Fences new work and returns promptly without waiting for outstanding loans or work to settle. An operation
     * that already entered can finish. After settling a displaced layout, recheck cutoff before entering successor
     * setup. During session shutdown the engine requires a normal return before dispatching [requestClose].
     *
     * The default does nothing and is for synchronous encoders driven entirely by engine calls. Override this
     * method if work can enter independently, including codec work, later preparation setup, or queued output
     * callbacks.
     */
    public fun requestCutoff(): Unit = Unit

    /**
     * Requests physical release, including for a session whose capture never started. In normal shutdown the engine
     * dispatches this off Control after [requestCutoff] returns normally, pending preparation settles, and any
     * engine-held loan returns. If engine session creation fails after this encoder session was created, the engine
     * may request close directly.
     *
     * Return promptly. Keep ownership of displaced layouts and transferred work until their physical settlement.
     */
    public fun requestClose()
}

/** A capture input notification for an attached [EncoderSession]. */
public sealed interface CaptureInputChange {
    /** The exact applied [revision], subject to its live [CaptureRevision.status]. */
    public class Active(public val revision: CaptureRevision) : CaptureInputChange

    /**
     * Capture input is paused. This event can repeat without an intervening [Active] event.
     *
     * @property imageContinuityLost An adopted image-setting change or a source or target invalidation broke
     * continuity of capture output. Pixels and dimensions may still match. A false value alone grants no replay authority.
     * @property frameRateChanged The rate changed between consecutive requests adopted on the control lane. The
     * adopted request may never become active.
     */
    public class Paused(
        public val imageContinuityLost: Boolean,
        public val frameRateChanged: Boolean,
    ) : CaptureInputChange
}

/** Reports completion, availability or failure for one exact preparation and its input layout. Signals can arrive on any thread. */
public interface EncoderInputEvents {
    /** Reports the preparation outcome exactly once, inline or later. A null [failure] reports readiness. */
    public fun prepared(failure: EncoderInputFailure? = null)

    /** Signals that the prepared layout can accept input again. The engine can coalesce multiple signals. */
    public fun inputAvailable()

    /** Offers `InternalFailure` for this preparation or layout. The engine checks its current scope before acting. */
    public fun failed(cause: Exception)
}

/** Applied capture information and currentness evidence for one capture revision. */
public class CaptureRevision internal constructor(
    public val outputInfo: CaptureOutputInfo,
    private val readStatus: () -> Status,
    private val failure: (ScreenCaptureProblem, Throwable?) -> Unit,
    private val diagnostic: (String, String, String, Throwable?) -> Unit,
) {
    public enum class Status { Active, Obsolete, Closed }

    /**
     * Samples whether this revision is current. Only an `Active` sample authorizes reserving new work for it; the
     * status can change immediately afterward.
     */
    public val status: Status get() = readStatus()

    /**
     * Offers a session failure through terminal arbitration. Use [EncoderInputEvents.failed] for a failure scoped
     * to a preparation or its layout.
     */
    public fun reportFailure(problem: ScreenCaptureProblem, cause: Throwable?): Unit = failure(problem, cause)

    /** Offers best-effort diagnostic context for the session. */
    public fun reportDiagnostic(source: String, eventName: String, message: String, cause: Throwable?): Unit = diagnostic(source, eventName, message, cause)
}
