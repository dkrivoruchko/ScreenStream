package io.screenstream.capture.internal.capture

import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Handler
import android.view.Surface
import io.screenstream.capture.ScreenCaptureProblem
import java.util.concurrent.atomic.AtomicBoolean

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
 * ambiguous, so Capture retains both targets until there is proof to release them. [SessionCaptureOwner] serializes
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

    private enum class VirtualDisplayState { NotAttempted, CreationAttempted, CompletedWithoutHandle, Owned, ReleaseAttempted, Released, }

    private fun VirtualDisplayState.provesDisplayWasNeverAcquired(): Boolean = this == VirtualDisplayState.NotAttempted

    /**
     * Entered and ambiguous states retain the surface expected before the operation. An initial attachment attempt
     * retains the Surface it passed and any ordinary exception it threw.
     */
    private sealed interface SurfaceAttachmentChange {
        data object Eligible : SurfaceAttachmentChange
        class InitialAttachAttempt(val surface: Surface, val failure: Throwable?) : SurfaceAttachmentChange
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
    private var lastRequestedSurface: Surface? = null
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
        check((lastRequestedSurface == null) && (surfaceAttachmentChange === SurfaceAttachmentChange.Eligible))
        val display = checkNotNull(virtualDisplay)
        return try {
            surfaceAttachmentChange = SurfaceAttachmentChange.InitialAttachAttempt(surface, failure = null)
            platform.setSurface(display, surface)
            lastRequestedSurface = surface
            surfaceAttachmentChange = SurfaceAttachmentChange.Eligible
            ProjectionOperationResult.Success
        } catch (failure: Exception) {
            surfaceAttachmentChange = SurfaceAttachmentChange.InitialAttachAttempt(surface, failure)
            ProjectionOperationResult.Failure(ScreenCaptureProblem.InternalFailure, failure)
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
        if ((lastRequestedSurface !== expectedOld) || (surfaceAttachmentChange !is SurfaceAttachmentChange.Eligible)) {
            return SurfaceReplacementOutcome(
                proof = null,
                failure = CapturePhysicalException("VirtualDisplay replacement does not name the current Surface"),
            )
        }
        if (replacement === expectedOld) {
            return SurfaceReplacementOutcome(
                proof = null,
                failure = CapturePhysicalException("VirtualDisplay replacement requires a different Surface"),
            )
        }
        val proof = SurfaceReplacementProof(expectedOld, replacement)
        return try {
            surfaceAttachmentChange = SurfaceAttachmentChange.Entered(expectedOld)
            platform.setSurface(display, replacement)
            lastRequestedSurface = replacement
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

            is SurfaceAttachmentChange.InitialAttachAttempt -> {
                val failure = when {
                    state.surface !== expectedSurface -> CapturePhysicalException("VirtualDisplay initial attachment belongs to a different Surface")
                    state.failure == null -> CapturePhysicalException("VirtualDisplay initial attachment has not returned")
                    else -> null
                }
                return VirtualDisplayDetachOutcome(proof = null, failure = failure)
            }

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
                if (lastRequestedSurface != null) {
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
        if (lastRequestedSurface == null) {
            val proof = VirtualDisplayDetachProof(expectedSurface)
            surfaceAttachmentChange = SurfaceAttachmentChange.DetachProved(proof)
            return VirtualDisplayDetachOutcome(proof = proof, failure = null)
        }
        if (lastRequestedSurface !== expectedSurface) {
            val failure = CapturePhysicalException("VirtualDisplay is attached to a different Surface")
            return VirtualDisplayDetachOutcome(proof = null, failure = failure)
        }
        val proof = VirtualDisplayDetachProof(expectedSurface)
        return try {
            surfaceAttachmentChange = SurfaceAttachmentChange.Entered(expectedSurface)
            platform.setSurface(display = display, surface = null)
            lastRequestedSurface = null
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

    internal val hasVirtualDisplay: Boolean
        get() = virtualDisplay != null

    internal val mayHaveAttachedSurface: Boolean
        get() = (lastRequestedSurface != null) || (surfaceAttachmentChange is SurfaceAttachmentChange.InitialAttachAttempt) ||
                (surfaceAttachmentChange is SurfaceAttachmentChange.Entered) ||
                (surfaceAttachmentChange is SurfaceAttachmentChange.Ambiguous)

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
            lastRequestedSurface = null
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
