package io.screenstream.capture.internal.capture

import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Handler
import android.view.Surface
import io.screenstream.capture.ScreenCaptureProblem
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Capture registers the projection callback before opening the sole virtual display. Reconfiguration reuses that
 * display at the selected target's extent and density. A returned resize confirms the request only. Producer
 * allocation and compositor convergence are unobserved. Captured-content geometry arrives independently.
 *
 * Platform operations run on the Capture lane. [projectionCallbackHandler] forwards notifications with this
 * owner's [token] while callbacks are allowed.
 * Its looper must outlive the session so already-dispatched notifications can enter after unregister.
 *
 * Retirement attempts projection stop once and reports its local result through [stopCompletion] before
 * unregistering. An entered replacement that throws leaves attachment ambiguous, so Capture retains both targets
 * until there is proof to release them.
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

    /** Evidence that the display has no attachment to the exact surface named by [matches]. */
    internal class VirtualDisplayDetachProof(private val surface: Surface?) {
        internal fun matches(expectedSurface: Surface?): Boolean = surface === expectedSurface
    }

    private class VirtualDisplayDetachOutcome(val proof: VirtualDisplayDetachProof?, val failure: Throwable?)

    /** Evidence that this owner has no outstanding display because release returned normally or absence was established. */
    internal class VirtualDisplayReleaseProof(private val projectionToken: Token) {
        internal fun matches(expectedProjectionToken: Token): Boolean = projectionToken === expectedProjectionToken
    }

    /**
     * Names the two exact surfaces after a normally returned replacement. The new surface can be promoted.
     * Retirement of the old target also requires its listener-removal evidence.
     */
    internal class SurfaceReplacementProof(private val oldSurface: Surface, private val newSurface: Surface) {
        internal fun namesOld(expected: Surface?): Boolean = oldSurface === expected
        internal fun namesNew(expected: Surface?): Boolean = newSurface === expected
    }

    internal class SurfaceReplacementOutcome(internal val proof: SurfaceReplacementProof?, internal val failure: Throwable?)

    internal class VirtualDisplayRetirementOutcome(
        internal val detachProof: VirtualDisplayDetachProof?,
        internal val releaseProof: VirtualDisplayReleaseProof?,
        internal val cleanupFailure: Throwable?,
        internal val residue: Throwable?,
    )

    internal class ProjectionRetirementOutcome(internal val cleanupFailure: Throwable?, internal val residue: Throwable?)

    private enum class CallbackRegistrationState { NotAttempted, RegistrationAttempted, Registered, UnregisterAttempted, Unregistered, }

    private enum class VirtualDisplayState { NotAttempted, CreationAttempted, DeniedWithoutDisplay, ReturnedNull, Owned, ReleaseAttempted, Released, }

    private fun VirtualDisplayState.provesDisplayWasNeverAcquired(): Boolean = when (this) {
        VirtualDisplayState.NotAttempted,
        VirtualDisplayState.DeniedWithoutDisplay,
        VirtualDisplayState.ReturnedNull,
            -> true

        VirtualDisplayState.CreationAttempted,
        VirtualDisplayState.Owned,
        VirtualDisplayState.ReleaseAttempted,
        VirtualDisplayState.Released,
            -> false
    }

    /** Entered and ambiguous states retain the surface expected before the operation. */
    private sealed interface SurfaceAttachmentChange {
        data object Eligible : SurfaceAttachmentChange
        class Entered(val expectedSurface: Surface?) : SurfaceAttachmentChange
        class Ambiguous(val expectedSurface: Surface?, val failure: Throwable) : SurfaceAttachmentChange
        class DetachProved(val proof: VirtualDisplayDetachProof) : SurfaceAttachmentChange
    }

    private enum class ProjectionStop { Eligible, Attempted, StopReturned, }

    internal val token: Token = Token()
    private val callbackIdentity = CaptureCallbackIdentity.Projection(token)
    private val callbacksAllowed = AtomicBoolean(true)
    private var callbackRegistration = CallbackRegistrationState.NotAttempted
    private var virtualDisplayState = VirtualDisplayState.NotAttempted
    private var virtualDisplay: VirtualDisplay? = null

    // Last normally returned display configuration, not measured producer-buffer dimensions.
    private var configuredWidthPx = 0
    private var configuredHeightPx = 0
    private var configuredDensityDpi = 0
    private var lastConfirmedAttachedSurface: Surface? = null
    private var surfaceAttachmentChange: SurfaceAttachmentChange = SurfaceAttachmentChange.Eligible
    private var projectionStop = ProjectionStop.Eligible
    private var displayReleaseFailure: Throwable? = null
    private var callbackUnregisterFailure: Throwable? = null
    private var projectionStopFailure: Throwable? = null
    private val callback = object : MediaProjection.Callback() {
        override fun onStop() {
            runCaptureCallback(callbackBoundary, callbackIdentity) {
                if (!callbacksAllowed.get()) return@runCaptureCallback
                callbackSink.onProjectionStopped(token)
            }
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            runCaptureCallback(callbackBoundary, callbackIdentity) {
                if (!callbacksAllowed.get()) return@runCaptureCallback
                callbackSink.onCapturedContentResize(token, width, height)
            }
        }

        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            runCaptureCallback(callbackBoundary, callbackIdentity) {
                if (!callbacksAllowed.get()) return@runCaptureCallback
                callbackSink.onCapturedContentVisibilityChanged(token, isVisible)
            }
        }
    }

    internal fun registerCallback(): ProjectionOperationResult {
        check(callbackRegistration == CallbackRegistrationState.NotAttempted)
        return try {
            callbackRegistration = CallbackRegistrationState.RegistrationAttempted
            platform.registerCallback(projection, callback, projectionCallbackHandler)
            callbackRegistration = CallbackRegistrationState.Registered
            ProjectionOperationResult.Success
        } catch (failure: Exception) {
            ProjectionOperationResult.Failure(ScreenCaptureProblem.InternalFailure, failure)
        }
    }

    internal fun createVirtualDisplay(widthPx: Int, heightPx: Int, densityDpi: Int, surface: Surface): VirtualDisplayCreationResult {
        check(virtualDisplayState == VirtualDisplayState.NotAttempted)
        return try {
            virtualDisplayState = VirtualDisplayState.CreationAttempted
            val createdDisplay = platform.createVirtualDisplay(
                projection = projection,
                widthPx = widthPx,
                heightPx = heightPx,
                densityDpi = densityDpi,
                surface = surface,
            )
            if (createdDisplay == null) {
                virtualDisplayState = VirtualDisplayState.ReturnedNull
                VirtualDisplayCreationResult.ReturnedNull
            } else {
                virtualDisplay = createdDisplay
                virtualDisplayState = VirtualDisplayState.Owned
                lastConfirmedAttachedSurface = surface
                configuredWidthPx = widthPx
                configuredHeightPx = heightPx
                configuredDensityDpi = densityDpi
                VirtualDisplayCreationResult.Created
            }
        } catch (failure: SecurityException) {
            virtualDisplayState = VirtualDisplayState.DeniedWithoutDisplay
            VirtualDisplayCreationResult.Failed(problem = ScreenCaptureProblem.CaptureUnavailable, cause = failure)
        } catch (failure: Exception) {
            VirtualDisplayCreationResult.Failed(problem = ScreenCaptureProblem.InternalFailure, cause = failure)
        }
    }

    internal fun configureDisplayIfChanged(widthPx: Int, heightPx: Int, densityDpi: Int): ProjectionOperationResult {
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

    internal fun replaceSurface(expectedOld: Surface, replacement: Surface): SurfaceReplacementOutcome {
        val display = virtualDisplay ?: return SurfaceReplacementOutcome(
            proof = null,
            failure = CapturePhysicalException("VirtualDisplay is unavailable"),
        )
        if ((lastConfirmedAttachedSurface !== expectedOld) || (surfaceAttachmentChange !is SurfaceAttachmentChange.Eligible)) {
            return SurfaceReplacementOutcome(
                proof = null,
                failure = CapturePhysicalException("VirtualDisplay replacement does not name the current Surface"),
            )
        }
        val proof = SurfaceReplacementProof(expectedOld, replacement)
        return try {
            surfaceAttachmentChange = SurfaceAttachmentChange.Entered(expectedOld)
            platform.setSurface(display, replacement)
            lastConfirmedAttachedSurface = replacement
            surfaceAttachmentChange = SurfaceAttachmentChange.Eligible
            SurfaceReplacementOutcome(proof = proof, failure = null)
        } catch (failure: Exception) {
            surfaceAttachmentChange = SurfaceAttachmentChange.Ambiguous(expectedOld, failure)
            SurfaceReplacementOutcome(proof = null, failure = failure)
        }
    }

    private fun detachSurface(expectedSurface: Surface?): VirtualDisplayDetachOutcome {
        when (val state = surfaceAttachmentChange) {
            SurfaceAttachmentChange.Eligible -> Unit

            is SurfaceAttachmentChange.Entered -> {
                val failure = CapturePhysicalException("VirtualDisplay detach has not returned")
                return VirtualDisplayDetachOutcome(proof = null, failure = failure)
            }

            is SurfaceAttachmentChange.Ambiguous -> {
                val failure = if (state.expectedSurface === expectedSurface) {
                    state.failure
                } else {
                    CapturePhysicalException("VirtualDisplay detach belongs to a different Surface")
                }
                return VirtualDisplayDetachOutcome(proof = null, failure = failure)
            }

            is SurfaceAttachmentChange.DetachProved -> {
                if (state.proof.matches(expectedSurface)) {
                    return VirtualDisplayDetachOutcome(proof = state.proof, failure = null)
                }
                if (lastConfirmedAttachedSurface != null) {
                    val failure = CapturePhysicalException("VirtualDisplay detach proof belongs to a different Surface")
                    return VirtualDisplayDetachOutcome(proof = null, failure = failure)
                }
                surfaceAttachmentChange = SurfaceAttachmentChange.Eligible
            }
        }
        val display =
            virtualDisplay ?: return if (virtualDisplayState.provesDisplayWasNeverAcquired() || (virtualDisplayState == VirtualDisplayState.Released)) {
                VirtualDisplayDetachOutcome(proof = VirtualDisplayDetachProof(expectedSurface), failure = null)
            } else {
                val failure = displayReleaseFailure ?: CapturePhysicalException("VirtualDisplay ownership is ambiguous")
                VirtualDisplayDetachOutcome(proof = null, failure = failure)
            }
        if (lastConfirmedAttachedSurface == null) {
            val proof = VirtualDisplayDetachProof(expectedSurface)
            surfaceAttachmentChange = SurfaceAttachmentChange.DetachProved(proof)
            return VirtualDisplayDetachOutcome(proof = proof, failure = null)
        }
        if (lastConfirmedAttachedSurface !== expectedSurface) {
            val failure = CapturePhysicalException("VirtualDisplay is attached to a different Surface")
            return VirtualDisplayDetachOutcome(proof = null, failure = failure)
        }
        val proof = VirtualDisplayDetachProof(expectedSurface)
        return try {
            surfaceAttachmentChange = SurfaceAttachmentChange.Entered(expectedSurface)
            platform.setSurface(display = display, surface = null)
            lastConfirmedAttachedSurface = null
            surfaceAttachmentChange = SurfaceAttachmentChange.DetachProved(proof)
            VirtualDisplayDetachOutcome(proof = proof, failure = null)
        } catch (failure: Exception) {
            val returnedProof = (surfaceAttachmentChange as? SurfaceAttachmentChange.DetachProved)?.proof
            if (returnedProof == null) surfaceAttachmentChange = SurfaceAttachmentChange.Ambiguous(expectedSurface, failure)
            VirtualDisplayDetachOutcome(proof = returnedProof, failure = failure)
        }
    }

    internal fun fenceCallbacks() {
        callbacksAllowed.set(false)
    }

    /**
     * A returned detachment failure still permits a display release attempt. A normal release return establishes
     * both release and detachment evidence while preserving any earlier detach failure.
     */
    internal fun retireDisplay(expectedSurface: Surface?): VirtualDisplayRetirementOutcome {
        val detach = detachSurface(expectedSurface)
        var cleanupFailure = detach.failure
        val display = virtualDisplay
        if (display == null) {
            val definiteAbsence = virtualDisplayState.provesDisplayWasNeverAcquired() || (virtualDisplayState == VirtualDisplayState.Released)
            val residue = if (definiteAbsence) null else {
                cleanupFailure ?: CapturePhysicalException("VirtualDisplay root cannot be retired")
            }
            return VirtualDisplayRetirementOutcome(
                detachProof = detach.proof,
                releaseProof = if (definiteAbsence) VirtualDisplayReleaseProof(token) else null,
                cleanupFailure = cleanupFailure,
                residue = residue,
            )
        }

        if (virtualDisplayState == VirtualDisplayState.ReleaseAttempted) {
            val failure = displayReleaseFailure
                ?: CapturePhysicalException("VirtualDisplay release returned without retiring its root")
            cleanupFailure = cleanupFailure ?: failure
            return VirtualDisplayRetirementOutcome(detach.proof, null, cleanupFailure, failure)
        }

        val releaseFailure = try {
            virtualDisplayState = VirtualDisplayState.ReleaseAttempted
            platform.release(display)
            virtualDisplay = null
            lastConfirmedAttachedSurface = null
            virtualDisplayState = VirtualDisplayState.Released
            surfaceAttachmentChange = SurfaceAttachmentChange.DetachProved(VirtualDisplayDetachProof(expectedSurface))
            null
        } catch (failure: Exception) {
            displayReleaseFailure = failure
            failure
        }
        cleanupFailure = cleanupFailure ?: releaseFailure
        val released = virtualDisplayState == VirtualDisplayState.Released
        val proof = if (released) VirtualDisplayDetachProof(expectedSurface) else detach.proof
        return VirtualDisplayRetirementOutcome(
            detachProof = proof,
            releaseProof = if (released) VirtualDisplayReleaseProof(token) else null,
            cleanupFailure = cleanupFailure,
            residue = if (released) null else releaseFailure,
        )
    }

    internal fun stopProjectionAndUnregisterCallback(): ProjectionRetirementOutcome {
        var cleanupFailure: Throwable? = null
        if (projectionStop == ProjectionStop.Eligible) {
            val failure = try {
                projectionStop = ProjectionStop.Attempted
                platform.stop(projection)
                projectionStop = ProjectionStop.StopReturned
                null
            } catch (stopFailure: Exception) {
                projectionStopFailure = stopFailure
                stopFailure
            }
            cleanupFailure = failure
            // Completion can resume waiters inline; record the stop result first and notify outside the platform-call catch.
            if (failure == null) stopCompletion.complete() else stopCompletion.completeExceptionally(failure)
        } else if (projectionStop == ProjectionStop.Attempted) {
            cleanupFailure = projectionStopFailure ?: CapturePhysicalException("MediaProjection stop remains unproved")
        }

        val mustUnregister =
            (callbackRegistration == CallbackRegistrationState.RegistrationAttempted) || (callbackRegistration == CallbackRegistrationState.Registered)
        if (mustUnregister) {
            val failure = try {
                callbackRegistration = CallbackRegistrationState.UnregisterAttempted
                platform.unregisterCallback(projection, callback)
                callbackRegistration = CallbackRegistrationState.Unregistered
                null
            } catch (unregisterFailure: Exception) {
                callbackUnregisterFailure = unregisterFailure
                unregisterFailure
            }
            cleanupFailure = cleanupFailure ?: failure
        } else if (callbackRegistration == CallbackRegistrationState.UnregisterAttempted) {
            cleanupFailure = cleanupFailure ?: callbackUnregisterFailure ?: CapturePhysicalException("Projection callback unregister remains unproved")
        }

        val residue = when (callbackRegistration) {
            CallbackRegistrationState.RegistrationAttempted,
            CallbackRegistrationState.Registered,
            CallbackRegistrationState.UnregisterAttempted,
                -> callbackUnregisterFailure ?: CapturePhysicalException("Projection callback remains registered")

            CallbackRegistrationState.NotAttempted,
            CallbackRegistrationState.Unregistered,
                -> if (projectionStop != ProjectionStop.StopReturned) {
                projectionStopFailure ?: CapturePhysicalException("MediaProjection remains owned")
            } else {
                null
            }
        }
        return ProjectionRetirementOutcome(cleanupFailure, residue)
    }
}
