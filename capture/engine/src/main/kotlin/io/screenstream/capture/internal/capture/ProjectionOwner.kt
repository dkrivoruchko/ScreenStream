package io.screenstream.capture.internal.capture

import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Handler
import android.view.Surface
import io.screenstream.capture.ScreenCaptureProblem

/**
 * Capture registers the projection callback before creating the sole virtual display without a Surface, then adopts
 * the returned display before offering it the initial Target Surface. Reconfiguration reuses that display at the
 * selected target's extent and density. A returned resize confirms the request only. Producer allocation and
 * compositor convergence are unobserved. Captured-content geometry arrives independently.
 *
 * Platform operations run on Capture. Projection callbacks run on the supplied process-owned Handler and pass the
 * callback fence before forwarding this owner’s token. An invocation already admitted may finish after fencing.
 * Queued notifications may enter after unregister.
 *
 * Retirement attempts projection stop at most once and offers its outcome to [stopCompletion], which keeps any
 * earlier result, before attempting callback unregister. An initial attachment that throws or does not return
 * requires display release before its Target is released. An entered replacement that throws leaves attachment
 * ambiguous, so Capture retains both targets until there is proof to release them. [CaptureOwner] serializes
 * physical retirement and reuses the returned aggregate outcome. Repeated calls to the individual retirement methods
 * report the evidence available at that call. Already-attempted platform operations are not retried.
 */
