package io.screenstream.capture

import android.content.Context
import android.view.Display
import androidx.annotation.IntRange
import io.screenstream.capture.internal.metrics.DisplayMetricsSource
import io.screenstream.capture.internal.runtime.AndroidCaptureRuntime
import java.lang.AutoCloseable
import kotlin.Any
import kotlin.Boolean
import kotlin.Exception
import kotlin.IllegalArgumentException
import kotlin.Int
import kotlin.String
import kotlin.Throwable
import kotlin.require

/**
 * Supplies the dimensions and density used to configure capture geometry.
 *
 * Each [subscribe] call starts an independent observation. The source may invoke the observer inline, reentrantly,
 * concurrently, or on arbitrary source-owned threads. The session applies calls in the order it admits them and may
 * coalesce intermediate values; serialize calls if their order matters. Return the handle promptly, report the
 * current value, and report later changes asynchronously. Callbacks have no deadline. [subscribe] and
 * [AutoCloseable.close] may run on an engine worker thread.
 *
 * The session retains the source by identity and subscribes at most once. Positive metrics can make the attachment
 * ready only after the exact non-null handle has been returned and adopted. After completion, failure, or retirement,
 * the session fences callbacks and attempts to close the handle at most once, even if it arrives after retirement.
 * A close [Exception] recorded before retirement can fail the session with [ScreenCaptureProblem.InternalFailure]
 * while failure is still admissible. If unavailable completion could still fail startup, the close failure can do so
 * only when the session observes it first. Resource release needs separate evidence.
 *
 * Projection consent determines the captured content. Keep the source's Activity, window, display, and lifecycle
 * choices consistent with that consent.
 */
public fun interface CaptureMetricsSource {
    /**
     * Starts one independent observation.
     *
     * A thrown [Exception] may fail the session with [ScreenCaptureProblem.InternalFailure] while it still accepts
     * failures. A non-[Exception] throwable from this call or from close on an engine worker stops the session's
     * metrics processing, and the failure reaches that thread's uncaught-exception handler. If this call throws
     * before returning a handle, the source remains responsible for the resources it allocated.
     *
     * @param observer receiver that must tolerate inline, reentrant, concurrent, and arbitrary-thread calls.
     * @return the non-null handle for closing this exact observation.
     */
    public fun subscribe(observer: Observer): AutoCloseable

    /** Receives latest-value lifecycle callbacks from one metrics subscription. */
    public interface Observer {
        /**
         * Replaces the latest metrics observation. If the session adopts unavailable metrics before
         * reserving its first [ScreenCaptureState.Active], it waits for usable metrics within the original
         * startup window. An outage alone does not fail startup.
         *
         * @param metrics positive capture metrics, or `null` when geometry is currently unavailable.
         */
        public fun onMetricsChanged(metrics: CaptureMetrics?)

        /**
         * Reports normal completion and freezes the current availability for this subscription.
         *
         * Once the handle is adopted, positive frozen metrics remain usable while close is pending. A close
         * failure can make the attachment unready.
         * Unavailable metrics stay unavailable. Once the handle is adopted, they can fail startup with
         * [ScreenCaptureProblem.CaptureUnavailable] before the session reserves its first [ScreenCaptureState.Active]
         * publication, even while close is pending.
         */
        public fun onComplete()

        /**
         * Reports terminal source failure.
         *
         * The session treats [cause] as diagnostic data regardless of its runtime type. While the session still
         * accepts failures, it may fail with [ScreenCaptureProblem.InternalFailure].
         *
         * @param cause exact throwable supplied as best-effort diagnostic context.
         */
        public fun onFailure(cause: Throwable)
    }

    public companion object {
        /**
         * Creates an immutable reusable source fixed to the exact supplied display object.
         *
         * The source retains [context]'s application context and samples through the supplied [display] object: on
         * API levels 24 through 30 its real size, and on API level 31 and later the maximum window bounds of a window
         * context for that display. Those bounds cover the display area available to application windows, including
         * insets; they can be smaller than the logical display and do not follow the host Activity's window. The
         * application's [android.hardware.display.DisplayManager] must report a valid same-ID association. Losing
         * that association reports `null`. A later valid association can restore metrics.
         *
         * Each subscription registers independently. If you call [subscribe] directly, handle thrown setup exceptions
         * and [Observer.onFailure], which can run before [subscribe] returns. Return normally from observer
         * callbacks. An [Exception] from [Observer.onMetricsChanged] ends observation and can reach the same
         * observer's [Observer.onFailure] unless close prevents the call.
         *
         * If submitting a refresh throws a non-[Exception], the throwable escapes unchanged and observation
         * stops without automatic cleanup. If this happens on the first submission, the listener remains
         * registered and [subscribe] returns no handle.
         *
         * Close the returned handle when done. Close stops admitting observer calls without waiting for them.
         * A call admitted earlier can start after close returns. Close performs or waits for the single attempt
         * to remove the display listener unless a non-[Exception] escapes the preceding window callback removal.
         * Repeated or concurrent closes share the recorded outcome, rethrowing any cleanup failure without retrying.
         *
         * On API level 31 and later, a worker can finish removing a window callback after close returns.
         * A late [Exception] goes unreported. A non-[Exception] escapes on that worker. Neither changes the
         * recorded close outcome.
         *
         * @param context context whose application context supplies display services.
         * @param display exact display object used as the metrics sampling target.
         * @return a reusable source whose subscriptions observe that fixed target.
         * @throws IllegalArgumentException if an application context or display service is unavailable, or if
         *     [display] is provably invalid or unassociated with that display service.
         */
        public fun fromDisplay(context: Context, display: Display): CaptureMetricsSource {
            return DisplayMetricsSource.forFixedDisplay(context, display, AndroidCaptureRuntime.workerDispatcher)
        }
    }
}

/**
 * Immutable positive capture dimensions and density reported by a [CaptureMetricsSource].
 *
 * On API levels 24 through 33, these dimensions and density are authoritative capture geometry. On API level 34 and
 * later, width and height are provisional until the session adopts the first valid projection resize. Each adopted
 * projection resize determines width and height. Source dimensions do not override them. Source density and
 * availability remain necessary. The session cannot become [ScreenCaptureState.Active] before that first adoption.
 * Instances use structural equality and hashing.
 *
 * @property widthPx positive source width in pixels.
 * @property heightPx positive source height in pixels.
 * @property densityDpi positive logical density in dots per inch.
 * @throws IllegalArgumentException if any property is not positive.
 */
public class CaptureMetrics(
    @param:IntRange(from = 1) @get:IntRange(from = 1) public val widthPx: Int,
    @param:IntRange(from = 1) @get:IntRange(from = 1) public val heightPx: Int,
    @param:IntRange(from = 1) @get:IntRange(from = 1) public val densityDpi: Int,
) {
    init {
        require(widthPx > 0) { "widthPx must be positive" }
        require(heightPx > 0) { "heightPx must be positive" }
        require(densityDpi > 0) { "densityDpi must be positive" }
    }

    public override fun equals(other: Any?): Boolean {
        return this === other || (other is CaptureMetrics) && (widthPx == other.widthPx) && (heightPx == other.heightPx) && (densityDpi == other.densityDpi)
    }

    public override fun hashCode(): Int {
        var result: Int = widthPx.hashCode()
        result = (31 * result) + heightPx.hashCode()
        result = (31 * result) + densityDpi.hashCode()
        return result
    }

    public override fun toString(): String =
        "CaptureMetrics(widthPx=$widthPx, heightPx=$heightPx, densityDpi=$densityDpi)"
}
