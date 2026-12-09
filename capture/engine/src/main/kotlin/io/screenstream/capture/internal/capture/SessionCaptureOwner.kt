package io.screenstream.capture.internal.capture

import android.media.projection.MediaProjection
import android.os.Build.VERSION_CODES
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.internal.runtime.ElapsedRealtimeClock
import io.screenstream.capture.internal.runtime.HandlerTaskPoster
import java.nio.ByteBuffer

/**
 * Owns one session's projection and graphics resources. [captureHandler] serializes their use and retirement.
 * [factPort] reports physical facts for Session to revalidate.
 *
 * Session bootstrap uses the main looper for [projectionCallbackHandler] so dispatched notifications can still
 * enter after unregister. Notifications carry the exact adopted registration. A stop notification fences later
 * projection callbacks, reports the stop, and requests Capture-lane retirement. A stop already admitted by the
 * callback fence can still be forwarded after clean physical retirement.
 *
 * Once [ProjectionOwner.SurfaceReplacementProof] identifies the candidate surface, Capture promotes the candidate
 * and its source identity and retains the old target for cleanup. [installedPlan] advances after display
 * configuration and any old-target cleanup succeed. Ambiguous attachments and unreturned operations keep every
 * possibly owned resource rooted until release is proved.
 *
 * An owner-invalidating Apply or Read closes further graph use and source admission before Capture reports its
 * result. A retirement request closes command admission. Entered work retains its resources until physical
 * settlement, and retirement is attempted once. [projectionStopCompletion] reports the local stop result or a
 * definite Retire rejection, whichever settles it first, separately from callback unregister, graphics cleanup, and
 * Capture thread exit.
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
) : ProjectionOwner.CallbackSink, TargetOwner.FrameSignalSink, CaptureCallbackBoundary {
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
            var sourceMayHaveBeenConsumed = false
        }

        data object Retire : Command
    }

    private sealed interface CommandResult {
        class Open(val result: CaptureOpenResult) : CommandResult
        class Apply(val result: CaptureApplyResult) : CommandResult
        class Read(val returnPort: CaptureReadReturnPort, val result: CaptureReadResult) : CommandResult
    }

    /**
     * Outcome of one Capture command submission. A submission that fails validation before reservation returns
     * [Rejected] with that exception without posting; its acknowledgement has no effect. After a retirement request, a
     * valid Open, Apply or Read submission returns [Rejected] without posting. A `false` post, or an ordinary poster
     * exception, returns [Rejected] only if Capture revokes the exact command before entry; [Rejected.cause] carries
     * that exception, if any. If entry already happened, the post returns [Accepted]. After settling the exact rejected
     * request or Read loan, or after attempting the shared stop completion for a Retire, the caller calls
     * [Rejected.acknowledgeSettlement]. Until then the revoked command blocks a new Capture thread quit claim.
     */
    internal sealed interface PostResult {
        data object Accepted : PostResult

        class Rejected(
            val cause: Exception?,
            private val onSettled: (() -> Unit)? = null,
        ) : PostResult {
            fun acknowledgeSettlement() {
                onSettled?.invoke()
            }
        }
    }

    private sealed interface RetirementState {
        data object NotStarted : RetirementState
        data object Entered : RetirementState
        class Returned(val outcome: RetirementOutcome) : RetirementState
    }

    private class RetirementOutcome(
        val cleanupFailure: Throwable?,
        val unsafeResidue: Throwable?,
    )

    private class CleanupAttempt<T>(val value: T?, val failure: Throwable?)

    private enum class PostState { Pending, Entered, Revoked }

    private inner class PostedCommand(private val command: Command) : Runnable {
        val isRetirement = command === Command.Retire
        var state = PostState.Pending

        override fun run() {
            val cutoff = synchronized(ownerGate) {
                val current = if (isRetirement) unresolvedRetirementPost else unresolvedWorkPost
                if ((current !== this) || (state !== PostState.Pending)) return
                state = PostState.Entered
                retirementRequested && !isRetirement
            }
            val result = if (cutoff) {
                when (command) {
                    is Command.Open -> {
                        // Open setup never enters, but the adopted projection still needs a retirement attempt.
                        check(activeCommand == null)
                        activeCommand = command
                        checkNotNull(retireOrGetOutcome(command))
                        activeCommand = null
                        CommandResult.Open(CaptureOpenResult.CutoffInert)
                    }

                    is Command.Apply -> CommandResult.Apply(CaptureApplyResult.CutoffInert)
                    is Command.Read -> CommandResult.Read(command.returnPort, settleReadReservation(command, CaptureReadResult.CutoffInert))
                    Command.Retire -> error("Retirement cannot be cutoff-inert")
                }
            } else {
                runCommand(command)
            }
            var shouldQuit = synchronized(ownerGate) {
                if (result != null) {
                    check(!commandResultPublicationPending)
                    commandResultPublicationPending = true
                }
                clearPostedRootLocked(this)
                claimCaptureThreadQuitLocked()
            }
            if (result != null) {
                publishResult(result)
                shouldQuit = synchronized(ownerGate) {
                    commandResultPublicationPending = false
                    claimCaptureThreadQuitLocked()
                }
            }
            if (shouldQuit) requestCaptureThreadQuit()
        }
    }

    private val ownerGate = Any()
    private var unresolvedWorkPost: PostedCommand? = null
    private var unresolvedRetirementPost: PostedCommand? = null
    private var commandResultPublicationPending = false
    private var openSubmissionAttempted = false
    private var retirementRequested = false
    private var captureThreadQuitAttempted = false

    @Volatile
    private var projectionOwner: ProjectionOwner? = null

    @Volatile
    private var projectionIdentity: CaptureProjectionIdentity? = null

    @Volatile
    private var adoptedProjectionIdentity: CaptureProjectionIdentity? = null

    private var eglOwner: EglOwner? = null
    private var currentTargetOwner: TargetOwner? = null
    private var currentSourceIdentity: CaptureSourceIdentity? = null
    private var targetCandidate: TargetOwner? = null
    private var candidateSourceIdentity: CaptureSourceIdentity? = null
    private var candidateMayBeAttached = false
    private var retiringTarget: TargetOwner? = null
    private var renderer: GLRenderer? = null
    private var installedPlan: CapturePlan? = null
    private var graphInvalidated = false
    private var retirement: RetirementState = RetirementState.NotStarted
    private var activeCommand: Command? = null

    /** Takes physical projection ownership once, before an Open submission. Platform setup happens on the Capture lane. */
    internal fun adoptProjection(mediaProjection: MediaProjection): CaptureProjectionIdentity = synchronized(ownerGate) {
        check((projectionOwner == null) && (adoptedProjectionIdentity == null)) { "Capture projection was already adopted" }
        check(!openSubmissionAttempted) { "Capture open was already submitted" }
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
        val identity = CaptureProjectionIdentity(this, projection.token)
        projectionIdentity = identity
        adoptedProjectionIdentity = identity
        identity
    }

    /**
     * Makes the one Open submission attempt for this owner. [SessionCaptureFactPort.onOpenReturned] reports the
     * physical result or pre-entry cutoff. The handler can process the command before this call returns.
     */
    internal fun postOpen(plan: CapturePlan): PostResult = postWork(Command.Open(plan))

    /** Posts a plan change. [SessionCaptureFactPort.onApplyReturned] reports its outcome. */
    internal fun postApply(plan: CapturePlan): PostResult = postWork(Command.Apply(plan))

    /**
     * Before posting, reject a carrier unless it is direct and writable, with position zero and limit equal to
     * capacity. At Capture entry the carrier must expose the exact RGBA range, the plan must be the installed instance,
     * and the source identity must match the current target with a read opportunity. Keep [writableCarrier] exclusively
     * loaned until definite dispatch rejection or return through [returnPort]. Pre-entry cutoff leaves the carrier
     * untouched.
     */
    internal fun postRead(
        plan: CapturePlan,
        sourceIdentity: CaptureSourceIdentity,
        writableCarrier: ByteBuffer,
        returnPort: CaptureReadReturnPort,
    ): PostResult {
        if (!writableCarrier.isDirect || writableCarrier.isReadOnly ||
            writableCarrier.position() != 0 || writableCarrier.limit() != writableCarrier.capacity()
        ) {
            return PostResult.Rejected(IllegalArgumentException("Invalid Capture Read carrier"))
        }
        return postWork(Command.Read(plan, sourceIdentity, writableCarrier, returnPort))
    }

    /**
     * Closes ordinary command admission. A Retire post is attempted at most once, and not at all if physical
     * retirement has already returned. A definite pre-entry rejection attempts to complete [projectionStopCompletion]
     * exceptionally. Capture acknowledges the rejection when that call returns, or after an ordinary exception if the
     * result is already final. An ordinary exception that leaves the result pending propagates without
     * acknowledgement. Entered ordinary work settles before the physical retirement turn can run. A cutoff Open or
     * command failure can already have settled projection stop inline.
     */
    internal fun requestRetirement() {
        val posted: PostedCommand?
        val shouldQuit = synchronized(ownerGate) {
            if (retirementRequested) return
            retirementRequested = true
            posted = if (retirement is RetirementState.Returned) null else PostedCommand(Command.Retire)
            unresolvedRetirementPost = posted
            claimCaptureThreadQuitLocked()
        }
        if (shouldQuit) requestCaptureThreadQuit()
        if (posted == null) return
        val result = submitPostedCommand(posted)
        if (result is PostResult.Rejected) {
            try {
                projectionStopCompletion.completeExceptionally(result.cause ?: CapturePhysicalException("Capture retirement dispatch was rejected"))
            } catch (failure: Exception) {
                if (!projectionStopCompletion.isCompleted) throw failure
            }
            result.acknowledgeSettlement()
        }
    }

    private fun postWork(command: Command): PostResult {
        val posted = synchronized(ownerGate) {
            val opening = command is Command.Open
            if (opening && openSubmissionAttempted) {
                return PostResult.Rejected(IllegalStateException("Capture open was already submitted"))
            }
            if (retirementRequested) return PostResult.Rejected(cause = null)
            if (opening && projectionOwner == null) {
                return PostResult.Rejected(IllegalStateException("Capture projection was not adopted"))
            }
            if (unresolvedWorkPost != null) {
                return PostResult.Rejected(IllegalStateException("Capture command already unresolved"))
            }
            val reserved = PostedCommand(command)
            if (opening) openSubmissionAttempted = true
            unresolvedWorkPost = reserved
            reserved
        }
        return submitPostedCommand(posted)
    }

    private fun submitPostedCommand(posted: PostedCommand): PostResult {
        // A false post rules out entry. An ordinary exception races the runnable’s entry claim.
        val accepted = try {
            handlerTaskPoster.post(captureHandler, posted)
        } catch (failure: Exception) {
            return revokeUnenteredPost(posted, failure) ?: PostResult.Accepted
        }
        if (accepted) return PostResult.Accepted
        return checkNotNull(revokeUnenteredPost(posted, cause = null))
    }

    private fun revokeUnenteredPost(posted: PostedCommand, cause: Exception?): PostResult.Rejected? {
        synchronized(ownerGate) {
            if (posted.state === PostState.Entered) return null
            check(posted.state === PostState.Pending)
            posted.state = PostState.Revoked
        }
        return PostResult.Rejected(cause) { settleRejectedPost(posted) }
    }

    private fun settleRejectedPost(posted: PostedCommand) {
        val shouldQuit = synchronized(ownerGate) {
            check(posted.state === PostState.Revoked)
            clearPostedRootLocked(posted)
            claimCaptureThreadQuitLocked()
        }
        if (shouldQuit) requestCaptureThreadQuit()
    }

    private fun clearPostedRootLocked(posted: PostedCommand) {
        if (posted.isRetirement) {
            check(unresolvedRetirementPost === posted)
            unresolvedRetirementPost = null
        } else {
            check(unresolvedWorkPost === posted)
            unresolvedWorkPost = null
        }
    }

    private fun runCommand(command: Command): CommandResult? {
        check(activeCommand == null)
        activeCommand = command
        val result = try {
            when (command) {
                is Command.Open -> CommandResult.Open(executeOpen(command))
                is Command.Apply -> CommandResult.Apply(executeApply(command))
                is Command.Read -> CommandResult.Read(command.returnPort, settleReadReservation(command, executeRead(command)))
                Command.Retire -> {
                    checkCaptureThread()
                    retireOrGetOutcome(command)
                    null
                }
            }
        } catch (failure: Exception) {
            retireAfterCommandFailure(command, failure)
        }
        val failureScope = when (result) {
            is CommandResult.Apply -> (result.result as? CaptureApplyResult.Failed)?.scope
            is CommandResult.Read -> (result.result as? CaptureReadResult.Failed)?.scope
            is CommandResult.Open, null -> null
        }
        if ((installedPlan != null) && (failureScope == CaptureFailureScope.OwnerInvalidated)) {
            graphInvalidated = true
        }
        activeCommand = null
        return result
    }

    private fun executeOpen(command: Command.Open): CaptureOpenResult {
        checkCaptureThread()
        if ((projectionOwner == null) || (installedPlan != null) || (retirement !== RetirementState.NotStarted)) {
            return CaptureOpenResult.Failed(
                problem = ScreenCaptureProblem.InternalFailure,
                cause = CapturePhysicalException("Capture is not available for an entered open"),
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
            egl.checkTargetAndOutputLimits(command.plan)
            val target = TargetOwner(
                captureHandler = captureHandler,
                eglOwner = egl,
                frameSignalSink = this,
                callbackBoundary = this,
                expectedProjectionToken = projection.token,
                platformSdkInt = platformSdkInt,
                platform = targetPlatform,
            )
            currentTargetOwner = target
            currentSourceIdentity = CaptureSourceIdentity(this, target.sourceAvailability)
            target.open(command.plan)
            target.installListener()
            val glRenderer = GLRenderer(egl, target, fragmentPrecision, readbackClock, platformSdkInt)
            renderer = glRenderer
            glRenderer.open(command.plan)
            if (synchronized(ownerGate) { retirementRequested }) {
                checkNotNull(retireOrGetOutcome(command))
                return CaptureOpenResult.CutoffInert
            }
            when (
                val creation = projection.createVirtualDisplay(target.targetWidthPx, target.targetHeightPx, command.plan.densityDpi)
            ) {
                ProjectionOwner.VirtualDisplayCreationResult.Created -> Unit
                ProjectionOwner.VirtualDisplayCreationResult.ReturnedNull -> throw CaptureBoundaryFailure(
                    problem = ScreenCaptureProblem.CaptureUnavailable,
                    physicalCause = CapturePhysicalException("MediaProjection.createVirtualDisplay returned null"),
                )

                is ProjectionOwner.VirtualDisplayCreationResult.Failed -> throw CaptureBoundaryFailure(creation.problem, creation.cause)
            }
            when (val attachment = projection.attachInitialSurface(target.producerSurface)) {
                is ProjectionOwner.ProjectionOperationResult.Failure -> throw CaptureBoundaryFailure(attachment.problem, attachment.cause)
                ProjectionOwner.ProjectionOperationResult.Success -> Unit
            }
            installedPlan = command.plan
            return CaptureOpenResult.Opened(
                plan = command.plan,
                sourceIdentity = checkNotNull(currentSourceIdentity),
                projectionIdentity = checkNotNull(projectionIdentity),
            )
        } catch (failure: CaptureBoundaryFailure) {
            val primary = failure.physicalCause
            val outcome = checkNotNull(retireOrGetOutcome(command))
            val retirementFailure = outcome.cleanupFailure ?: outcome.unsafeResidue
            val problem = if (retirementFailure == null) failure.problem else ScreenCaptureProblem.InternalFailure
            return CaptureOpenResult.Failed(
                problem = problem,
                cause = primary,
                retirementFailure = retirementFailure?.takeUnless { it === primary },
            )
        } catch (failure: Exception) {
            retireOrGetOutcome(command)
            return CaptureOpenResult.Failed(ScreenCaptureProblem.InternalFailure, failure)
        }
    }

    private fun executeApply(command: Command.Apply): CaptureApplyResult {
        checkCaptureThread()
        val oldPlan = installedPlan
        val oldTarget = currentTargetOwner
        val projection = projectionOwner
        val egl = eglOwner
        val glRenderer = renderer
        if (graphInvalidated || (retirement !== RetirementState.NotStarted) || (oldPlan == null) ||
            (oldTarget == null) || (projection == null) || (egl == null) || (glRenderer == null)
        ) {
            val problem = if (graphInvalidated && (oldPlan != null)) {
                ScreenCaptureProblem.InternalFailure
            } else {
                ScreenCaptureProblem.CaptureUnavailable
            }
            return CaptureApplyResult.Failed(
                problem = problem,
                cause = CapturePhysicalException("Capture is not available for an entered apply"),
                scope = CaptureFailureScope.OwnerInvalidated,
            )
        }
        try {
            egl.checkTargetAndOutputLimits(command.plan)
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
            val sourceDimensionsChanged = (oldPlan.sourceWidthPx != newPlan.sourceWidthPx) ||
                    (oldPlan.sourceHeightPx != newPlan.sourceHeightPx)
            val requiresTargetReplacement = sourceDimensionsChanged || when (newPlan.targetMode) {
                CaptureTargetMode.Full -> oldTarget.targetMode != CaptureTargetMode.Full
                CaptureTargetMode.Downscaled -> (oldTarget.targetMode != CaptureTargetMode.Downscaled) ||
                        (oldTarget.targetWidthPx < newPlan.minimumTargetWidthPx) ||
                        (oldTarget.targetHeightPx < newPlan.minimumTargetHeightPx)
            }
            if (!requiresTargetReplacement) {
                glRenderer.applyAfterPreflight(newPlan)
                when (val resize = projection.configureDisplayIfChanged(oldTarget.targetWidthPx, oldTarget.targetHeightPx, newPlan.densityDpi)) {
                    is ProjectionOwner.ProjectionOperationResult.Failure -> throw CaptureBoundaryFailure(resize.problem, resize.cause)
                    ProjectionOwner.ProjectionOperationResult.Success -> Unit
                }
                installedPlan = command.plan
                return CaptureApplyResult.Applied(command.plan, checkNotNull(currentSourceIdentity))
            }

            check((targetCandidate == null) && (retiringTarget == null))
            val replacement = TargetOwner(
                captureHandler = captureHandler,
                eglOwner = egl,
                frameSignalSink = this,
                callbackBoundary = this,
                expectedProjectionToken = projection.token,
                platformSdkInt = platformSdkInt,
                platform = targetPlatform,
            )
            targetCandidate = replacement
            candidateSourceIdentity = CaptureSourceIdentity(this, replacement.sourceAvailability)
            candidateMayBeAttached = false
            try {
                replacement.open(newPlan)
            } catch (failure: CaptureBoundaryFailure) {
                val primaryInvalidatedEgl = !egl.isHealthy
                val rollback = replacement.rollbackUnattached()
                if (rollback.residue == null) {
                    targetCandidate = null
                    candidateSourceIdentity = null
                    candidateMayBeAttached = false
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
                    candidateSourceIdentity = null
                    candidateMayBeAttached = false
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
            candidateMayBeAttached = true
            val replacementOutcome = projection.replaceSurface(oldTarget.producerSurface, replacement.producerSurface)
            replacementOutcome.failure?.let { throw CaptureBoundaryFailure(ScreenCaptureProblem.InternalFailure, it) }
            val surfaceReplacementProof = checkNotNull(replacementOutcome.proof)
            check(surfaceReplacementProof.namesNew(replacement.producerSurface))
            oldTarget.recordSurfaceReplacement(surfaceReplacementProof)

            targetCandidate = null
            candidateMayBeAttached = false
            currentTargetOwner = replacement
            currentSourceIdentity = checkNotNull(candidateSourceIdentity)
            candidateSourceIdentity = null
            retiringTarget = oldTarget
            glRenderer.replaceTarget(replacement)

            // Select the new consumer before resize so retirement knows which Target is current if resize fails
            // or remains in flight.
            when (val resize = projection.configureDisplayIfChanged(replacement.targetWidthPx, replacement.targetHeightPx, newPlan.densityDpi)) {
                is ProjectionOwner.ProjectionOperationResult.Failure -> throw CaptureBoundaryFailure(resize.problem, resize.cause)
                ProjectionOwner.ProjectionOperationResult.Success -> Unit
            }
            val oldTargetRetirement = oldTarget.releaseAfterReplacement(listenerRemoval.proof)
            if (oldTargetRetirement.residue == null) retiringTarget = null
            (oldTargetRetirement.cleanupFailure ?: oldTargetRetirement.residue)?.let { retirementFailure ->
                return CaptureApplyResult.Failed(
                    problem = ScreenCaptureProblem.InternalFailure,
                    cause = retirementFailure,
                    scope = CaptureFailureScope.OwnerInvalidated,
                )
            }
            installedPlan = newPlan
            return CaptureApplyResult.Applied(command.plan, checkNotNull(currentSourceIdentity))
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

    private fun executeRead(command: Command.Read): CaptureReadResult {
        checkCaptureThread()
        val target = currentTargetOwner
        val glRenderer = renderer
        val currentPlan = installedPlan
        val egl = eglOwner
        if (graphInvalidated || (retirement !== RetirementState.NotStarted) || (target == null) ||
            (glRenderer == null) || (currentPlan == null) || (egl == null)
        ) {
            return CaptureReadResult.Failed(
                problem = ScreenCaptureProblem.InternalFailure,
                cause = CapturePhysicalException("Capture is not available for an entered read"),
                sourceMayHaveBeenConsumed = false,
                scope = CaptureFailureScope.OwnerInvalidated,
            )
        }
        val source = target.sourceAvailability
        val matchesInstalledSource = (command.plan === currentPlan) && command.sourceIdentity.names(this, source)
        if (!matchesInstalledSource || !command.writableCarrier.isExactWritableRgbaCarrier(currentPlan.rgbaCarrierByteCount)) {
            val scope = egl.failureScope()
            return CaptureReadResult.Failed(
                problem = ScreenCaptureProblem.InternalFailure,
                cause = CapturePhysicalException("Entered Capture read does not match the installed plan/source owner"),
                sourceMayHaveBeenConsumed = false,
                scope = scope,
                sourceOpportunityAvailable = matchesInstalledSource && (scope == CaptureFailureScope.OperationLocal) && source.isAvailable,
            )
        }
        if (!source.tryReserve()) {
            return CaptureReadResult.Failed(
                problem = ScreenCaptureProblem.InternalFailure,
                cause = CapturePhysicalException("Entered Capture read has no available source opportunity"),
                sourceMayHaveBeenConsumed = false,
                scope = egl.failureScope(),
            )
        }
        command.reservedSource = source
        return try {
            val readbackDurationNanos = glRenderer.readFrameInto(command.writableCarrier)
            CaptureReadResult.Filled(readbackDurationNanos)
        } catch (failure: CaptureBoundaryFailure) {
            val sourceMayHaveBeenConsumed = !glRenderer.canRestoreSourceOpportunityAfterReadFailure
            val scope = egl.failureScope()
            CaptureReadResult.Failed(
                problem = failure.problem,
                cause = failure.physicalCause,
                sourceMayHaveBeenConsumed = sourceMayHaveBeenConsumed,
                scope = scope,
                sourceOpportunityAvailable = !sourceMayHaveBeenConsumed && (scope == CaptureFailureScope.OperationLocal),
            )
        } catch (failure: Exception) {
            CaptureReadResult.Failed(
                problem = ScreenCaptureProblem.InternalFailure,
                cause = failure,
                sourceMayHaveBeenConsumed = !glRenderer.canRestoreSourceOpportunityAfterReadFailure,
                scope = CaptureFailureScope.OwnerInvalidated,
            )
        }
    }

    private fun retireOrGetOutcome(command: Command): RetirementOutcome? =
        when (val current = retirement) {
            RetirementState.NotStarted -> {
                val outcome = retirePhysical(command)
                val shouldQuit = synchronized(ownerGate) {
                    retirement = RetirementState.Returned(outcome)
                    claimCaptureThreadQuitLocked()
                }
                if (shouldQuit) requestCaptureThreadQuit()
                outcome
            }

            RetirementState.Entered -> null
            is RetirementState.Returned -> current.outcome
        }

    private fun retirePhysical(command: Command): RetirementOutcome {
        checkCaptureThread()
        check(activeCommand === command)
        check(retirement === RetirementState.NotStarted)
        synchronized(ownerGate) { retirement = RetirementState.Entered }
        val projection = projectionOwner
        val currentTarget = currentTargetOwner
        val currentTargetKnownUnattached = projection?.mayHaveAttachedSurface == false
        val candidate = targetCandidate
        val oldTarget = retiringTarget

        fun retireDisplay() = attemptCleanup { projection?.retireDisplay(currentTarget?.retirementSurface) }

        projection?.fenceCallbacks()
        val earlyDisplayRetirement = if ((platformSdkInt < VERSION_CODES.UPSIDE_DOWN_CAKE) && (projection?.hasVirtualDisplay == true)) {
            retireDisplay()
        } else {
            null
        }
        val projectionRetirement = attemptCleanup { projection?.stopProjectionAndUnregisterCallback() }

        val currentListenerRemoval = attemptCleanup { currentTarget?.fenceAndRemoveListener() }
        val candidateListenerRemoval = attemptCleanup { candidate?.fenceAndRemoveListener() }
        val oldListenerRemoval = attemptCleanup { oldTarget?.fenceAndRemoveListener() }
        val displayRetirement = earlyDisplayRetirement ?: retireDisplay()
        val rendererRetirement = attemptCleanup { renderer?.close() }

        val currentRetirement = attemptCleanup {
            currentTarget?.let { target ->
                val releaseProof = displayRetirement.value?.releaseProof
                val listenerProof = currentListenerRemoval.value?.proof
                when {
                    currentTargetKnownUnattached -> target.releaseKnownUnattached(listenerProof)
                    releaseProof != null -> target.releaseAfterDisplayRelease(listenerProof, releaseProof)
                    else -> target.releaseAfterDisplayDetach(listenerProof, displayRetirement.value?.detachProof)
                }
            }
        }
        val candidateRetirement = attemptCleanup {
            candidate?.let { target ->
                if (!candidateMayBeAttached) {
                    target.releaseKnownUnattached(candidateListenerRemoval.value?.proof)
                } else {
                    target.releaseAfterDisplayRelease(candidateListenerRemoval.value?.proof, displayRetirement.value?.releaseProof)
                }
            }
        }
        val oldTargetRetirement = attemptCleanup {
            oldTarget?.releaseAfterReplacement(oldListenerRemoval.value?.proof, displayRetirement.value?.releaseProof)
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
        val rendererNamesRetired = namespaceDestroyedProof?.let { renderer?.retireGLNamesAfterContextDestroyed(it) } == true
        val currentTargetNameRetired = namespaceDestroyedProof?.let { currentTarget?.retireOesTextureNameAfterContextDestroyed(it) } == true
        val candidateTargetNameRetired = namespaceDestroyedProof?.let { candidate?.retireOesTextureNameAfterContextDestroyed(it) } == true
        val oldTargetNameRetired = namespaceDestroyedProof?.let { oldTarget?.retireOesTextureNameAfterContextDestroyed(it) } == true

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

        val rendererResidue = rendererRetirement.failure ?: remainingResidue(
            residue = rendererRetirement.value?.residue,
            glNameResidue = rendererRetirement.value?.glNameResidue,
            glNamesRetired = rendererNamesRetired,
            proof = namespaceDestroyedProof,
        )
        val currentResidue = currentRetirement.failure ?: remainingResidue(
            residue = currentRetirement.value?.residue,
            glNameResidue = currentRetirement.value?.glNameResidue,
            glNamesRetired = currentTargetNameRetired,
            proof = namespaceDestroyedProof,
        )
        val candidateResidue = candidateRetirement.failure ?: remainingResidue(
            residue = candidateRetirement.value?.residue,
            glNameResidue = candidateRetirement.value?.glNameResidue,
            glNamesRetired = candidateTargetNameRetired,
            proof = namespaceDestroyedProof,
        )
        val oldResidue = oldTargetRetirement.failure ?: remainingResidue(
            residue = oldTargetRetirement.value?.residue,
            glNameResidue = oldTargetRetirement.value?.glNameResidue,
            glNamesRetired = oldTargetNameRetired,
            proof = namespaceDestroyedProof,
        )

        var unsafeResidue = displayRetirement.failure ?: displayRetirement.value?.residue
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
            currentTargetOwner = null
            currentSourceIdentity = null
            targetCandidate = null
            candidateSourceIdentity = null
            candidateMayBeAttached = false
            retiringTarget = null
            renderer = null
            eglOwner = null
            installedPlan = null
        }

        return RetirementOutcome(
            cleanupFailure = cleanupFailure,
            unsafeResidue = unsafeResidue,
        )
    }

    private inline fun <T> attemptCleanup(action: () -> T?): CleanupAttempt<T> = try {
        CleanupAttempt(action(), null)
    } catch (failure: Exception) {
        CleanupAttempt(null, failure)
    }

    private fun EglOwner.failureScope(): CaptureFailureScope =
        if (isHealthy) CaptureFailureScope.OperationLocal else CaptureFailureScope.OwnerInvalidated

    private fun remainingResidue(
        residue: Throwable?,
        glNameResidue: EglOwner.GLNameResidue?,
        glNamesRetired: Boolean,
        proof: EglOwner.GLNamespaceDestroyedProof?,
    ): Throwable? = if (glNamesRetired && (glNameResidue != null) && (proof?.retires(glNameResidue) == true)) {
        null
    } else {
        residue
    }

    private fun settleReadReservation(command: Command.Read, result: CaptureReadResult): CaptureReadResult {
        val reservedSource = command.reservedSource ?: return result
        command.sourceMayHaveBeenConsumed = when (result) {
            is CaptureReadResult.Filled -> true
            is CaptureReadResult.Failed -> result.sourceMayHaveBeenConsumed
            CaptureReadResult.CutoffInert -> false
        }
        command.reservedSource = null
        return try {
            reservedSource.settleReservation(command.sourceMayHaveBeenConsumed)
            result
        } catch (failure: Exception) {
            retireOrGetOutcome(command)
            val readFailure = result as? CaptureReadResult.Failed
            CaptureReadResult.Failed(
                problem = readFailure?.problem ?: ScreenCaptureProblem.InternalFailure,
                cause = readFailure?.cause ?: failure,
                sourceMayHaveBeenConsumed = command.sourceMayHaveBeenConsumed,
                scope = CaptureFailureScope.OwnerInvalidated,
                sourceOpportunityAvailable = false,
            )
        }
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
                factPort.onCaptureNotificationException(failure)
            } catch (_: Exception) {
            }
        }
    }

    private fun retireAfterCommandFailure(command: Command, failure: Exception): CommandResult? {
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
                result = CaptureReadResult.Failed(
                    problem = ScreenCaptureProblem.InternalFailure,
                    cause = failure,
                    sourceMayHaveBeenConsumed = command.sourceMayHaveBeenConsumed,
                    scope = CaptureFailureScope.OwnerInvalidated,
                ),
            )

            Command.Retire -> null
        }
    }

    /**
     * Reports a new source opportunity for the current Target while the installed graph is usable. An
     * owner-invalidating Apply or Read, or entry to physical retirement, closes source admission.
     */
    override fun onFrameSignal(availability: SourceAvailability) {
        checkCaptureThread()
        if (!graphInvalidated && (retirement === RetirementState.NotStarted) &&
            (availability === currentTargetOwner?.sourceAvailability) && availability.markAvailable()
        ) {
            val identity = checkNotNull(currentSourceIdentity)
            publishFact { factPort.onSourceAvailable(identity) }
        }
    }

    override fun onProjectionStopped(token: ProjectionOwner.Token) {
        val identity = adoptedProjectionIdentity?.takeIf { it.names(this, token) } ?: return
        projectionOwner?.fenceCallbacks()
        publishFact { factPort.onProjectionStopped(identity) }
        requestRetirement()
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
            is CaptureCallbackIdentity.Projection -> projectionIdentity?.names(this, identity.projectionToken) == true
            is CaptureCallbackIdentity.Target -> currentTargetOwner?.sourceAvailability?.token === identity.sourceToken
        }
        if (isCurrent) publishFact { factPort.onCaptureNotificationException(failure) }
    }

    private fun claimCaptureThreadQuitLocked(): Boolean {
        if (!retirementRequested || captureThreadQuitAttempted || (retirement !is RetirementState.Returned) ||
            (unresolvedWorkPost != null) || commandResultPublicationPending || (unresolvedRetirementPost?.state === PostState.Revoked)
        ) {
            return false
        }
        captureThreadQuitAttempted = true
        return true
    }

    private fun requestCaptureThreadQuit() {
        try {
            captureThread.quitSafely()
        } catch (_: Exception) {
        }
    }

    private fun checkCaptureThread() {
        check(Looper.myLooper() === captureHandler.looper) { "Physical capture operation escaped Capture Handler" }
    }
}
