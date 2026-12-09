package io.screenstream.capture.internal.session

import android.media.projection.MediaProjection
import io.screenstream.capture.internal.capture.CaptureApplyResult
import io.screenstream.capture.internal.capture.CaptureFailureScope
import io.screenstream.capture.internal.capture.CaptureOpenResult
import io.screenstream.capture.internal.capture.CapturePlan
import io.screenstream.capture.internal.capture.CaptureProjectionIdentity
import io.screenstream.capture.internal.capture.CaptureReadResult
import io.screenstream.capture.internal.capture.CaptureSourceIdentity
import io.screenstream.capture.internal.capture.SessionCaptureFactPort
import io.screenstream.capture.internal.capture.SessionCaptureOwner
import io.screenstream.capture.internal.session.production.SessionReadBridge

/**
 * Correlates Open and Apply through their sole pending slots. Successful returns must match the exact submitted plan
 * and, for Open, the exact adopted projection identity. Read returns identify the exact loan through its return port.
 * The Link binds projection identity at adoption and matches admitted stops until terminal freeze. It holds matching
 * resize and visibility until Control commits a matching Open success and discards both on failed or cut-off Open.
 *
 * Open, Apply, and Read have separate slots and at most one is pending. Capture returns establish the installed
 * plan and source identity. The coordinator decides currentness against the desired revision. Source callbacks
 * require the installed source. Resize and visibility are accepted only while Open is pending or a plan is installed.
 *
 * Terminal freeze discards ordinary facts and retains an unresolved read for its exact late Capture return
 * or definite pre-entry rejection. The coordinator then attempts to discard that loan outside the session gate.
 * A Read quarantined for a correlation mismatch keeps its exact return through freeze and receives no handback.
 * Methods ending in `Locked` require that gate. A matching callback can arrive before submission returns.
 */
