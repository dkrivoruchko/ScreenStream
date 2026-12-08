package io.screenstream.capture

import android.content.Context
import android.view.Display
import androidx.annotation.IntRange
import io.screenstream.capture.internal.metrics.BuiltInCaptureMetricsSource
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
 * concurrently, or on arbitrary source-owned threads. Return the handle promptly, report the current value, and
 * report later changes asynchronously. Callbacks have no deadline. [subscribe] and [AutoCloseable.close] may run
 * on an engine worker thread.
 *
 * The session retains the source by identity and subscribes at most once. Positive metrics can make the attachment
 * ready only after the exact non-null handle has been returned and adopted. After completion, failure, or retirement,
 * the session fences callbacks and attempts to close the handle at most once, even if it arrives after retirement.
 * A close [Exception] may fail the session while it still accepts failures. Resource release needs separate evidence.
 *
 * Projection consent determines the captured content. Keep the source's Activity, window, display, and lifecycle
 * choices consistent with that consent.
 */
public fun interface CaptureMetricsSource {
    /**
     * Starts one independent observation.
     *
     * A thrown [Exception] may fail the session with [ScreenCaptureProblem.InternalFailure] while it still accepts
     * failures. Other throwables propagate normally. If this call throws before returning a handle, the source
     * remains responsible for the resources it allocated.
     *
     * @param observer receiver that must tolerate inline, reentrant, concurrent, and arbitrary-thread calls.
     * @return the non-null handle for closing this exact observation.
     */
    public fun subscribe(observer: Observer): AutoCloseable

    /** Receives latest-value lifecycle callbacks from one metrics subscription. */
    public interface Observer {
        /**
         * Replaces the latest metrics observation.
         *
         * @param metrics positive capture metrics, or `null` when geometry is currently unavailable.
         */
        public fun onMetricsChanged(metrics: CaptureMetrics?)

        /**
         * Reports normal completion and freezes the current availability for this subscription.
         *
         * Once the handle is adopted, positive frozen metrics remain usable while close is pending. A close
         * failure can make the attachment unready.
         * Unavailable metrics stay unavailable and can fail startup with [ScreenCaptureProblem.CaptureUnavailable]
         * before the first [ScreenCaptureState.Active], even while close is pending.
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
         * The source retains [context]'s application context and always reads the supplied [display] object. The
         * application's [android.hardware.display.DisplayManager] must report a valid same-ID association. Losing
         * that association reports `null`. A later valid association can restore metrics.
         *
         * Each subscription registers independently. If you call [subscribe] directly, handle thrown setup exceptions
         * and [Observer.onFailure], which can run before [subscribe] returns. Close the returned handle when done.
         * Close fences new observer calls synchronously and performs or waits for the single display-listener unregister
         * attempt. Close can throw a recorded cleanup failure. Repeated or concurrent calls do not retry cleanup.
         * An entered observer or in-flight window-context cleanup can outlive close.
         *
         * @param context context whose application context supplies display services.
         * @param display exact display object used as the metrics read target.
         * @return a reusable source whose subscriptions observe that fixed target.
         * @throws IllegalArgumentException if an application context or display service is unavailable, or if
         *     [display] is provably invalid or unassociated with that display service.
         */
        public fun fromDisplay(context: Context, display: Display): CaptureMetricsSource {
            return BuiltInCaptureMetricsSource.forFixedDisplay(context, display, AndroidCaptureRuntime.workerDispatcher)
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
