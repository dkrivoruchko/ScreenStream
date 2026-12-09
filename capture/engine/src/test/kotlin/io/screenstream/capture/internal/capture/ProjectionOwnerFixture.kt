package io.screenstream.capture.internal.capture

import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Handler
import android.view.Surface
import io.mockk.mockk
import kotlin.test.assertSame

internal data class ProjectionResizeCallback(val token: ProjectionOwner.Token, val widthPx: Int, val heightPx: Int)

internal fun projectionOwner(
    projection: MediaProjection,
    platform: ProjectionPlatform,
    callbackSink: RecordingProjectionCallbacks = RecordingProjectionCallbacks(),
    callbackBoundary: ProjectionCallbackFailures = ProjectionCallbackFailures(),
    stopCompletion: ProjectionStopCompletion = ProjectionStopCompletion(),
    callbackHandler: Handler = mockk(),
): ProjectionOwner = ProjectionOwner(
    projection = projection,
    projectionCallbackHandler = callbackHandler,
    callbackSink = callbackSink,
    callbackBoundary = callbackBoundary,
    platform = platform,
    stopCompletion = stopCompletion,
)

internal class RecordingProjectionCallbacks : ProjectionOwner.CallbackSink {
    val stopped = mutableListOf<ProjectionOwner.Token>()
    val resizes = mutableListOf<ProjectionResizeCallback>()
    val visibilityChanges = mutableListOf<Pair<ProjectionOwner.Token, Boolean>>()
    var resizeFailure: Exception? = null

    override fun onProjectionStopped(token: ProjectionOwner.Token) {
        stopped += token
    }

    override fun onCapturedContentResize(token: ProjectionOwner.Token, widthPx: Int, heightPx: Int) {
        resizeFailure?.let { throw it }
        resizes += ProjectionResizeCallback(token, widthPx, heightPx)
    }

    override fun onCapturedContentVisibilityChanged(token: ProjectionOwner.Token, isVisible: Boolean) {
        visibilityChanges += token to isVisible
    }
}

internal class ProjectionCallbackFailures : CaptureCallbackBoundary {
    val failures = mutableListOf<Pair<CaptureCallbackIdentity, Exception>>()

    override fun onCallbackException(identity: CaptureCallbackIdentity, failure: Exception) {
        failures += identity to failure
    }
}

internal class RecordingProjectionPlatform : ProjectionPlatform {
    val registeredCallbacks = mutableListOf<MediaProjection.Callback>()
    val creationConfigurations = mutableListOf<DisplayConfiguration>()
    val resizeConfigurations = mutableListOf<DisplayConfiguration>()
    val surfaceChanges = mutableListOf<Pair<VirtualDisplay, Surface?>>()
    val releaseAttempts = mutableListOf<VirtualDisplay>()
    val stopAttempts = mutableListOf<MediaProjection>()
    val unregisterAttempts = mutableListOf<Pair<MediaProjection, MediaProjection.Callback>>()
    var creationResult: VirtualDisplay? = null
    var creationFailure: Throwable? = null
    var registrationFailure: Exception? = null
    var resizeFailure: Exception? = null
    var attachFailure: Throwable? = null
    var detachFailure: Exception? = null
    var releaseFailure: Exception? = null
    var unregisterFailure: Exception? = null
    var stopFailure: Throwable? = null
    var onUnregister: (() -> Unit)? = null

    override fun registerCallback(projection: MediaProjection, callback: MediaProjection.Callback, handler: Handler) {
        registeredCallbacks += callback
        registrationFailure?.let { throw it }
    }

    override fun createVirtualDisplay(
        projection: MediaProjection,
        widthPx: Int,
        heightPx: Int,
        densityDpi: Int,
    ): VirtualDisplay? {
        creationConfigurations += DisplayConfiguration(widthPx, heightPx, densityDpi)
        creationFailure?.let { throw it }
        return creationResult
    }

    override fun resize(display: VirtualDisplay, widthPx: Int, heightPx: Int, densityDpi: Int) {
        assertSame(creationResult, display)
        resizeConfigurations += DisplayConfiguration(widthPx, heightPx, densityDpi)
        resizeFailure?.let { throw it }
    }

    override fun setSurface(display: VirtualDisplay, surface: Surface?) {
        surfaceChanges += display to surface
        val failure = if (surface == null) detachFailure else attachFailure
        failure?.let { throw it }
    }

    override fun release(display: VirtualDisplay) {
        releaseAttempts += display
        releaseFailure?.let { throw it }
    }

    override fun unregisterCallback(projection: MediaProjection, callback: MediaProjection.Callback) {
        unregisterAttempts += projection to callback
        onUnregister?.invoke()
        unregisterFailure?.let { throw it }
    }

    override fun stop(projection: MediaProjection) {
        stopAttempts += projection
        stopFailure?.let { throw it }
    }
}
