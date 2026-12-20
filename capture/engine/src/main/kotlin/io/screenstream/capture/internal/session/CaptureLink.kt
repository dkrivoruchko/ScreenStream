package io.screenstream.capture.internal.session

import android.media.projection.MediaProjection
import io.screenstream.capture.internal.capture.CaptureApplyResult
import io.screenstream.capture.internal.capture.CaptureFailureScope
import io.screenstream.capture.internal.capture.CaptureOpenResult
import io.screenstream.capture.internal.capture.CaptureOwner
import io.screenstream.capture.internal.capture.CapturePlan
import io.screenstream.capture.internal.capture.CapturePostResult
import io.screenstream.capture.internal.capture.CaptureProjectionIdentity
import io.screenstream.capture.internal.capture.CaptureReadResult
import io.screenstream.capture.internal.capture.CaptureSourceIdentity
import io.screenstream.capture.internal.capture.SessionCaptureFactPort
import io.screenstream.capture.internal.session.frame.CaptureReadBridge

/**
 * Correlates one pending Open, Apply or Read with its physical result. A callback can arrive before submission
 * returns. Successful Open and Apply establish the installed plan and source even when a newer configuration is
 * waiting. The coordinator decides whether that plan is still current.
 *
 * Projection stops match the adopted identity until terminal freeze. Resize and visibility wait for Control to
 * commit Open and are discarded on failure or cutoff. Source opportunities belong to the installed source.
 *
 * Freeze retains an unresolved Read for exact late return or definite pre-entry rejection. Only then may the
 * coordinator discard its loan outside the session gate. A quarantined Read retains its result through freeze
 * and receives no handback. Methods ending in `Locked` require the session gate.
 */