internal class ProjectionOwner(
    private val projection: MediaProjection,
    private val projectionCallbackHandler: Handler,
    private val callbackSink: CallbackSink,
    private val callbackBoundary: CaptureCallbackBoundary,
    private val platform: ProjectionPlatform = AndroidProjectionPlatform,
    private val stopCompletion: ProjectionStopCompletion,
) {
    internal class Token

    internal interface CallbackSink {
        fun onProjectionStopped(token: Token)

        fun onCapturedContentResize(token: Token, widthPx: Int, heightPx: Int)

        fun onCapturedContentVisibilityChanged(token: Token, isVisible: Boolean)
    }

    internal sealed interface ProjectionOperationResult {
        data object Success : ProjectionOperationResult
        class Failure(internal val problem: ScreenCaptureProblem, internal val cause: Throwable) : ProjectionOperationResult
    }

    internal sealed interface VirtualDisplayCreationResult {
        data object Created : VirtualDisplayCreationResult
        data object ReturnedNull : VirtualDisplayCreationResult
        class Failed(internal val problem: ScreenCaptureProblem, internal val cause: Throwable) : VirtualDisplayCreationResult
    }

    /**
     * Local retirement evidence for the exact Surface after a normally returned detach, established absence of an
     * attachment, or normally returned display release. Producer drain requires independent evidence.
     */
    internal class VirtualDisplayDetachProof(private val surface: Surface?) {
        internal fun matches(expectedSurface: Surface?): Boolean = surface === expectedSurface
    }

    private class VirtualDisplayDetachOutcome(val proof: VirtualDisplayDetachProof?, val failure: Throwable?)

    /**
     * Local Target-retirement evidence issued by the matching projection owner after a normally returned display
     * release or established absence. Server-side destruction and producer drain require independent evidence.
     */
    internal class VirtualDisplayReleaseProof(private val projectionToken: Token) {
        internal fun matches(expectedProjectionToken: Token): Boolean = projectionToken === expectedProjectionToken
    }

    /**
     * Records a normally returned replacement request for the exact old and new Surfaces. It permits local selection
     * of the new consumer and, with the old listener-removal receipt, retirement of the old Target. Compositor
     * attachment and producer drain require independent evidence.
     */
    internal class SurfaceReplacementProof(private val oldSurface: Surface, private val newSurface: Surface) {
        internal fun matchesOldSurface(expectedSurface: Surface?): Boolean = oldSurface === expectedSurface
        internal fun matchesNewSurface(expectedSurface: Surface?): Boolean = newSurface === expectedSurface
    }

    internal class SurfaceReplacementOutcome(internal val proof: SurfaceReplacementProof?, internal val failure: Throwable?)

    internal class VirtualDisplayRetirementOutcome(
        internal val detachProof: VirtualDisplayDetachProof?,
        internal val releaseProof: VirtualDisplayReleaseProof?,
        internal val cleanupFailure: Throwable?,
        internal val residue: Throwable?,
    )

    internal class ProjectionRetirementOutcome(internal val cleanupFailure: Throwable?, internal val residue: Throwable?)

    private enum class CallbackRegistrationState { NotAttempted, NeedsUnregister, UnregisterAttempted, Unregistered, }

    private enum class VirtualDisplayState { NotAttempted, CreationAttempted, CompletedWithoutHandle, Owned, ReleaseAttempted, Released, }

    private fun VirtualDisplayState.creationWasNeverAttempted(): Boolean = this == VirtualDisplayState.NotAttempted

    /**
     * [lastSetSurface] retains the old Surface during replacement or detach. An initial attachment attempt
     * retains the Surface it passed and any ordinary exception it threw.
     */
    private sealed interface SurfaceChangeState {
        data object Eligible : SurfaceChangeState
        class InitialAttachAttempt(val surface: Surface, val failure: Throwable?) : SurfaceChangeState
        data object Entered : SurfaceChangeState
        class Ambiguous(val expectedSurface: Surface?, val failure: Throwable) : SurfaceChangeState
    }

    private enum class ProjectionStopState { Eligible, Attempted, StopReturned, }

    internal val token: Token = Token()
    private val callbackIdentity = CaptureCallbackIdentity.Projection(token)

    @Volatile
    private var callbacksAllowed = true

    private var callbackRegistrationState = CallbackRegistrationState.NotAttempted
    private var virtualDisplayState = VirtualDisplayState.NotAttempted
    private var virtualDisplay: VirtualDisplay? = null

    // Last normally returned display configuration, not measured producer-buffer dimensions.
    private var configuredWidthPx = 0
    private var configuredHeightPx = 0
    private var configuredDensityDpi = 0
    private var lastSetSurface: Surface? = null
    private var surfaceChangeState: SurfaceChangeState = SurfaceChangeState.Eligible
    private var projectionStopState = ProjectionStopState.Eligible
    private var displayReleaseFailure: Throwable? = null
    private var callbackUnregisterFailure: Throwable? = null
    private var projectionStopFailure: Throwable? = null
    private val callback = object : MediaProjection.Callback() {
        override fun onStop() {
            runCaptureCallback(callbackBoundary, callbackIdentity) {
                if (!callbacksAllowed) return@runCaptureCallback
                callbackSink.onProjectionStopped(token)
            }
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            runCaptureCallback(callbackBoundary, callbackIdentity) {
                if (!callbacksAllowed) return@runCaptureCallback
                callbackSink.onCapturedContentResize(token, width, height)
            }
        }

        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            runCaptureCallback(callbackBoundary, callbackIdentity) {
                if (!callbacksAllowed) return@runCaptureCallback
                callbackSink.onCapturedContentVisibilityChanged(token, isVisible)
            }
        }
    }

    internal fun registerCallback(): ProjectionOperationResult {
        check(callbackRegistrationState == CallbackRegistrationState.NotAttempted)
        return try {
            callbackRegistrationState = CallbackRegistrationState.NeedsUnregister
            platform.registerCallback(projection, callback, projectionCallbackHandler)
            ProjectionOperationResult.Success
        } catch (failure: Exception) {
            ProjectionOperationResult.Failure(ScreenCaptureProblem.InternalFailure, failure)
        }
    }

    internal fun createVirtualDisplay(widthPx: Int, heightPx: Int, densityDpi: Int): VirtualDisplayCreationResult {
        check(virtualDisplayState == VirtualDisplayState.NotAttempted)
        return try {
            virtualDisplayState = VirtualDisplayState.CreationAttempted
            val createdDisplay = platform.createVirtualDisplay(
                projection = projection,
                widthPx = widthPx,
                heightPx = heightPx,
                densityDpi = densityDpi,
            )
            if (createdDisplay == null) {
                virtualDisplayState = VirtualDisplayState.CompletedWithoutHandle
                VirtualDisplayCreationResult.ReturnedNull
            } else {
                virtualDisplay = createdDisplay
                virtualDisplayState = VirtualDisplayState.Owned
                configuredWidthPx = widthPx
                configuredHeightPx = heightPx
                configuredDensityDpi = densityDpi
                VirtualDisplayCreationResult.Created
            }
        } catch (failure: SecurityException) {
            virtualDisplayState = VirtualDisplayState.CompletedWithoutHandle
            VirtualDisplayCreationResult.Failed(problem = ScreenCaptureProblem.CaptureUnavailable, cause = failure)
        } catch (failure: Exception) {
            virtualDisplayState = VirtualDisplayState.CompletedWithoutHandle
            VirtualDisplayCreationResult.Failed(problem = ScreenCaptureProblem.InternalFailure, cause = failure)
        }
    }

    internal fun attachInitialSurface(surface: Surface): ProjectionOperationResult {
        check(virtualDisplayState == VirtualDisplayState.Owned)
        check((lastSetSurface == null) && (surfaceChangeState === SurfaceChangeState.Eligible))
        val display = checkNotNull(virtualDisplay)
        return try {
            surfaceChangeState = SurfaceChangeState.InitialAttachAttempt(surface, failure = null)
            platform.setSurface(display, surface)
            lastSetSurface = surface
            surfaceChangeState = SurfaceChangeState.Eligible
            ProjectionOperationResult.Success
        } catch (failure: Exception) {
            surfaceChangeState = SurfaceChangeState.InitialAttachAttempt(surface, failure)
            ProjectionOperationResult.Failure(ScreenCaptureProblem.InternalFailure, failure)
        }
    }

    internal fun resizeDisplayIfNeeded(widthPx: Int, heightPx: Int, densityDpi: Int): ProjectionOperationResult {
        val display = virtualDisplay
            ?: return ProjectionOperationResult.Failure(
                problem = ScreenCaptureProblem.CaptureUnavailable,
                cause = CapturePhysicalException("VirtualDisplay is unavailable"),
            )
        if ((configuredWidthPx == widthPx) && (configuredHeightPx == heightPx) && (configuredDensityDpi == densityDpi)) {
            return ProjectionOperationResult.Success
        }
        return try {
            platform.resize(display, widthPx, heightPx, densityDpi)
            configuredWidthPx = widthPx
            configuredHeightPx = heightPx
            configuredDensityDpi = densityDpi
            ProjectionOperationResult.Success
        } catch (failure: Exception) {
            ProjectionOperationResult.Failure(problem = ScreenCaptureProblem.InternalFailure, cause = failure)
        }
    }

    internal fun replaceSurface(expectedOldSurface: Surface, newSurface: Surface): SurfaceReplacementOutcome {
        val display = virtualDisplay ?: return SurfaceReplacementOutcome(
            proof = null,
            failure = CapturePhysicalException("VirtualDisplay is unavailable"),
        )
        if ((lastSetSurface !== expectedOldSurface) || (surfaceChangeState !is SurfaceChangeState.Eligible)) {
            return SurfaceReplacementOutcome(
                proof = null,
                failure = CapturePhysicalException("VirtualDisplay replacement does not name the current Surface"),
            )
        }
        if (newSurface === expectedOldSurface) {
            return SurfaceReplacementOutcome(
                proof = null,
                failure = CapturePhysicalException("VirtualDisplay replacement requires a different Surface"),
            )
        }
        val proof = SurfaceReplacementProof(expectedOldSurface, newSurface)
        return try {
            surfaceChangeState = SurfaceChangeState.Entered
            platform.setSurface(display, newSurface)
            lastSetSurface = newSurface
            surfaceChangeState = SurfaceChangeState.Eligible
            SurfaceReplacementOutcome(proof = proof, failure = null)
        } catch (failure: Exception) {
            surfaceChangeState = SurfaceChangeState.Ambiguous(expectedOldSurface, failure)
            SurfaceReplacementOutcome(proof = null, failure = failure)
        }
    }

    private fun detachSurface(expectedSurface: Surface?): VirtualDisplayDetachOutcome {
        when (val state = surfaceChangeState) {
            SurfaceChangeState.Eligible -> Unit

            is SurfaceChangeState.InitialAttachAttempt -> {
                val failure = when {
                    state.surface !== expectedSurface -> CapturePhysicalException("VirtualDisplay initial attachment belongs to a different Surface")
                    state.failure == null -> CapturePhysicalException("VirtualDisplay initial attachment has not returned")
                    else -> null
                }
                return VirtualDisplayDetachOutcome(proof = null, failure = failure)
            }

            SurfaceChangeState.Entered -> {
                val failure = CapturePhysicalException("VirtualDisplay detach has not returned")
                return VirtualDisplayDetachOutcome(proof = null, failure = failure)
            }

            is SurfaceChangeState.Ambiguous -> {
                val failure = if (state.expectedSurface === expectedSurface) {
                    state.failure
                } else {
                    CapturePhysicalException("VirtualDisplay detach belongs to a different Surface")
                }
                return VirtualDisplayDetachOutcome(proof = null, failure = failure)
            }
        }
        val display =
            virtualDisplay ?: return if (virtualDisplayState.creationWasNeverAttempted() || (virtualDisplayState == VirtualDisplayState.Released)) {
                VirtualDisplayDetachOutcome(proof = VirtualDisplayDetachProof(expectedSurface), failure = null)
            } else {
                val failure = displayReleaseFailure ?: CapturePhysicalException("VirtualDisplay ownership is ambiguous")
                VirtualDisplayDetachOutcome(proof = null, failure = failure)
            }
        if (lastSetSurface == null) {
            return VirtualDisplayDetachOutcome(proof = VirtualDisplayDetachProof(expectedSurface), failure = null)
        }
        if (lastSetSurface !== expectedSurface) {
            val failure = CapturePhysicalException("VirtualDisplay is attached to a different Surface")
            return VirtualDisplayDetachOutcome(proof = null, failure = failure)
        }
        val proof = VirtualDisplayDetachProof(expectedSurface)
        surfaceChangeState = SurfaceChangeState.Entered
        try {
            platform.setSurface(display = display, surface = null)
        } catch (failure: Exception) {
            surfaceChangeState = SurfaceChangeState.Ambiguous(expectedSurface, failure)
            return VirtualDisplayDetachOutcome(proof = null, failure = failure)
        }
        lastSetSurface = null
        surfaceChangeState = SurfaceChangeState.Eligible
        return VirtualDisplayDetachOutcome(proof = proof, failure = null)
    }

    internal fun fenceCallbacks() {
        callbacksAllowed = false
    }

    internal val hasVirtualDisplay: Boolean
        get() = virtualDisplay != null

    internal val mayHaveAttachedSurface: Boolean
        get() = (lastSetSurface != null) || (surfaceChangeState !== SurfaceChangeState.Eligible)

    /**
     * When creation completed without returning a handle, retirement issues no detach or release evidence and reports
     * no cleanup failure or residue. An ambiguous initial attachment skips detachment without reporting its returned
     * failure again, and requires a normally returned release before Target retirement. Otherwise a returned
     * detachment failure still permits a display release attempt. A normal release return establishes both release
     * and detachment evidence while preserving any earlier detach failure.
     */
    internal fun retireDisplay(expectedSurface: Surface?): VirtualDisplayRetirementOutcome {
        if (virtualDisplayState == VirtualDisplayState.CompletedWithoutHandle) {
            // Creation completed without returning a display handle. Any server allocation is outside Capture's retirement authority.
            return VirtualDisplayRetirementOutcome(detachProof = null, releaseProof = null, cleanupFailure = null, residue = null)
        }
        val detachOutcome = detachSurface(expectedSurface)
        var cleanupFailure = detachOutcome.failure
        val display = virtualDisplay
        if (display == null) {
            val displayKnownAbsent = virtualDisplayState.creationWasNeverAttempted() || (virtualDisplayState == VirtualDisplayState.Released)
            val residue = if (displayKnownAbsent) null else {
                cleanupFailure ?: CapturePhysicalException("VirtualDisplay root cannot be retired")
            }
            return VirtualDisplayRetirementOutcome(
                detachProof = detachOutcome.proof,
                releaseProof = if (displayKnownAbsent) VirtualDisplayReleaseProof(token) else null,
                cleanupFailure = cleanupFailure,
                residue = residue,
            )
        }

        if (virtualDisplayState == VirtualDisplayState.ReleaseAttempted) {
            val failure = displayReleaseFailure
                ?: CapturePhysicalException("VirtualDisplay release returned without retiring its root")
            cleanupFailure = cleanupFailure ?: failure
            return VirtualDisplayRetirementOutcome(detachOutcome.proof, null, cleanupFailure, failure)
        }

        val releaseFailure = try {
            virtualDisplayState = VirtualDisplayState.ReleaseAttempted
            platform.release(display)
            virtualDisplay = null
            lastSetSurface = null
            virtualDisplayState = VirtualDisplayState.Released
            surfaceChangeState = SurfaceChangeState.Eligible
            null
        } catch (failure: Exception) {
            displayReleaseFailure = failure
            failure
        }
        cleanupFailure = cleanupFailure ?: releaseFailure
        val displayReleased = virtualDisplayState == VirtualDisplayState.Released
        val detachProof = detachOutcome.proof ?: if (displayReleased) VirtualDisplayDetachProof(expectedSurface) else null
        return VirtualDisplayRetirementOutcome(
            detachProof = detachProof,
            releaseProof = if (displayReleased) VirtualDisplayReleaseProof(token) else null,
            cleanupFailure = cleanupFailure,
            residue = if (displayReleased) null else releaseFailure,
        )
    }

    internal fun stopProjectionAndUnregisterCallback(): ProjectionRetirementOutcome {
        var cleanupFailure: Throwable? = null
        if (projectionStopState == ProjectionStopState.Eligible) {
            val stopFailure = try {
                projectionStopState = ProjectionStopState.Attempted
                platform.stop(projection)
                projectionStopState = ProjectionStopState.StopReturned
                null
            } catch (failure: Exception) {
                projectionStopFailure = failure
                failure
            }
            cleanupFailure = stopFailure
            // Completion can resume waiters inline; record the stop result first and notify outside the platform-call catch.
            if (stopFailure == null) stopCompletion.complete() else stopCompletion.completeExceptionally(stopFailure)
        } else if (projectionStopState == ProjectionStopState.Attempted) {
            cleanupFailure = projectionStopFailure ?: CapturePhysicalException("MediaProjection stop remains unproved")
        }

        if (callbackRegistrationState == CallbackRegistrationState.NeedsUnregister) {
            val unregisterFailure = try {
                callbackRegistrationState = CallbackRegistrationState.UnregisterAttempted
                platform.unregisterCallback(projection, callback)
                callbackRegistrationState = CallbackRegistrationState.Unregistered
                null
            } catch (failure: Exception) {
                callbackUnregisterFailure = failure
                failure
            }
            cleanupFailure = cleanupFailure ?: unregisterFailure
        } else if (callbackRegistrationState == CallbackRegistrationState.UnregisterAttempted) {
            cleanupFailure = cleanupFailure ?: callbackUnregisterFailure ?: CapturePhysicalException("Projection callback unregister remains unproved")
        }

        val residue = when (callbackRegistrationState) {
            CallbackRegistrationState.NeedsUnregister,
            CallbackRegistrationState.UnregisterAttempted,
                -> callbackUnregisterFailure ?: CapturePhysicalException("Projection callback remains registered")

            CallbackRegistrationState.NotAttempted,
            CallbackRegistrationState.Unregistered,
                -> if (projectionStopState != ProjectionStopState.StopReturned) {
                projectionStopFailure ?: CapturePhysicalException("MediaProjection remains owned")
            } else {
                null
            }
        }
        return ProjectionRetirementOutcome(cleanupFailure, residue)
    }
}
