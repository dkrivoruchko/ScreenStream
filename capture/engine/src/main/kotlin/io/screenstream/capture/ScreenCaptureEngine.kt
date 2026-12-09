package io.screenstream.capture

import android.content.Context
import android.media.projection.MediaProjection
import androidx.annotation.CheckResult
import io.screenstream.capture.encoder.CaptureEncoder
import io.screenstream.capture.encoder.EncoderSession
import io.screenstream.capture.internal.metrics.BuiltInCaptureMetricsSource
import io.screenstream.capture.internal.metrics.SessionMetricsSourceSelection
import io.screenstream.capture.internal.runtime.AndroidCaptureRuntime
import io.screenstream.capture.internal.session.SessionCoordinator
import io.screenstream.capture.internal.session.lifecycle.SessionLifecycle

/**
 * Entry point for creating screen-capture sessions.
 *
 * Each session uses a caller-provided [MediaProjection] to produce best-effort SDR RGBA in buffers lent by a
 * [CaptureEncoder]. The host obtains projection authority, meets the permission and foreground-service
 * requirements, protects copied frame data, and stops the session when capture is no longer needed.
 * The engine declares and starts no application component.
 */
public object ScreenCaptureEngine {
    /**
     * Creates a fresh, initially idle capture session with an independent [EncoderSession].
     *
     * A successful return transfers ownership of [mediaProjection] to the new session. If construction
     * throws, the host still owns it. Call [ScreenCaptureSession.stop] for every returned session, including
     * one that never starts.
     *
     * When [captureMetricsSource] is null, the engine uses [context]'s application context to observe the default
     * display. A supplied source is retained by identity. The engine then leaves [context] unused.
     * Subscription and close may run on an engine worker.
     *
     * A throwable from [CaptureEncoder.createSession] propagates unchanged.
     *
     * @param context application-context source for the default display metrics.
     * @param mediaProjection already-authorized projection transferred to this session on success.
     * @param encoder plugin providing the session's RGBA input.
     * @param captureMetricsSource exact custom metrics source, or `null` to observe the default display.
     * @throws IllegalArgumentException if the default metrics path cannot obtain an application context or display service.
     */
    @CheckResult
    public fun createSession(
        context: Context,
        mediaProjection: MediaProjection,
        encoder: CaptureEncoder,
        captureMetricsSource: CaptureMetricsSource? = null,
    ): ScreenCaptureSession {
        val metricsSourceSelection = if (captureMetricsSource != null) {
            SessionMetricsSourceSelection.Explicit(captureMetricsSource)
        } else {
            SessionMetricsSourceSelection.DefaultDisplay(
                BuiltInCaptureMetricsSource.forDefaultDisplay(context, AndroidCaptureRuntime.workerDispatcher),
            )
        }
        val sessionGate = Any()
        val lifecycle = SessionLifecycle()
        var attachedEncoderSession: EncoderSession? = null
        try {
            val encoderSession = encoder.createSession { synchronized(sessionGate) { lifecycle.isOrdinaryAdmissionOpen } }
            attachedEncoderSession = encoderSession
            val coordinator = SessionCoordinator(metricsSourceSelection, encoderSession, sessionGate = sessionGate, lifecycle = lifecycle)
            val session = ScreenCaptureSession.create(coordinator)
            coordinator.adoptProjection(mediaProjection)
            return session
        } catch (failure: Throwable) {
            // The plugin may retain the admission check even if its factory throws.
            synchronized(sessionGate) { lifecycle.offerTerminal(SessionLifecycle.TerminalDecision.Requested) }
            try {
                attachedEncoderSession?.requestClose()
            } catch (closeFailure: Exception) {
                if (closeFailure !== failure) failure.addSuppressed(closeFailure)
            } catch (closeFailure: Throwable) {
                if (closeFailure !== failure) closeFailure.addSuppressed(failure)
                throw closeFailure
            }
            throw failure
        }
    }
}