internal class CaptureLink(
    private val coordinator: SessionCoordinator,
) : SessionCaptureFactPort {
    internal class OpenRequest(internal val plan: CapturePlan)

    internal class OpenFact(internal val request: OpenRequest, internal val result: CaptureOpenResult)

    internal class ApplyRequest(internal val configRevision: Long, internal val plan: CapturePlan)

    internal class ApplyFact(internal val request: ApplyRequest, internal val result: CaptureApplyResult)

    internal class ReadRequest(
        internal val bridge: CaptureReadBridge,
        internal val plan: CapturePlan,
        internal val sourceIdentity: CaptureSourceIdentity,
    )

    internal class ResizeFact(internal val widthPx: Int, internal val heightPx: Int)

    internal enum class ReadReturnAdmission { Recorded, Detached, MismatchOrDuplicate, }

    private lateinit var owner: CaptureOwner
    private var pendingOpen: OpenRequest? = null
    private var pendingApply: ApplyRequest? = null
    private var pendingRead: ReadRequest? = null
    private var pendingOpenFact: OpenFact? = null
    private var openCommitted = false
    private var pendingApplyFact: ApplyFact? = null
    private var installedCapturePlan: CapturePlan? = null
    private var installedSourceIdentity: CaptureSourceIdentity? = null
    private var projectionIdentity: CaptureProjectionIdentity? = null
    private var pendingResizeFact: ResizeFact? = null
    private var pendingVisibility: Boolean? = null
    private var sourceOpportunityAvailable = false
    private var returnedRead: CaptureReadBridge? = null
    private var rejectedRead: ReadRequest? = null
    private var detachedRead: CaptureReadBridge? = null
    private var quarantinedRead: CaptureReadBridge? = null
    private var terminalFrozen = false

    internal fun bindOwnerLocked(captureOwner: CaptureOwner, projection: MediaProjection) {
        check(!::owner.isInitialized)
        projectionIdentity = captureOwner.adoptProjection(projection)
        owner = captureOwner
    }

    private fun canInstallRequestLocked(): Boolean =
        !terminalFrozen && pendingOpen == null && pendingApply == null && pendingRead == null &&
                returnedRead == null && rejectedRead == null && detachedRead == null

    internal fun prepareOpenLocked(plan: CapturePlan): OpenRequest {
        check(::owner.isInitialized && canInstallRequestLocked())
        return OpenRequest(plan).also { pendingOpen = it }
    }

    internal fun submitOpen(request: OpenRequest): CapturePostResult = owner.postOpen(request.plan)

    internal fun clearRejectedOpenLocked(request: OpenRequest): Boolean {
        if (pendingOpen !== request) return false
        pendingOpen = null
        return true
    }

    internal fun recordOpenReturnedLocked(result: CaptureOpenResult): OpenFact? {
        if (terminalFrozen) return null
        val request = pendingOpen ?: return null
        if (result is CaptureOpenResult.Opened && (result.plan !== request.plan || result.projectionIdentity !== projectionIdentity)) {
            return null
        }
        check(pendingOpenFact == null)
        pendingOpen = null
        sourceOpportunityAvailable = false
        when (result) {
            is CaptureOpenResult.Opened -> {
                installedCapturePlan = result.plan
                installedSourceIdentity = result.sourceIdentity
            }

            is CaptureOpenResult.Failed, CaptureOpenResult.CutoffInert -> {
                installedCapturePlan = null
                installedSourceIdentity = null
                pendingResizeFact = null
                pendingVisibility = null
            }
        }
        return OpenFact(request, result).also { pendingOpenFact = it }
    }

    internal fun takeOpenFactLocked(): OpenFact? = pendingOpenFact.also { pendingOpenFact = null }

    internal fun recordOpenCommittedLocked() {
        if (!terminalFrozen) openCommitted = true
    }

    internal fun isOpenCommittedLocked(): Boolean = openCommitted

    internal fun prepareApplyLocked(configRevision: Long, plan: CapturePlan): ApplyRequest {
        check(::owner.isInitialized && installedCapturePlan != null && installedSourceIdentity != null)
        check(canInstallRequestLocked())
        return ApplyRequest(configRevision, plan).also { pendingApply = it }
    }

    internal fun submitApply(request: ApplyRequest): CapturePostResult = owner.postApply(request.plan)

    internal fun clearRejectedApplyLocked(request: ApplyRequest): Boolean {
        if (pendingApply !== request) return false
        pendingApply = null
        return true
    }

    internal fun recordApplyReturnedLocked(result: CaptureApplyResult): ApplyFact? {
        if (terminalFrozen) return null
        val request = pendingApply ?: return null
        if (result is CaptureApplyResult.Applied && result.plan !== request.plan) return null
        check(pendingApplyFact == null)
        pendingApply = null
        when (result) {
            is CaptureApplyResult.Applied -> {
                installedCapturePlan = result.plan
                val sourceReplaced = installedSourceIdentity !== result.sourceIdentity
                installedSourceIdentity = result.sourceIdentity
                if (sourceReplaced) sourceOpportunityAvailable = false
            }

            is CaptureApplyResult.Failed,
            is CaptureApplyResult.ResourceDenied,
            CaptureApplyResult.CutoffInert,
                -> Unit
        }
        return ApplyFact(request, result).also { pendingApplyFact = it }
    }

    internal fun takeApplyFactLocked(): ApplyFact? = pendingApplyFact.also { pendingApplyFact = null }

    internal fun installReadLocked(read: CaptureReadBridge): ReadRequest? {
        if (!canInstallRequestLocked() || !sourceOpportunityAvailable) return null
        val plan = installedCapturePlan ?: return null
        val sourceIdentity = installedSourceIdentity ?: return null
        sourceOpportunityAvailable = false
        return ReadRequest(read, plan, sourceIdentity).also { pendingRead = it }
    }

    internal fun submitRead(request: ReadRequest): CapturePostResult =
        owner.postRead(
            plan = request.plan,
            sourceIdentity = request.sourceIdentity,
            readbackBuffer = request.bridge.loan.buffer,
            returnPort = request.bridge,
        )

    internal fun recordReadDispatchRejectionLocked(read: CaptureReadBridge): ReadRequest? {
        if (terminalFrozen || quarantinedRead != null) return null
        val request = pendingRead
        if (request?.bridge === read) {
            pendingRead = null
            check(read.claimPreEntryRejectionLocked())
            check(rejectedRead == null)
            rejectedRead = request
            return request
        }
        return null
    }

    internal fun claimDetachedReadRejectionLocked(read: CaptureReadBridge): Boolean {
        if (quarantinedRead != null || detachedRead !== read) return false
        detachedRead = null
        check(read.claimPreEntryRejectionLocked())
        return true
    }

    internal fun clearRejectedReadLocked(request: ReadRequest): Boolean {
        if (quarantinedRead != null || rejectedRead !== request) return false
        rejectedRead = null
        return true
    }

    /**
     * Restores the recorded opportunity only for a correlated operation-local failure that confirms availability on
     * the exact installed plan and source while ordinary admission is open. A correlated owner-invalidating failure
     * clears it.
     */
    internal fun recordReadReturnedLocked(
        read: CaptureReadBridge,
        result: CaptureReadResult,
        allowSourceOpportunityRestore: Boolean,
    ): ReadReturnAdmission {
        if (quarantinedRead != null) return ReadReturnAdmission.MismatchOrDuplicate
        val request = pendingRead
        if (request?.bridge === read) {
            if (!read.recordReturnLocked(result)) return ReadReturnAdmission.MismatchOrDuplicate
            check(returnedRead == null)
            pendingRead = null
            returnedRead = read
            if (result is CaptureReadResult.Failed) {
                if (result.scope == CaptureFailureScope.OwnerInvalidated) {
                    sourceOpportunityAvailable = false
                } else if (allowSourceOpportunityRestore && result.sourceOpportunityAvailable &&
                    installedCapturePlan === request.plan && installedSourceIdentity === request.sourceIdentity
                ) {
                    sourceOpportunityAvailable = true
                }
            }
            return ReadReturnAdmission.Recorded
        }
        if (detachedRead === read && read.isDetachedLocked()) {
            if (!read.recordReturnLocked(result)) return ReadReturnAdmission.MismatchOrDuplicate
            detachedRead = null
            return ReadReturnAdmission.Detached
        }
        return ReadReturnAdmission.MismatchOrDuplicate
    }

    internal fun takeReturnedReadLocked(): CaptureReadBridge? {
        val read = peekReturnedReadLocked() ?: return null
        check(read.claimReturnLocked())
        returnedRead = null
        return read
    }

    internal fun peekReturnedReadLocked(): CaptureReadBridge? = if (terminalFrozen || quarantinedRead != null) null else returnedRead

    internal fun matchesReturnedReadLocked(read: CaptureReadBridge): Boolean =
        !terminalFrozen && returnedRead === read && pendingRead == null && rejectedRead == null && detachedRead == null &&
                read.canClaimReturnLocked()

    internal fun quarantineReturnedReadLocked(read: CaptureReadBridge) {
        quarantinedRead = read
    }

    internal fun canFreezeTerminalLocked(
        readToDetach: CaptureReadBridge?,
        quarantinedRead: CaptureReadBridge? = null,
    ): Boolean {
        if (terminalFrozen || this.quarantinedRead !== quarantinedRead) return false
        if (quarantinedRead != null) return readToDetach == null && returnedRead === quarantinedRead
        if (returnedRead != null || rejectedRead != null || detachedRead != null) return false
        val pendingBridge = pendingRead?.bridge
        return if (readToDetach == null) {
            pendingBridge == null
        } else {
            pendingBridge === readToDetach && readToDetach.canDetachLocked()
        }
    }

    internal fun commitTerminalFreezeLocked(readToDetach: CaptureReadBridge?) {
        terminalFrozen = true
        pendingOpen = null
        pendingApply = null
        pendingOpenFact = null
        openCommitted = false
        pendingApplyFact = null
        installedCapturePlan = null
        installedSourceIdentity = null
        projectionIdentity = null
        pendingResizeFact = null
        pendingVisibility = null
        sourceOpportunityAvailable = false
        if (readToDetach != null) {
            pendingRead = null
            readToDetach.commitDetachLocked()
            detachedRead = readToDetach
        }
    }

    internal fun recordSourceAvailableLocked(identity: CaptureSourceIdentity): Boolean {
        if (terminalFrozen) return false
        if (installedSourceIdentity !== identity) return false
        sourceOpportunityAvailable = true
        return true
    }

    internal fun hasSourceOpportunityLocked(): Boolean = sourceOpportunityAvailable

    /** Matches the exact adopted projection identity until terminal freeze. */
    internal fun matchesProjectionIdentityLocked(identity: CaptureProjectionIdentity): Boolean =
        !terminalFrozen && projectionIdentity === identity

    private fun acceptsProjectionContentFactsLocked(identity: CaptureProjectionIdentity): Boolean =
        matchesProjectionIdentityLocked(identity) && (pendingOpen != null || installedCapturePlan != null)

    internal fun recordResizeFactLocked(identity: CaptureProjectionIdentity, widthPx: Int, heightPx: Int): ResizeFact? {
        if (!acceptsProjectionContentFactsLocked(identity) || widthPx <= 0 || heightPx <= 0) return null
        return ResizeFact(widthPx, heightPx).also { pendingResizeFact = it }
    }

    internal fun takeResizeFactLocked(): ResizeFact? =
        if (openCommitted) pendingResizeFact.also { pendingResizeFact = null } else null

    internal fun recordVisibilityLocked(identity: CaptureProjectionIdentity, isVisible: Boolean): Boolean {
        if (!acceptsProjectionContentFactsLocked(identity)) return false
        pendingVisibility = isVisible
        return true
    }

    internal fun takeVisibilityLocked(): Boolean? =
        if (openCommitted) pendingVisibility.also { pendingVisibility = null } else null

    internal fun requestRetirement() = owner.requestRetirement()

    override fun onOpenReturned(result: CaptureOpenResult) = coordinator.onCaptureOpenReturned(this, result)

    override fun onApplyReturned(result: CaptureApplyResult) = coordinator.onCaptureApplyReturned(this, result)

    override fun onSourceAvailable(sourceIdentity: CaptureSourceIdentity) =
        coordinator.onCaptureSourceAvailable(this, sourceIdentity)

    override fun onProjectionStopped(projectionIdentity: CaptureProjectionIdentity) =
        coordinator.onCaptureProjectionStopped(this, projectionIdentity)

    override fun onCapturedContentResize(projectionIdentity: CaptureProjectionIdentity, widthPx: Int, heightPx: Int) =
        coordinator.onCapturedContentResize(this, projectionIdentity, widthPx, heightPx)

    override fun onCapturedContentVisibilityChanged(projectionIdentity: CaptureProjectionIdentity, isVisible: Boolean) =
        coordinator.onCapturedContentVisibilityChanged(this, projectionIdentity, isVisible)

    override fun onCaptureNotificationException(failure: Exception) = coordinator.onCaptureNotificationException(this, failure)
}
