package io.screenstream.capture.internal.capture

import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.internal.isExactWritableRgbaCarrier
import io.screenstream.capture.internal.runtime.ElapsedRealtimeClock
import io.screenstream.capture.internal.runtime.HandlerTaskPoster
import java.nio.ByteBuffer

/**
 * Owns one session's projection, Capture lane, virtual display, targets, EGL/GLES resources, source availability, and
 * direct readback. It reports physical facts through [factPort]; Session decides whether they still apply.
 *
 * The Capture handler serializes platform work and retirement. Projection notifications arrive on
 * [projectionCallbackHandler] and report facts naming their projection; a stop notification also requests retirement
 * but performs no graphics cleanup itself. Session bootstrap supplies the application's main looper, which outlives the
 * session and accepts already-dispatched notifications after unregister.
 *
 * Unreturned operations and ambiguous failures, including surface replacement, retain every possibly owned resource
 * until physical evidence permits release. An Apply that invalidates the installed graph fences further Apply, Read,
 * and source opportunities. Retirement fences new work and callbacks and attempts cleanup once.
 * Projection stop completion is reported before callback unregister and graphics cleanup; it does not establish that
 * those later steps finished or that an entered operation returned.
 */
internal class SessionCaptureOwner(
    private val captureThread: HandlerThread,
    private val captureHandler: Handler,
    private val projectionCallbackHandler: Handler,
    private val handlerTaskPoster: HandlerTaskPoster,
    private val factPort: SessionCaptureFactPort,
    private val readbackClock: ElapsedRealtimeClock,
    private val platformSdkInt: Int,
    private val projectionPlatform: ProjectionPlatform,
    private val eglPlatform: EglPlatform,
    private val glesPlatform: GlesPlatform,
    private val targetPlatform: TargetPlatform,
    private val projectionStopCompletion: ProjectionStopCompletion,
) : ProjectionOwner.CallbackSink, TargetOwner.SourceSink, CaptureCallbackBoundary {
    private sealed interface Command {
        class Open(val plan: CapturePlan) : Command
        class Apply(val plan: CapturePlan) : Command

        class Read(
            val plan: CapturePlan,
            val sourceIdentity: CaptureSourceIdentity,
            val writableCarrier: ByteBuffer,
            val returnPort: CaptureReadReturnPort,
        ) : Command {
            var reservedSource: SourceAvailability? = null
            var sourceSettled = false
        }

        data object Retire : Command
    }

    private sealed interface CommandResult {
        class Open(val result: CaptureOpenResult) : CommandResult
        class Apply(val result: CaptureApplyResult) : CommandResult
        class Read(val returnPort: CaptureReadReturnPort, val result: CaptureReadResult) : CommandResult
    }

    private sealed interface RetirementState {
        data object Available : RetirementState
        data object Entered : RetirementState
        class Returned(val outcome: RetirementOutcome) : RetirementState
    }

    private class RetirementOutcome(
        val cleanupFailure: Throwable?,
        val unsafeResidue: Throwable?,
        val projectionResidue: Throwable?,
        val retainedProjectionOwner: ProjectionOwner?,
        val retainedProjectionIdentity: CaptureProjectionIdentity?,
    )

    private class CleanupAttempt<T>(val value: T?, val failure: Throwable?)

    private inner class PostedCommand(private val command: Command) : Runnable {
        override fun run() {
            val cutoff = synchronized(ownerGate) { retirementRequested && (command !is Command.Retire) }
            val result = if (cutoff) {
                when (command) {
                    is Command.Open -> {
                        check(activeCommand == null)
                        activeCommand = command
                        checkNotNull(retireOrGetOutcome(command))
                        activeCommand = null
                        CommandResult.Open(CaptureOpenResult.CutoffInert)
                    }

                    is Command.Apply -> CommandResult.Apply(CaptureApplyResult.CutoffInert)
                    is Command.Read -> CommandResult.Read(command.returnPort, settleReadResult(command, CaptureReadResult.CutoffInert))
                    Command.Retire -> error("Retirement cannot be cutoff-inert")
                }
            } else {
                runCommand(command)
            }
            releasePostedRoot(this, command)
            result?.let(::publishResult)
        }
    }

    private val ownerGate = Any()
    private var ordinaryPost: PostedCommand? = null
    private var retirePost: PostedCommand? = null
    private var openSubmitted = false
    private var retirementRequested = false
    private var captureThreadQuitAttempted = false

    @Volatile
    private var projectionOwner: ProjectionOwner? = null

    @Volatile
    private var projectionIdentity: CaptureProjectionIdentity? = null
    private var eglOwner: EglOwner? = null
    private var targetOwner: TargetOwner? = null
    private var targetIdentity: CaptureSourceIdentity? = null
    private var targetCandidate: TargetOwner? = null
    private var targetCandidateIdentity: CaptureSourceIdentity? = null
    private var candidateAttachmentAttempted = false
    private var retiringTarget: TargetOwner? = null
    private var renderer: GLRenderer? = null
    private var installedPlan: CapturePlan? = null
    private var graphInvalidated = false
    private var retirement: RetirementState = RetirementState.Available
    private var activeCommand: Command? = null

    internal fun adoptProjection(mediaProjection: MediaProjection) = synchronized(ownerGate) {
        check((projectionOwner == null) && (projectionIdentity == null)) { "Capture projection was already adopted" }
        check(!openSubmitted) { "Capture open was already submitted" }
        check(!retirementRequested) { "Capture is retiring" }
        val projection = ProjectionOwner(
            projection = mediaProjection,
            projectionCallbackHandler = projectionCallbackHandler,
            callbackSink = this,
            callbackBoundary = this,
            platform = projectionPlatform,
            stopCompletion = projectionStopCompletion,
        )
        projectionOwner = projection
        projectionIdentity = CaptureProjectionIdentity(this, projection.token)
    }

    internal fun open(plan: CapturePlan): Boolean {
        synchronized(ownerGate) {
            check(!openSubmitted) { "Capture open was already submitted" }
            check(!retirementRequested) { "Capture is retiring" }
            check(projectionOwner != null) { "Capture projection was not adopted" }
            openSubmitted = true
        }
        val command = Command.Open(plan)
        return post(command)
    }

    internal fun apply(plan: CapturePlan): Boolean = post(Command.Apply(plan))

    internal fun read(
        plan: CapturePlan,
        sourceIdentity: CaptureSourceIdentity,
        writableCarrier: ByteBuffer,
        returnPort: CaptureReadReturnPort,
    ): Boolean {
        require(writableCarrier.isDirect && !writableCarrier.isReadOnly)
        require(writableCarrier.position() == 0)
        require(writableCarrier.limit() == writableCarrier.capacity())
        return post(Command.Read(plan, sourceIdentity, writableCarrier, returnPort))
    }

    internal fun retire() {
        synchronized(ownerGate) {
            if (retirementRequested) return
            retirementRequested = true
        }
        val accepted = try {
            post(Command.Retire)
        } catch (failure: Exception) {
            projectionStopCompletion.failed(failure)
            return
        }
        if (!accepted) projectionStopCompletion.failed(CapturePhysicalException("Capture retirement dispatch was rejected"))
    }

    private fun post(command: Command): Boolean {
        val posted = PostedCommand(command)
        synchronized(ownerGate) {
            if (command is Command.Retire) {
                check(retirePost == null)
                retirePost = posted
            } else {
                check(!retirementRequested) { "Capture is retiring" }
                check(ordinaryPost == null) { "Capture command already unresolved" }
                ordinaryPost = posted
            }
        }
        // A non-Exception or nonreturn from post supplies no non-entry proof. Leave any unresolved root for the posted
        // task to settle.
        val accepted = try {
            handlerTaskPoster.post(captureHandler, posted)
        } catch (failure: Exception) {
            releasePostedRoot(posted, command)
            throw failure
        }
        if (!accepted) releasePostedRoot(posted, command)
        return accepted
    }

    private fun releasePostedRoot(posted: PostedCommand, command: Command) {
        synchronized(ownerGate) {
            if (command is Command.Retire) {
                if (retirePost === posted) retirePost = null
            } else if (ordinaryPost === posted) {
                ordinaryPost = null
            }
        }
    }

    private fun runCommand(command: Command): CommandResult? {
        check(activeCommand == null)
        activeCommand = command
        val result = try {
            when (command) {
                is Command.Open -> CommandResult.Open(enter(command))
                is Command.Apply -> CommandResult.Apply(enter(command))
                is Command.Read -> CommandResult.Read(command.returnPort, settleReadResult(command, enter(command)))
                Command.Retire -> {
                    checkCaptureThread()
                    if (retireOrGetOutcome(command) != null) requestCaptureThreadQuit()
                    null
                }
            }
        } catch (failure: Exception) {
            retireFailedCommand(command, failure)
        }
        val applyFailure = (result as? CommandResult.Apply)?.result as? CaptureApplyResult.Failed
        if ((installedPlan != null) && (applyFailure?.scope == CaptureFailureScope.OwnerInvalidated)) {
            graphInvalidated = true
        }
        activeCommand = null
        return result
    }

    private fun enter(command: Command.Open): CaptureOpenResult {
        checkCaptureThread()
        if ((projectionOwner == null) || (installedPlan != null) || (retirement !== RetirementState.Available)) {
            return CaptureOpenResult.Failed(
                problem = ScreenCaptureProblem.InternalFailure,
                cause = CapturePhysicalException("Capture is already open"),
            )
        }
        val projection = checkNotNull(projectionOwner)
        try {
            when (val registration = projection.registerCallback()) {
                is ProjectionOwner.ProjectionOperationResult.Failure -> throw CaptureBoundaryFailure(registration.problem, registration.cause)
                ProjectionOwner.ProjectionOperationResult.Success -> Unit
            }
            val egl = EglOwner(egl = eglPlatform, gl = glesPlatform)
            eglOwner = egl
            val fragmentPrecision = egl.open()
            egl.validateTargetAndOutput(command.plan)
            val target = TargetOwner(
                captureHandler = captureHandler,
                eglOwner = egl,
                sourceSink = this,
                callbackBoundary = this,
                platformSdkInt = platformSdkInt,
                platform = targetPlatform,
            )
            targetOwner = target
            targetIdentity = CaptureSourceIdentity(this, target.sourceAvailability)
            target.open(command.plan)
            target.installListener()
            val glRenderer = GLRenderer(egl, target, fragmentPrecision, readbackClock, platformSdkInt)
            renderer = glRenderer
            glRenderer.open(command.plan)
            when (
                val creation = projection.createVirtualDisplay(target.targetWidthPx, target.targetHeightPx, command.plan.densityDpi, target.producerSurface)
            ) {
                ProjectionOwner.VirtualDisplayCreationResult.Created -> Unit
                ProjectionOwner.VirtualDisplayCreationResult.ReturnedNull -> throw CaptureBoundaryFailure(
                    problem = ScreenCaptureProblem.CaptureUnavailable,
                    physicalCause = CapturePhysicalException("MediaProjection.createVirtualDisplay returned null"),
                )

                is ProjectionOwner.VirtualDisplayCreationResult.Failed -> throw CaptureBoundaryFailure(creation.problem, creation.cause)
            }
            installedPlan = command.plan
            return CaptureOpenResult.Opened(
                plan = command.plan,
                sourceIdentity = checkNotNull(targetIdentity),
                projectionIdentity = checkNotNull(projectionIdentity),
            )
        } catch (failure: CaptureBoundaryFailure) {
            val primary = failure.physicalCause
            val outcome = checkNotNull(retireOrGetOutcome(command))
            val retirementFailure = outcome.cleanupFailure ?: outcome.unsafeResidue
            val problem = if (retirementFailure == null) failure.problem else ScreenCaptureProblem.InternalFailure
            return CaptureOpenResult.Failed(problem, primary)
        } catch (failure: Exception) {
            retireOrGetOutcome(command)
            return CaptureOpenResult.Failed(ScreenCaptureProblem.InternalFailure, failure)
        }
    }

    private fun enter(command: Command.Apply): CaptureApplyResult {
        checkCaptureThread()
        val oldPlan = installedPlan
        val oldTarget = targetOwner
        val projection = projectionOwner
        val egl = eglOwner
        val glRenderer = renderer
        if (graphInvalidated || (retirement !== RetirementState.Available) || (oldPlan == null) ||
            (oldTarget == null) || (projection == null) || (egl == null) || (glRenderer == null)
        ) {
            return CaptureApplyResult.Failed(
                problem = ScreenCaptureProblem.CaptureUnavailable,
                cause = CapturePhysicalException("Capture is not available for an entered apply"),
                scope = CaptureFailureScope.OwnerInvalidated,
            )
        }
        try {
            egl.validateTargetAndOutput(command.plan)
        } catch (failure: CaptureBoundaryFailure) {
            if ((failure.problem == ScreenCaptureProblem.ResourceExhausted) && egl.isHealthy) {
                return CaptureApplyResult.ResourceDenied(failure.physicalCause)
            }
            return CaptureApplyResult.Failed(
                problem = failure.problem,
                cause = failure.physicalCause,
                scope = egl.failureScope(),
            )
        } catch (failure: Exception) {
            return CaptureApplyResult.Failed(
                problem = ScreenCaptureProblem.InternalFailure,
                cause = failure,
                scope = CaptureFailureScope.OwnerInvalidated,
            )
        }
        try {
            check(egl.isHealthy)
            val newPlan = command.plan
            val requiresSourceResize = (oldPlan.sourceWidthPx != newPlan.sourceWidthPx) ||
                    (oldPlan.sourceHeightPx != newPlan.sourceHeightPx)
            val requiresTargetReplacement = requiresSourceResize || when (newPlan.targetMode) {
                CaptureTargetMode.Full -> oldTarget.targetMode != CaptureTargetMode.Full
                CaptureTargetMode.Downscaled -> (oldTarget.targetMode != CaptureTargetMode.Downscaled) ||
                        (oldTarget.targetWidthPx < newPlan.targetWidthPx) ||
                        (oldTarget.targetHeightPx < newPlan.targetHeightPx)
            }
            if (!requiresTargetReplacement) {
                glRenderer.applyAfterPreflight(newPlan)
                when (val resize = projection.resizeIfChanged(oldTarget.targetWidthPx, oldTarget.targetHeightPx, newPlan.densityDpi)) {
                    is ProjectionOwner.ProjectionOperationResult.Failure -> throw CaptureBoundaryFailure(resize.problem, resize.cause)
                    ProjectionOwner.ProjectionOperationResult.Success -> Unit
                }
                installedPlan = command.plan
                return CaptureApplyResult.Applied(command.plan, checkNotNull(targetIdentity))
            }

            check((targetCandidate == null) && (retiringTarget == null))
            val replacement = TargetOwner(
                captureHandler = captureHandler,
                eglOwner = egl,
                sourceSink = this,
                callbackBoundary = this,
                platformSdkInt = platformSdkInt,
                platform = targetPlatform,
            )
            targetCandidate = replacement
            targetCandidateIdentity = CaptureSourceIdentity(this, replacement.sourceAvailability)
            candidateAttachmentAttempted = false
            try {
                replacement.open(newPlan)
            } catch (failure: CaptureBoundaryFailure) {
                val primaryInvalidatedEgl = !egl.isHealthy
                val rollback = replacement.rollbackUnattached()
                if (rollback.residue == null) {
                    targetCandidate = null
                    targetCandidateIdentity = null
                    candidateAttachmentAttempted = false
                }
                val cause = failure.physicalCause
                val rollbackClean = (rollback.cleanupFailure == null) && (rollback.residue == null) && egl.isHealthy
                // Health is sampled before rollback: ResourceExhausted that made EGL unusable is the candidate's own GLES OOM.
                // It stays ResourceExhausted (owner still invalidated) only if rollback adds no cleanup failure and leaves at
                // most GL names in this EGL namespace; a rollback GLES OOM or Android residue is InternalFailure.
                val primaryGlesOutOfMemory = (failure.problem == ScreenCaptureProblem.ResourceExhausted) && primaryInvalidatedEgl
                val rollbackHasNoIndependentFailure = (rollback.cleanupFailure == null) &&
                        ((rollback.residue == null) || (rollback.glNameResidue?.belongsTo(egl) == true))
                return if ((failure.problem == ScreenCaptureProblem.ResourceExhausted) && rollbackClean) {
                    CaptureApplyResult.ResourceDenied(cause)
                } else {
                    CaptureApplyResult.Failed(
                        problem = if (primaryGlesOutOfMemory && rollbackHasNoIndependentFailure) {
                            ScreenCaptureProblem.ResourceExhausted
                        } else {
                            ScreenCaptureProblem.InternalFailure
                        },
                        cause = cause,
                        scope = if (rollbackClean) CaptureFailureScope.OperationLocal else CaptureFailureScope.OwnerInvalidated,
                    )
                }
            } catch (failure: Exception) {
                val rollback = replacement.rollbackUnattached()
                if (rollback.residue == null) {
                    targetCandidate = null
                    targetCandidateIdentity = null
                    candidateAttachmentAttempted = false
                }
                val rollbackClean = (rollback.cleanupFailure == null) && (rollback.residue == null) && egl.isHealthy
                return CaptureApplyResult.Failed(
                    problem = ScreenCaptureProblem.InternalFailure,
                    cause = failure,
                    scope = if (rollbackClean) CaptureFailureScope.OperationLocal else CaptureFailureScope.OwnerInvalidated,
                )
            }

            glRenderer.applyAfterPreflight(newPlan)
            val listenerRemoval = oldTarget.fenceAndRemoveListener()
            listenerRemoval.failure?.let { throw CaptureBoundaryFailure(ScreenCaptureProblem.InternalFailure, it) }
            replacement.installListener()
            candidateAttachmentAttempted = true
            val replacementReceipt = projection.replaceSurface(oldTarget.producerSurface, replacement.producerSurface)
            replacementReceipt.failure?.let { throw CaptureBoundaryFailure(ScreenCaptureProblem.InternalFailure, it) }
            val surfaceReplacementProof = checkNotNull(replacementReceipt.proof)
            check(surfaceReplacementProof.namesNew(replacement.producerSurface))

            targetCandidate = null
            candidateAttachmentAttempted = false
            targetOwner = replacement
            targetIdentity = checkNotNull(targetCandidateIdentity)
            targetCandidateIdentity = null
            retiringTarget = oldTarget
            glRenderer.replaceTarget(replacement)

            // Changed-size notifications must observe the selected consumer. Promote its physical roots first:
            // resize can fail or never return after attachment, and teardown must name the attached Target.
            when (val resize = projection.resizeIfChanged(replacement.targetWidthPx, replacement.targetHeightPx, newPlan.densityDpi)) {
                is ProjectionOwner.ProjectionOperationResult.Failure -> throw CaptureBoundaryFailure(resize.problem, resize.cause)
                ProjectionOwner.ProjectionOperationResult.Success -> Unit
            }
            val oldTargetRetirement = oldTarget.releaseAfterReplacement(listenerRemoval.proof, surfaceReplacementProof)
            if (oldTargetRetirement.residue == null) retiringTarget = null
            (oldTargetRetirement.cleanupFailure ?: oldTargetRetirement.residue)?.let { retirementFailure ->
                return CaptureApplyResult.Failed(
                    problem = ScreenCaptureProblem.InternalFailure,
                    cause = retirementFailure,
                    scope = CaptureFailureScope.OwnerInvalidated,
                )
            }
            installedPlan = newPlan
            return CaptureApplyResult.Applied(command.plan, checkNotNull(targetIdentity))
        } catch (failure: CaptureBoundaryFailure) {
            return CaptureApplyResult.Failed(
                problem = failure.problem,
                cause = failure.physicalCause,
                scope = CaptureFailureScope.OwnerInvalidated,
            )
        } catch (failure: Exception) {
            return CaptureApplyResult.Failed(
                problem = ScreenCaptureProblem.InternalFailure,
                cause = failure,
                scope = CaptureFailureScope.OwnerInvalidated,
            )
        }
    }

    private fun enter(command: Command.Read): CaptureReadResult {
        checkCaptureThread()
        val target = targetOwner
        val glRenderer = renderer
        val currentPlan = installedPlan
        val egl = eglOwner
        if (graphInvalidated || (retirement !== RetirementState.Available) || (target == null) ||
            (glRenderer == null) || (currentPlan == null) || (egl == null)
        ) {
            return CaptureReadResult.Failed(
                problem = ScreenCaptureProblem.InternalFailure,
                cause = CapturePhysicalException("Capture is not available for an entered read"),
                sourceConsumed = false,
                scope = CaptureFailureScope.OwnerInvalidated,
            )
        }
        if (!command.writableCarrier.isExactWritableRgbaCarrier(currentPlan.rgbaCarrierByteCount) ||
            command.plan !== currentPlan || !command.sourceIdentity.names(this, target.sourceAvailability)
        ) {
            return CaptureReadResult.Failed(
                problem = ScreenCaptureProblem.InternalFailure,
                cause = CapturePhysicalException("Entered Capture read does not match the installed plan/source owner"),
                sourceConsumed = false,
                scope = egl.failureScope(),
            )
        }
        if (!target.sourceAvailability.reserve()) {
            return CaptureReadResult.Failed(
                problem = ScreenCaptureProblem.InternalFailure,
                cause = CapturePhysicalException("Entered Capture read does not match the installed plan/source owner"),
                sourceConsumed = false,
                scope = egl.failureScope(),
            )
        }
        command.reservedSource = target.sourceAvailability
        return try {
            val readbackDurationNanos = glRenderer.readFrame(command.writableCarrier)
            CaptureReadResult.Filled(readbackDurationNanos)
        } catch (failure: CaptureBoundaryFailure) {
            CaptureReadResult.Failed(
                problem = failure.problem,
                cause = failure.physicalCause,
                sourceConsumed = !glRenderer.sourceRestorableAfterLastReadFailure,
                scope = egl.failureScope(),
            )
        } catch (failure: Exception) {
            CaptureReadResult.Failed(
                problem = ScreenCaptureProblem.InternalFailure,
                cause = failure,
                sourceConsumed = !glRenderer.sourceRestorableAfterLastReadFailure,
                scope = CaptureFailureScope.OwnerInvalidated,
            )
        }
    }

    // Retirement is one-attempt: Entered stays unresolved; Returned reuses the exact cached outcome.
    private fun retireOrGetOutcome(command: Command): RetirementOutcome? =
        when (val current = retirement) {
            RetirementState.Available -> retirePhysical(command).also(::enforceProjectionResidueRetention)
            RetirementState.Entered -> null
            is RetirementState.Returned -> current.outcome.also(::enforceProjectionResidueRetention)
        }

    private fun retirePhysical(command: Command): RetirementOutcome {
        checkCaptureThread()
        check(activeCommand === command)
        check(retirement === RetirementState.Available)
        retirement = RetirementState.Entered
        val projection = projectionOwner
        val projectionIdentityAtEntry = projectionIdentity
        val currentTarget = targetOwner
        val candidate = targetCandidate
        val oldTarget = retiringTarget
        projection?.fenceCallbacks()
        val projectionRetirement = attemptCleanup { projection?.retireCallbackAndProjection() }

        val currentListenerRemoval = attemptCleanup { currentTarget?.fenceAndRemoveListener() }
        val candidateListenerRemoval = attemptCleanup { candidate?.fenceAndRemoveListener() }
        val oldListenerRemoval = attemptCleanup { oldTarget?.fenceAndRemoveListener() }
        val displayRetirement = attemptCleanup { projection?.retireDisplay(currentTarget?.retirementSurface) }
        val rendererRetirement = attemptCleanup { renderer?.close() }

        val currentRetirement = attemptCleanup {
            currentTarget?.let { target ->
                val releaseProof = displayRetirement.value?.releaseProof
                if (releaseProof != null) {
                    target.releaseAfterDisplayRelease(currentListenerRemoval.value?.proof, releaseProof)
                } else {
                    target.releaseAndroidAndOes(currentListenerRemoval.value?.proof, displayRetirement.value?.detachProof)
                }
            }
        }
        val candidateRetirement = attemptCleanup {
            candidate?.let { target ->
                if (!candidateAttachmentAttempted) {
                    target.releaseKnownUnattached(candidateListenerRemoval.value?.proof)
                } else {
                    target.releaseAfterDisplayRelease(candidateListenerRemoval.value?.proof, displayRetirement.value?.releaseProof)
                }
            }
        }
        val oldTargetRetirement = attemptCleanup {
            oldTarget?.releaseAfterDisplayRelease(oldListenerRemoval.value?.proof, displayRetirement.value?.releaseProof)
        }

        val egl = eglOwner
        val blocksEglInitializationRelease =
            (currentTarget?.blocksEglInitializationRelease == true) || (candidate?.blocksEglInitializationRelease == true) || (oldTarget?.blocksEglInitializationRelease == true)
        val blocksHealthyEglTeardown = blocksEglInitializationRelease || (rendererRetirement.value?.residue != null)
        val eglRetirement = if ((egl != null) && (!blocksHealthyEglTeardown || !egl.isHealthy)) {
            attemptCleanup { egl.close(allowInitializationRelease = !blocksEglInitializationRelease) }
        } else {
            CleanupAttempt<EglOwner.EglRetirementOutcome>(null, null)
        }
        val namespaceDestroyedProof = eglRetirement.value?.namespaceDestroyedProof
        val rendererNamespaceRetired = namespaceDestroyedProof?.let { renderer?.retireGLNamesAfterContextDestroyed(it) } == true
        val currentNamespaceRetired = namespaceDestroyedProof?.let { currentTarget?.retireOesTextureNameAfterContextDestroyed(it) } == true
        val candidateNamespaceRetired = namespaceDestroyedProof?.let { candidate?.retireOesTextureNameAfterContextDestroyed(it) } == true
        val oldNamespaceRetired = namespaceDestroyedProof?.let { oldTarget?.retireOesTextureNameAfterContextDestroyed(it) } == true

        val cleanupFailure = currentListenerRemoval.failure
            ?: currentListenerRemoval.value?.failure
            ?: candidateListenerRemoval.failure
            ?: candidateListenerRemoval.value?.failure
            ?: oldListenerRemoval.failure
            ?: oldListenerRemoval.value?.failure
            ?: displayRetirement.failure
            ?: displayRetirement.value?.cleanupFailure
            ?: rendererRetirement.failure
            ?: rendererRetirement.value?.cleanupFailure
            ?: currentRetirement.failure
            ?: currentRetirement.value?.cleanupFailure
            ?: candidateRetirement.failure
            ?: candidateRetirement.value?.cleanupFailure
            ?: oldTargetRetirement.failure
            ?: oldTargetRetirement.value?.cleanupFailure
            ?: eglRetirement.failure
            ?: eglRetirement.value?.cleanupFailure
            ?: projectionRetirement.failure
            ?: projectionRetirement.value?.cleanupFailure

        val rendererResidue = rendererRetirement.failure ?: unresolvedGLNameResidue(
            residue = rendererRetirement.value?.residue,
            glNameResidue = rendererRetirement.value?.glNameResidue,
            namespaceRetired = rendererNamespaceRetired,
            proof = namespaceDestroyedProof,
        )
        val currentResidue = currentRetirement.failure ?: unresolvedGLNameResidue(
            residue = currentRetirement.value?.residue,
            glNameResidue = currentRetirement.value?.glNameResidue,
            namespaceRetired = currentNamespaceRetired,
            proof = namespaceDestroyedProof,
        )
        val candidateResidue = candidateRetirement.failure ?: unresolvedGLNameResidue(
            residue = candidateRetirement.value?.residue,
            glNameResidue = candidateRetirement.value?.glNameResidue,
            namespaceRetired = candidateNamespaceRetired,
            proof = namespaceDestroyedProof,
        )
        val oldResidue = oldTargetRetirement.failure ?: unresolvedGLNameResidue(
            residue = oldTargetRetirement.value?.residue,
            glNameResidue = oldTargetRetirement.value?.glNameResidue,
            namespaceRetired = oldNamespaceRetired,
            proof = namespaceDestroyedProof,
        )

        var unsafeResidue = displayRetirement.failure ?: displayRetirement.value?.let { retirement ->
            if (retirement.releaseProof == null) {
                retirement.residue ?: CapturePhysicalException("VirtualDisplay release remains unproved")
            } else {
                null
            }
        }
        unsafeResidue = unsafeResidue ?: currentResidue
        unsafeResidue = unsafeResidue ?: candidateResidue
        unsafeResidue = unsafeResidue ?: oldResidue
        unsafeResidue = unsafeResidue ?: rendererResidue
        if ((egl != null) && (eglRetirement.value == null) && (eglRetirement.failure == null)) {
            unsafeResidue = unsafeResidue ?: CapturePhysicalException("Healthy EGL retirement prerequisites remain unproved")
        } else if (egl != null) {
            unsafeResidue = unsafeResidue ?: eglRetirement.value?.residue
        }
        unsafeResidue = unsafeResidue ?: eglRetirement.failure
        val projectionResidue = projectionRetirement.failure ?: projectionRetirement.value?.residue
        unsafeResidue = unsafeResidue ?: projectionResidue

        if (unsafeResidue == null) {
            projectionOwner = null
            projectionIdentity = null
            targetOwner = null
            targetIdentity = null
            targetCandidate = null
            targetCandidateIdentity = null
            candidateAttachmentAttempted = false
            retiringTarget = null
            renderer = null
            eglOwner = null
            installedPlan = null
        }

        val outcome = RetirementOutcome(
            cleanupFailure = cleanupFailure,
            unsafeResidue = unsafeResidue,
            projectionResidue = projectionResidue,
            retainedProjectionOwner = projection.takeIf { projectionResidue != null },
            retainedProjectionIdentity = projectionIdentityAtEntry.takeIf { projectionResidue != null },
        )
        retirement = RetirementState.Returned(outcome)
        return outcome
    }

    private fun enforceProjectionResidueRetention(outcome: RetirementOutcome) {
        if (outcome.projectionResidue == null) return
        val retainedProjection = checkNotNull(outcome.retainedProjectionOwner) {
            "Projection retirement residue has no retained owner"
        }
        val retainedIdentity = checkNotNull(outcome.retainedProjectionIdentity) {
            "Projection retirement residue has no retained identity"
        }
        check(projectionOwner === retainedProjection) { "Projection retirement residue lost its exact owner" }
        check(projectionIdentity === retainedIdentity) { "Projection retirement residue lost its exact identity" }
        check(retainedIdentity.names(this, retainedProjection.token)) {
            "Retained projection identity does not match its owner"
        }
    }

    private inline fun <T> attemptCleanup(action: () -> T?): CleanupAttempt<T> = try {
        CleanupAttempt(action(), null)
    } catch (failure: Exception) {
        CleanupAttempt(null, failure)
    }

    private fun EglOwner.failureScope(): CaptureFailureScope =
        if (isHealthy) CaptureFailureScope.OperationLocal else CaptureFailureScope.OwnerInvalidated

    private fun unresolvedGLNameResidue(
        residue: Throwable?,
        glNameResidue: EglOwner.GLNameResidue?,
        namespaceRetired: Boolean,
        proof: EglOwner.GLNamespaceDestroyedProof?,
    ): Throwable? = if (namespaceRetired && (glNameResidue != null) && (proof?.retires(glNameResidue) == true)) {
        null
    } else {
        residue
    }

    private fun settleReadResult(command: Command.Read, result: CaptureReadResult): CaptureReadResult {
        val reservedSource = command.reservedSource
        if ((reservedSource != null) && !command.sourceSettled) {
            val consumed = when (result) {
                is CaptureReadResult.Filled -> true
                is CaptureReadResult.Failed -> result.sourceConsumed
                CaptureReadResult.CutoffInert -> false
            }
            reservedSource.settle(consumed)
            command.sourceSettled = true
        }
        return result
    }

    private fun publishResult(result: CommandResult) {
        when (result) {
            is CommandResult.Open -> publishFact { factPort.onOpenReturned(result.result) }
            is CommandResult.Apply -> publishFact { factPort.onApplyReturned(result.result) }
            is CommandResult.Read -> publishFact { result.returnPort.onReadReturned(result.result) }
        }
    }

    private inline fun publishFact(action: () -> Unit) {
        try {
            action()
        } catch (failure: Exception) {
            try {
                factPort.onCaptureFailure(failure)
            } catch (_: Exception) {
            }
        }
    }

    private fun retireFailedCommand(command: Command, failure: Exception): CommandResult? {
        val sourceRestorable = renderer?.sourceRestorableAfterLastReadFailure != false
        retireOrGetOutcome(command) ?: return null
        return when (command) {
            is Command.Open -> CommandResult.Open(CaptureOpenResult.Failed(ScreenCaptureProblem.InternalFailure, failure))
            is Command.Apply -> CommandResult.Apply(
                CaptureApplyResult.Failed(
                    problem = ScreenCaptureProblem.InternalFailure,
                    cause = failure,
                    scope = CaptureFailureScope.OwnerInvalidated,
                ),
            )

            is Command.Read -> CommandResult.Read(
                returnPort = command.returnPort,
                result = settleReadResult(
                    command,
                    CaptureReadResult.Failed(
                        problem = ScreenCaptureProblem.InternalFailure,
                        cause = failure,
                        sourceConsumed = !sourceRestorable,
                        scope = CaptureFailureScope.OwnerInvalidated,
                    ),
                ),
            )

            Command.Retire -> null
        }
    }

    override fun onSourceAvailable(availability: SourceAvailability) {
        checkCaptureThread()
        if (!graphInvalidated && (retirement === RetirementState.Available) &&
            (availability === targetOwner?.sourceAvailability) && availability.markAvailable()
        ) {
            val identity = checkNotNull(targetIdentity)
            publishFact { factPort.onSourceAvailable(identity) }
        }
    }

    override fun onProjectionStopped(token: ProjectionOwner.Token) {
        val identity = projectionIdentity?.takeIf { it.names(this, token) } ?: return
        projectionOwner?.fenceCallbacks()
        publishFact { factPort.onProjectionStopped(identity) }
        retire()
    }

    override fun onCapturedContentResize(token: ProjectionOwner.Token, widthPx: Int, heightPx: Int) {
        val identity = projectionIdentity?.takeIf { it.names(this, token) } ?: return
        publishFact { factPort.onCapturedContentResize(identity, widthPx, heightPx) }
    }

    override fun onCapturedContentVisibilityChanged(token: ProjectionOwner.Token, isVisible: Boolean) {
        val identity = projectionIdentity?.takeIf { it.names(this, token) } ?: return
        publishFact { factPort.onCapturedContentVisibilityChanged(identity, isVisible) }
    }

    override fun onCallbackException(identity: CaptureCallbackIdentity, failure: Exception) {
        val isCurrent = when (identity) {
            is CaptureCallbackIdentity.Projection -> projectionIdentity?.names(this, identity.token) == true
            is CaptureCallbackIdentity.Target -> targetOwner?.sourceAvailability?.token === identity.source
        }
        if (isCurrent) publishFact { factPort.onCaptureFailure(failure) }
    }

    private fun requestCaptureThreadQuit() {
        if (captureThreadQuitAttempted) return
        captureThreadQuitAttempted = true
        try {
            captureThread.quitSafely()
        } catch (_: Exception) {
        }
    }

    private fun checkCaptureThread() {
        check(Looper.myLooper() === captureHandler.looper) { "Physical capture operation escaped Capture Handler" }
    }
}