internal class SessionCaptureLink(
    private val coordinator: SessionCoordinator,
) : SessionCaptureFactPort {
    internal class OpenRequest(internal val plan: CapturePlan)

    internal class OpenFact(internal val request: OpenRequest, internal val result: CaptureOpenResult)

    internal class ApplyRequest(internal val configRevision: Long, internal val plan: CapturePlan)

    internal class ApplyFact(internal val request: ApplyRequest, internal val result: CaptureApplyResult)

    internal class ReadRequest(
        internal val bridge: SessionReadBridge,
        internal val plan: CapturePlan,
        internal val sourceIdentity: CaptureSourceIdentity,
    )

    internal class ResizeFact(internal val widthPx: Int, internal val heightPx: Int)

    internal enum class ReadReturnAdmission { Recorded, Detached, MismatchOrDuplicate, }

    private lateinit var owner: SessionCaptureOwner
    private var pendingOpen: OpenRequest? = null
    private var pendingApply: ApplyRequest? = null
    private var pendingRead: ReadRequest? = null
    private var openFact: OpenFact? = null
    private var openCommitted = false
    private var applyFact: ApplyFact? = null
    private var installedCapturePlan: CapturePlan? = null
    private var installedSourceIdentity: CaptureSourceIdentity? = null
    private var projectionIdentity: CaptureProjectionIdentity? = null
    private var pendingResizeFact: ResizeFact? = null
    private var pendingVisibility: Boolean? = null
    private var sourceOpportunityAvailable = false
    private var returnedRead: SessionReadBridge? = null
    private var rejectedRead: ReadRequest? = null
    private var detachedRead: SessionReadBridge? = null
    private var quarantinedRead: SessionReadBridge? = null
    private var terminalFrozen = false

    internal fun bindOwnerLocked(candidate: SessionCaptureOwner, projection: MediaProjection) {
        check(!::owner.isInitialized)
        projectionIdentity = candidate.adoptProjection(projection)
        owner = candidate
    }

    internal fun prepareOpenLocked(plan: CapturePlan): OpenRequest {
        check(!terminalFrozen)
        check((::owner.isInitialized) && (pendingOpen == null) && (pendingApply == null) && (pendingRead == null))
        check((returnedRead == null) && (rejectedRead == null) && (detachedRead == null))
        return OpenRequest(plan).also { pendingOpen = it }
    }

    internal fun submitOpen(request: OpenRequest): SessionCaptureOwner.PostResult = owner.postOpen(request.plan)

    internal fun settleOpenRejectedLocked(request: OpenRequest): Boolean {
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
        check(openFact == null)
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
        return OpenFact(request, result).also { openFact = it }
    }

    internal fun takeOpenFactLocked(): OpenFact? = openFact.also { openFact = null }

    internal fun recordOpenCommittedLocked() {
        if (!terminalFrozen) openCommitted = true
    }

    internal fun isOpenCommittedLocked(): Boolean = openCommitted

    internal fun prepareApplyLocked(configRevision: Long, plan: CapturePlan): ApplyRequest {
        check(!terminalFrozen)
        check(::owner.isInitialized && installedCapturePlan != null && installedSourceIdentity != null)
        check(pendingOpen == null && pendingApply == null && pendingRead == null)
        check(returnedRead == null && rejectedRead == null && detachedRead == null)
        return ApplyRequest(configRevision, plan).also { pendingApply = it }
    }

    internal fun submitApply(request: ApplyRequest): SessionCaptureOwner.PostResult = owner.postApply(request.plan)

    internal fun settleApplyRejectedLocked(request: ApplyRequest): Boolean {
        if (pendingApply !== request) return false
        pendingApply = null
        return true
    }

    internal fun recordApplyReturnedLocked(result: CaptureApplyResult): ApplyFact? {
        if (terminalFrozen) return null
        val request = pendingApply ?: return null
        if (result is CaptureApplyResult.Applied && result.plan !== request.plan) return null
        check(applyFact == null)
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
        return ApplyFact(request, result).also { applyFact = it }
    }

    internal fun takeApplyFactLocked(): ApplyFact? = applyFact.also { applyFact = null }

    internal fun installReadLocked(read: SessionReadBridge): ReadRequest? {
        if (terminalFrozen) return null
        if (pendingOpen != null || pendingApply != null || pendingRead != null || returnedRead != null ||
            rejectedRead != null || detachedRead != null
        ) {
            return null
        }
        if (!sourceOpportunityAvailable) return null
        val plan = installedCapturePlan ?: return null
        val sourceIdentity = installedSourceIdentity ?: return null
        sourceOpportunityAvailable = false
        return ReadRequest(read, plan, sourceIdentity).also { pendingRead = it }
    }

    internal fun submitRead(request: ReadRequest): SessionCaptureOwner.PostResult =
        owner.postRead(
            plan = request.plan,
            sourceIdentity = request.sourceIdentity,
            writableCarrier = request.bridge.input.buffer,
            returnPort = request.bridge,
        )

    internal fun recordReadDispatchRejectionLocked(read: SessionReadBridge): ReadRequest? {
        if (terminalFrozen || quarantinedRead != null) return null
        val request = pendingRead
        if (request?.bridge === read) {
            pendingRead = null
            check(read.claimRejectedBeforeEntryLocked())
            check(rejectedRead == null)
            rejectedRead = request
            return request
        }
        return null
    }

    internal fun settleDetachedReadDispatchRejectionLocked(read: SessionReadBridge): Boolean {
        if (quarantinedRead != null || detachedRead !== read) return false
        detachedRead = null
        check(read.claimRejectedBeforeEntryLocked())
        return true
    }

    internal fun settleRejectedReadLocked(request: ReadRequest): Boolean {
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
        read: SessionReadBridge,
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

    internal fun takeReturnedReadLocked(): SessionReadBridge? {
        val read = peekReturnedReadLocked() ?: return null
        check(read.claimReturnedLocked())
        returnedRead = null
        return read
    }

    internal fun peekReturnedReadLocked(): SessionReadBridge? = if (terminalFrozen || quarantinedRead != null) null else returnedRead

    internal fun matchesReturnedReadLocked(read: SessionReadBridge): Boolean =
        !terminalFrozen && returnedRead === read && pendingRead == null && rejectedRead == null && detachedRead == null &&
                read.canClaimReturnedLocked()

    internal fun quarantineReturnedReadLocked(read: SessionReadBridge) {
        quarantinedRead = read
    }

    internal fun prevalidateTerminalFreezeLocked(
        activeRead: SessionReadBridge?,
        quarantinedRead: SessionReadBridge? = null,
    ): Boolean {
        if (terminalFrozen || this.quarantinedRead !== quarantinedRead) return false
        if (quarantinedRead != null) return activeRead == null && returnedRead === quarantinedRead
        if (returnedRead != null || rejectedRead != null || detachedRead != null) return false
        val pending = pendingRead?.bridge
        return if (activeRead == null) {
            pending == null
        } else {
            pending === activeRead && activeRead.canDetachLocked()
        }
    }

    internal fun freezeTerminalLocked(activeRead: SessionReadBridge?) {
        check(prevalidateTerminalFreezeLocked(activeRead))
        commitTerminalFreezeLocked(activeRead)
    }

    internal fun commitTerminalFreezeLocked(activeRead: SessionReadBridge?) {
        terminalFrozen = true
        pendingOpen = null
        pendingApply = null
        openFact = null
        openCommitted = false
        applyFact = null
        installedCapturePlan = null
        installedSourceIdentity = null
        projectionIdentity = null
        pendingResizeFact = null
        pendingVisibility = null
        sourceOpportunityAvailable = false
        if (activeRead != null) {
            pendingRead = null
            activeRead.commitDetachLocked()
            detachedRead = activeRead
        }
    }

    internal fun recordSourceAvailableLocked(identity: CaptureSourceIdentity): Boolean {
        if (terminalFrozen) return false
        if (installedSourceIdentity !== identity) return false
        sourceOpportunityAvailable = true
        return true
    }

    internal fun sourceOpportunityAvailableLocked(): Boolean = sourceOpportunityAvailable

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

    internal fun retire() = owner.requestRetirement()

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
