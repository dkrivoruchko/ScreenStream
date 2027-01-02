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
internal class CaptureOwner(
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
    private enum class PostState { Pending, Entered, Revoked }

    private sealed class Command(private val owner: CaptureOwner) : Runnable {
        var state = PostState.Pending

        final override fun run() = owner.runPostedCommand(this)

        class Open(owner: CaptureOwner, val plan: CapturePlan) : Command(owner)
        class Apply(owner: CaptureOwner, val plan: CapturePlan) : Command(owner)

        class Read(
            owner: CaptureOwner,
            val plan: CapturePlan,
            val sourceIdentity: CaptureSourceIdentity,
            val readbackBuffer: ByteBuffer,
            val returnPort: CaptureReadReturnPort,
        ) : Command(owner) {
            var reservedSource: SourceAvailability? = null
            var sourceMayHaveBeenConsumed = false
        }

        class Retire(owner: CaptureOwner) : Command(owner)
    }

    private sealed interface CommandResult {
        class Open(val result: CaptureOpenResult) : CommandResult
        class Apply(val result: CaptureApplyResult) : CommandResult
        class Read(val returnPort: CaptureReadReturnPort, val result: CaptureReadResult) : CommandResult
    }

    private class TargetBinding(owner: CaptureOwner, val target: TargetOwner) {
        val sourceIdentity = CaptureSourceIdentity(owner, target.sourceAvailability)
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

    private class CleanupAttempt<T>(val value: T?, val thrownFailure: Throwable?)

    private val ownerGate = Any()
    private var unresolvedWorkCommand: Command? = null
    private var unresolvedRetireCommand: Command.Retire? = null
    private var resultDeliveryPending = false
    private var openSubmissionAttempted = false
    private var retirementRequested = false
    private var captureThreadQuitClaimed = false

    @Volatile
    private var projectionOwner: ProjectionOwner? = null

    @Volatile
    private var ownedProjectionIdentity: CaptureProjectionIdentity? = null

    @Volatile
    private var adoptedProjectionIdentity: CaptureProjectionIdentity? = null

    private var eglOwner: EglOwner? = null
    private var currentTargetBinding: TargetBinding? = null
    private var candidateTargetBinding: TargetBinding? = null
    private var candidateMayBeAttached = false
    private var retiringTarget: TargetOwner? = null
    private var renderer: GlesRenderer? = null
    private var installedPlan: CapturePlan? = null
    private var graphInvalidated = false
    private var retirementState: RetirementState = RetirementState.NotStarted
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
        ownedProjectionIdentity = identity
        adoptedProjectionIdentity = identity
        identity
    }

    /**
     * Makes the one Open submission attempt for this owner. [SessionCaptureFactPort.onOpenReturned] reports the
     * physical result or pre-entry cutoff. The handler can process the command before this call returns.
     */
    internal fun postOpen(plan: CapturePlan): CapturePostResult = postWork(Command.Open(this, plan))

    /** Posts a plan change. [SessionCaptureFactPort.onApplyReturned] reports its outcome. */
    internal fun postApply(plan: CapturePlan): CapturePostResult = postWork(Command.Apply(this, plan))

    /**
     * Before posting, reject a buffer unless it is direct and writable, with position zero and limit equal to
     * capacity. At Capture entry the buffer must expose the exact RGBA range, the plan must be the installed instance,
     * and the source identity must match the current target with a read opportunity. Keep [readbackBuffer] exclusively
     * loaned until definite dispatch rejection or return through [returnPort]. Pre-entry cutoff leaves the buffer
     * untouched.
     */
    internal fun postRead(
        plan: CapturePlan,
        sourceIdentity: CaptureSourceIdentity,
        readbackBuffer: ByteBuffer,
        returnPort: CaptureReadReturnPort,
    ): CapturePostResult {
        if (!readbackBuffer.isDirect || readbackBuffer.isReadOnly ||
            readbackBuffer.position() != 0 || readbackBuffer.limit() != readbackBuffer.capacity()
        ) {
            return CapturePostResult.Rejected(IllegalArgumentException("Invalid Capture Read carrier"))
        }
        return postWork(Command.Read(this, plan, sourceIdentity, readbackBuffer, returnPort))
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
        val retireCommand: Command.Retire?
        val shouldQuit = synchronized(ownerGate) {
            if (retirementRequested) return
            retirementRequested = true
            retireCommand = if (retirementState is RetirementState.Returned) null else Command.Retire(this)
            unresolvedRetireCommand = retireCommand
            claimCaptureThreadQuitLocked()
        }
        if (shouldQuit) requestCaptureThreadQuit()
        if (retireCommand == null) return
        val result = postReservedCommand(retireCommand)
        if (result is CapturePostResult.Rejected) {
            projectionStopCompletion.completeExceptionally(result.cause ?: CapturePhysicalException("Capture retirement dispatch was rejected"))
            result.acknowledgeSettlement()
        }
    }

    private fun postWork(command: Command): CapturePostResult {
        synchronized(ownerGate) {
            val isOpenCommand = command is Command.Open
            if (isOpenCommand && openSubmissionAttempted) {
                return CapturePostResult.Rejected(IllegalStateException("Capture open was already submitted"))
            }
            if (retirementRequested) return CapturePostResult.Rejected(cause = null)
            if (isOpenCommand && projectionOwner == null) {
                return CapturePostResult.Rejected(IllegalStateException("Capture projection was not adopted"))
            }
            if (unresolvedWorkCommand != null) {
                return CapturePostResult.Rejected(IllegalStateException("Capture command already unresolved"))
            }
            if (isOpenCommand) openSubmissionAttempted = true
            unresolvedWorkCommand = command
        }
        return postReservedCommand(command)
    }

    private fun postReservedCommand(command: Command): CapturePostResult {
        // A false post rules out entry. An ordinary exception races the runnable’s entry claim.
        val accepted = try {
            handlerTaskPoster.post(captureHandler, command)
        } catch (failure: Exception) {
            return revokeUnenteredPost(command, failure) ?: CapturePostResult.Accepted
        }
        if (accepted) return CapturePostResult.Accepted
        return checkNotNull(revokeUnenteredPost(command, cause = null))
    }

    private fun revokeUnenteredPost(command: Command, cause: Exception?): CapturePostResult.Rejected? {
        synchronized(ownerGate) {
            if (command.state === PostState.Entered) return null
            check(command.state === PostState.Pending)
            command.state = PostState.Revoked
        }
        return CapturePostResult.Rejected(cause) { settleRejectedPost(command) }
    }

    private fun settleRejectedPost(command: Command) {
        val shouldQuit = synchronized(ownerGate) {
            check(command.state === PostState.Revoked)
            clearCommandSlotLocked(command)
            claimCaptureThreadQuitLocked()
        }
        if (shouldQuit) requestCaptureThreadQuit()
    }

    private fun clearCommandSlotLocked(command: Command) {
        if (command is Command.Retire) {
            check(unresolvedRetireCommand === command)
            unresolvedRetireCommand = null
        } else {
            check(unresolvedWorkCommand === command)
            unresolvedWorkCommand = null
        }
    }

    private fun runPostedCommand(command: Command) {
        val cutoff = synchronized(ownerGate) {
            val isRetirement = command is Command.Retire
            val current = if (isRetirement) unresolvedRetireCommand else unresolvedWorkCommand
            if ((current !== command) || (command.state !== PostState.Pending)) return
            command.state = PostState.Entered
            retirementRequested && !isRetirement
        }
        val commandResult = if (cutoff) {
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
                is Command.Retire -> error("Retirement cannot be cutoff-inert")
            }
        } else {
            runCommand(command)
        }
        var shouldQuit = synchronized(ownerGate) {
            if (commandResult != null) {
                check(!resultDeliveryPending)
                resultDeliveryPending = true
            }
            clearCommandSlotLocked(command)
            claimCaptureThreadQuitLocked()
        }
        if (commandResult != null) {
            publishResult(commandResult)
            shouldQuit = synchronized(ownerGate) {
                resultDeliveryPending = false
                claimCaptureThreadQuitLocked()
            }
        }
        if (shouldQuit) requestCaptureThreadQuit()
    }

    private fun runCommand(command: Command): CommandResult? {
        check(activeCommand == null)
        activeCommand = command
        val commandResult = try {
            when (command) {
                is Command.Open -> CommandResult.Open(executeOpen(command))
                is Command.Apply -> CommandResult.Apply(executeApply(command))
                is Command.Read -> CommandResult.Read(command.returnPort, settleReadReservation(command, executeRead(command)))
                is Command.Retire -> {
                    checkCaptureThread()
                    retireOrGetOutcome(command)
                    null
                }
            }
        } catch (failure: Exception) {
            retireAfterCommandFailure(command, failure)
        }
        val failureScope = when (commandResult) {
            is CommandResult.Apply -> (commandResult.result as? CaptureApplyResult.Failed)?.scope
            is CommandResult.Read -> (commandResult.result as? CaptureReadResult.Failed)?.scope
            is CommandResult.Open, null -> null
        }
        if ((installedPlan != null) && (failureScope == CaptureFailureScope.OwnerInvalidated)) {
            graphInvalidated = true
        }
        activeCommand = null
        return commandResult
    }

    private fun executeOpen(command: Command.Open): CaptureOpenResult {
        checkCaptureThread()
        if ((projectionOwner == null) || (installedPlan != null) || (retirementState !== RetirementState.NotStarted)) {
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
            val binding = createTargetBinding(egl, projection)
            currentTargetBinding = binding
            val target = binding.target
            target.open(command.plan)
            target.installListener()
            val glRenderer = GlesRenderer(egl, target, fragmentPrecision, readbackClock, platformSdkInt)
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
                    problem = ScreenCaptureProblem.VirtualDisplayUnavailable,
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
                sourceIdentity = binding.sourceIdentity,
                projectionIdentity = checkNotNull(ownedProjectionIdentity),
            )
        } catch (failure: CaptureBoundaryFailure) {
            val outcome = checkNotNull(retireOrGetOutcome(command))
            return outcome.openFailure(failure.problem, failure.physicalCause)
        } catch (failure: Exception) {
            val outcome = checkNotNull(retireOrGetOutcome(command))
            return outcome.openFailure(ScreenCaptureProblem.InternalFailure, failure)
        }
    }

    private fun RetirementOutcome.openFailure(problem: ScreenCaptureProblem, cause: Throwable): CaptureOpenResult.Failed {
        val retirementFailure = cleanupFailure ?: unsafeResidue
        return CaptureOpenResult.Failed(
            problem = if (retirementFailure == null) problem else ScreenCaptureProblem.InternalFailure,
            cause = cause,
            retirementFailure = retirementFailure?.takeUnless { it === cause },
        )
    }

    private fun executeApply(command: Command.Apply): CaptureApplyResult {
        checkCaptureThread()
        val oldPlan = installedPlan
        val previousBinding = currentTargetBinding
        val projection = projectionOwner
        val egl = eglOwner
        val glRenderer = renderer
        if (graphInvalidated || (retirementState !== RetirementState.NotStarted) || (oldPlan == null) ||
            (previousBinding == null) || (projection == null) || (egl == null) || (glRenderer == null)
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
        val plan = command.plan
        preflightApply(egl, plan)?.let { return it }
        return try {
            val target = previousBinding.target
            val canReuseTarget = plan.canReuseTarget(
                installedPlan = oldPlan,
                retainedMode = target.targetMode,
                retainedWidthPx = target.targetWidthPx,
                retainedHeightPx = target.targetHeightPx,
            )
            val selectedBinding = if (canReuseTarget) {
                glRenderer.applyAfterPreflight(plan)
                configureDisplay(projection, target, plan)
                previousBinding
            } else {
                check((candidateTargetBinding == null) && (retiringTarget == null))
                val candidate = createTargetBinding(egl, projection)
                candidateTargetBinding = candidate
                candidateMayBeAttached = false
                try {
                    candidate.target.open(plan)
                } catch (failure: Exception) {
                    return rollbackCandidate(candidate, egl, failure)
                }

                // Mutating the renderer ends the interval in which rollback could preserve the old graph.
                glRenderer.applyAfterPreflight(plan)
                val removal = target.fenceAndRemoveListener()
                removal.failure?.let { throw CaptureBoundaryFailure(ScreenCaptureProblem.InternalFailure, it) }
                candidate.target.installListener()
                replaceAndPromote(projection, target, candidate, glRenderer)
                configureDisplay(projection, candidate.target, plan)
                val release = target.releaseAfterReplacement(removal.proof)
                if (release.residue == null) retiringTarget = null
                (release.cleanupFailure ?: release.residue)?.let { cause ->
                    return CaptureApplyResult.Failed(ScreenCaptureProblem.InternalFailure, cause, CaptureFailureScope.OwnerInvalidated)
                }
                candidate
            }
            installedPlan = plan
            CaptureApplyResult.Applied(plan, selectedBinding.sourceIdentity)
        } catch (failure: CaptureBoundaryFailure) {
            CaptureApplyResult.Failed(failure.problem, failure.physicalCause, CaptureFailureScope.OwnerInvalidated)
        } catch (failure: Exception) {
            CaptureApplyResult.Failed(ScreenCaptureProblem.InternalFailure, failure, CaptureFailureScope.OwnerInvalidated)
        }
    }

    private fun preflightApply(egl: EglOwner, plan: CapturePlan): CaptureApplyResult? = try {
        // Capacity denial is recoverable only while the installed graph still owns the current binding.
        egl.requireCurrentBinding()
        egl.checkTargetAndOutputLimits(plan)
        null
    } catch (failure: CaptureBoundaryFailure) {
        if ((failure.problem == ScreenCaptureProblem.ResourceExhausted) && egl.isHealthy) {
            CaptureApplyResult.ResourceDenied(failure.physicalCause)
        } else {
            CaptureApplyResult.Failed(failure.problem, failure.physicalCause, egl.failureScope())
        }
    } catch (failure: Exception) {
        CaptureApplyResult.Failed(ScreenCaptureProblem.InternalFailure, failure, CaptureFailureScope.OwnerInvalidated)
    }

    private fun createTargetBinding(egl: EglOwner, projection: ProjectionOwner): TargetBinding {
        val target = TargetOwner(
            captureHandler = captureHandler,
            eglOwner = egl,
            frameSignalSink = this,
            callbackBoundary = this,
            expectedProjectionToken = projection.token,
            platformSdkInt = platformSdkInt,
            platform = targetPlatform,
        )
        return TargetBinding(this, target)
    }

    private fun rollbackCandidate(candidate: TargetBinding, egl: EglOwner, failure: Exception): CaptureApplyResult {
        // Sample health first so a GLES failure during cleanup cannot be mistaken for the original allocation failure.
        val eglWasUnhealthyBeforeRollback = !egl.isHealthy
        val rollback = candidate.target.rollbackUnattached()
        if (rollback.residue == null) {
            candidateTargetBinding = null
            candidateMayBeAttached = false
        }
        val canKeepInstalledGraph = (rollback.cleanupFailure == null) && (rollback.residue == null) && egl.isHealthy
        val boundaryFailure = failure as? CaptureBoundaryFailure
        val cause = boundaryFailure?.physicalCause ?: failure
        val resourcesExhausted = boundaryFailure?.problem == ScreenCaptureProblem.ResourceExhausted
        if (resourcesExhausted && canKeepInstalledGraph) return CaptureApplyResult.ResourceDenied(cause)

        // The primary GLES OOM survives only if rollback adds no failure and leaves at most this namespace's GL names.
        val noIndependentFailure = (rollback.cleanupFailure == null) &&
                ((rollback.residue == null) || (rollback.glNameResidue?.belongsTo(egl) == true))
        return CaptureApplyResult.Failed(
            problem = if (resourcesExhausted && eglWasUnhealthyBeforeRollback && noIndependentFailure) {
                ScreenCaptureProblem.ResourceExhausted
            } else {
                ScreenCaptureProblem.InternalFailure
            },
            cause = cause,
            scope = if (canKeepInstalledGraph) CaptureFailureScope.OperationLocal else CaptureFailureScope.OwnerInvalidated,
        )
    }

    private fun replaceAndPromote(
        projection: ProjectionOwner,
        previousTarget: TargetOwner,
        candidate: TargetBinding,
        glRenderer: GlesRenderer,
    ) {
        // An entered replacement can leave either surface attached. Keep both rooted until the receipt names both.
        candidateMayBeAttached = true
        val replacement = candidate.target
        val outcome = projection.replaceSurface(previousTarget.producerSurface, replacement.producerSurface)
        outcome.failure?.let { throw CaptureBoundaryFailure(ScreenCaptureProblem.InternalFailure, it) }
        val proof = checkNotNull(outcome.proof)
        check(proof.matchesNewSurface(replacement.producerSurface))
        previousTarget.recordSurfaceReplacement(proof)

        // Resize can fail or never return. Retirement must already see the new consumer and the retiring old target.
        retiringTarget = previousTarget
        currentTargetBinding = candidate
        candidateTargetBinding = null
        candidateMayBeAttached = false
        glRenderer.replaceTarget(replacement)
    }

    private fun configureDisplay(projection: ProjectionOwner, target: TargetOwner, plan: CapturePlan) {
        when (val resize = projection.resizeDisplayIfNeeded(target.targetWidthPx, target.targetHeightPx, plan.densityDpi)) {
            is ProjectionOwner.ProjectionOperationResult.Failure -> throw CaptureBoundaryFailure(resize.problem, resize.cause)
            ProjectionOwner.ProjectionOperationResult.Success -> Unit
        }
    }

    private fun executeRead(command: Command.Read): CaptureReadResult {
        checkCaptureThread()
        val target = currentTargetBinding?.target
        val glRenderer = renderer
        val currentPlan = installedPlan
        val egl = eglOwner
        if (graphInvalidated || (retirementState !== RetirementState.NotStarted) || (target == null) ||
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
        val matchesInstalledPlanAndSource = (command.plan === currentPlan) && command.sourceIdentity.matches(this, source)
        if (!matchesInstalledPlanAndSource || !currentPlan.rgbaLayout.acceptsReadbackBuffer(command.readbackBuffer)) {
            val scope = egl.failureScope()
            return CaptureReadResult.Failed(
                problem = ScreenCaptureProblem.InternalFailure,
                cause = CapturePhysicalException("Entered Capture read does not match the installed plan/source owner"),
                sourceMayHaveBeenConsumed = false,
                scope = scope,
                sourceOpportunityAvailable = matchesInstalledPlanAndSource && (scope == CaptureFailureScope.OperationLocal) && source.isAvailable,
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
            val readbackDurationNanos = glRenderer.readFrameInto(command.readbackBuffer)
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
        when (val current = retirementState) {
            RetirementState.NotStarted -> {
                val outcome = retirePhysical(command)
                val shouldQuit = synchronized(ownerGate) {
                    retirementState = RetirementState.Returned(outcome)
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
        check(retirementState === RetirementState.NotStarted)
        synchronized(ownerGate) { retirementState = RetirementState.Entered }
        val outcome = retireResources()
        if (outcome.unsafeResidue == null) {
            projectionOwner = null
            ownedProjectionIdentity = null
            currentTargetBinding = null
            candidateTargetBinding = null
            candidateMayBeAttached = false
            retiringTarget = null
            renderer = null
            eglOwner = null
            installedPlan = null
        }
        return outcome
    }

    private fun retireResources(): RetirementOutcome {
        val projection = projectionOwner
        val currentTarget = currentTargetBinding?.target
        val currentTargetKnownUnattached = projection?.mayHaveAttachedSurface == false
        val candidateTarget = candidateTargetBinding?.target
        val oldTarget = retiringTarget

        fun retireDisplay() = attemptCleanup { projection?.retireDisplay(currentTarget?.producerSurfaceOrNull) }

        projection?.fenceCallbacks()
        val displayRetirementBeforeStop = if ((platformSdkInt < VERSION_CODES.UPSIDE_DOWN_CAKE) && (projection?.hasVirtualDisplay == true)) {
            retireDisplay()
        } else {
            null
        }
        val projectionRetirement = attemptCleanup { projection?.stopProjectionAndUnregisterCallback() }

        val currentListenerRemoval = attemptCleanup { currentTarget?.fenceAndRemoveListener() }
        val candidateListenerRemoval = attemptCleanup { candidateTarget?.fenceAndRemoveListener() }
        val oldListenerRemoval = attemptCleanup { oldTarget?.fenceAndRemoveListener() }
        val displayRetirement = displayRetirementBeforeStop ?: retireDisplay()
        // A detached discard or an inline projection-stop waiter can change the Capture thread's EGL binding.
        // Recheck before deleting any names. A failed check leaves them for exact context destruction.
        val egl = eglOwner
        val eglBindingCheck = attemptCleanup { egl?.takeIf { it.isHealthy }?.requireCurrentBinding() }
        val rendererRetirement = attemptCleanup { renderer?.close() }

        val currentTargetRetirement = attemptCleanup {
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
        val candidateTargetRetirement = attemptCleanup {
            candidateTarget?.let { target ->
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

        val blocksEglInitializationRelease = (currentTarget?.blocksEglInitializationRelease == true) ||
                (candidateTarget?.blocksEglInitializationRelease == true) || (oldTarget?.blocksEglInitializationRelease == true)
        val blocksHealthyEglTeardown = blocksEglInitializationRelease || (rendererRetirement.value?.residue != null)
        val eglRetirement = if ((egl != null) && (!blocksHealthyEglTeardown || !egl.isHealthy)) {
            attemptCleanup { egl.close(allowInitializationRelease = !blocksEglInitializationRelease) }
        } else {
            CleanupAttempt<EglOwner.EglRetirementOutcome>(null, null)
        }
        val namespaceDestroyedProof = eglRetirement.value?.namespaceDestroyedProof
        val rendererNamesRetired = namespaceDestroyedProof?.let { renderer?.retireGLNamesAfterContextDestroyed(it) } == true
        val currentTargetNameRetired = namespaceDestroyedProof?.let { currentTarget?.retireOesTextureNameAfterContextDestroyed(it) } == true
        val candidateTargetNameRetired = namespaceDestroyedProof?.let { candidateTarget?.retireOesTextureNameAfterContextDestroyed(it) } == true
        val oldTargetNameRetired = namespaceDestroyedProof?.let { oldTarget?.retireOesTextureNameAfterContextDestroyed(it) } == true

        // Evidence has its own precedence. Every eligible action above runs before we select either failure.
        fun firstCleanupFailure(): Throwable? = currentListenerRemoval.thrownFailure
            ?: currentListenerRemoval.value?.failure
            ?: candidateListenerRemoval.thrownFailure
            ?: candidateListenerRemoval.value?.failure
            ?: oldListenerRemoval.thrownFailure
            ?: oldListenerRemoval.value?.failure
            ?: displayRetirement.thrownFailure
            ?: displayRetirement.value?.cleanupFailure
            ?: (eglBindingCheck.thrownFailure as? CaptureBoundaryFailure)?.physicalCause
            ?: eglBindingCheck.thrownFailure
            ?: rendererRetirement.thrownFailure
            ?: rendererRetirement.value?.cleanupFailure
            ?: currentTargetRetirement.thrownFailure
            ?: currentTargetRetirement.value?.cleanupFailure
            ?: candidateTargetRetirement.thrownFailure
            ?: candidateTargetRetirement.value?.cleanupFailure
            ?: oldTargetRetirement.thrownFailure
            ?: oldTargetRetirement.value?.cleanupFailure
            ?: eglRetirement.thrownFailure
            ?: eglRetirement.value?.cleanupFailure
            ?: projectionRetirement.thrownFailure
            ?: projectionRetirement.value?.cleanupFailure

        fun eglResidue(): Throwable? = when {
            egl == null -> null
            (eglRetirement.value == null) && (eglRetirement.thrownFailure == null) ->
                CapturePhysicalException("Healthy EGL retirement prerequisites remain unproved")

            else -> eglRetirement.value?.residue ?: eglRetirement.thrownFailure
        }

        fun firstUnsafeResidue(): Throwable? = displayRetirement.thrownFailure
            ?: displayRetirement.value?.residue
            ?: currentTargetRetirement.targetResidue(currentTargetNameRetired, namespaceDestroyedProof)
            ?: candidateTargetRetirement.targetResidue(candidateTargetNameRetired, namespaceDestroyedProof)
            ?: oldTargetRetirement.targetResidue(oldTargetNameRetired, namespaceDestroyedProof)
            ?: rendererRetirement.thrownFailure
            ?: remainingResidue(
                residue = rendererRetirement.value?.residue,
                glNameResidue = rendererRetirement.value?.glNameResidue,
                glNamesRetired = rendererNamesRetired,
                proof = namespaceDestroyedProof,
            )
            ?: eglResidue()
            ?: projectionRetirement.thrownFailure
            ?: projectionRetirement.value?.residue

        return RetirementOutcome(firstCleanupFailure(), firstUnsafeResidue())
    }

    private fun CleanupAttempt<TargetOwner.ReleaseOutcome>.targetResidue(
        nameRetired: Boolean,
        proof: EglOwner.GLNamespaceDestroyedProof?,
    ): Throwable? = thrownFailure ?: remainingResidue(value?.residue, value?.glNameResidue, nameRetired, proof)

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

    private fun publishResult(commandResult: CommandResult) {
        when (commandResult) {
            is CommandResult.Open -> publishFact { factPort.onOpenReturned(commandResult.result) }
            is CommandResult.Apply -> publishFact { factPort.onApplyReturned(commandResult.result) }
            is CommandResult.Read -> publishFact { commandResult.returnPort.onReadReturned(commandResult.result) }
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
        val outcome = retireOrGetOutcome(command) ?: return null
        return when (command) {
            is Command.Open -> CommandResult.Open(outcome.openFailure(ScreenCaptureProblem.InternalFailure, failure))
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

            is Command.Retire -> null
        }
    }

    /**
     * Reports a new source opportunity for the current Target while the installed graph is usable. An
     * owner-invalidating Apply or Read, or entry to physical retirement, closes source admission.
     */
    override fun onFrameSignal(availability: SourceAvailability) {
        checkCaptureThread()
        val binding = currentTargetBinding ?: return
        if (!graphInvalidated && (retirementState === RetirementState.NotStarted) &&
            (availability === binding.target.sourceAvailability) && availability.tryMarkAvailable()
        ) {
            publishFact { factPort.onSourceAvailable(binding.sourceIdentity) }
        }
    }

    override fun onProjectionStopped(token: ProjectionOwner.Token) {
        val identity = adoptedProjectionIdentity?.takeIf { it.matches(this, token) } ?: return
        projectionOwner?.fenceCallbacks()
        publishFact { factPort.onProjectionStopped(identity) }
        requestRetirement()
    }

    override fun onCapturedContentResize(token: ProjectionOwner.Token, widthPx: Int, heightPx: Int) {
        val identity = ownedProjectionIdentity?.takeIf { it.matches(this, token) } ?: return
        publishFact { factPort.onCapturedContentResize(identity, widthPx, heightPx) }
    }

    override fun onCapturedContentVisibilityChanged(token: ProjectionOwner.Token, isVisible: Boolean) {
        val identity = ownedProjectionIdentity?.takeIf { it.matches(this, token) } ?: return
        publishFact { factPort.onCapturedContentVisibilityChanged(identity, isVisible) }
    }

    override fun onCallbackException(identity: CaptureCallbackIdentity, failure: Exception) {
        val isCurrent = when (identity) {
            is CaptureCallbackIdentity.Projection -> ownedProjectionIdentity?.matches(this, identity.projectionToken) == true
            is CaptureCallbackIdentity.Target -> currentTargetBinding?.target?.sourceAvailability?.token === identity.sourceToken
        }
        if (isCurrent) publishFact { factPort.onCaptureNotificationException(failure) }
    }

    private fun claimCaptureThreadQuitLocked(): Boolean {
        if (!retirementRequested || captureThreadQuitClaimed || (retirementState !is RetirementState.Returned) ||
            (unresolvedWorkCommand != null) || resultDeliveryPending || (unresolvedRetireCommand?.state === PostState.Revoked)
        ) {
            return false
        }
        captureThreadQuitClaimed = true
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
