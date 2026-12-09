package io.screenstream.capture.internal.session.frame

import io.screenstream.capture.internal.capture.CaptureReadResult
import io.screenstream.capture.internal.capture.CaptureReadReturnPort
import io.screenstream.capture.sink.RgbaLoan

/**
 * Binds one exact Capture read to its production record and sink-owned RGBA loan.
 *
 * Before installation the session can discard the loan directly. After installation only a matching Capture
 * return or definite pre-entry rejection permits handback, even after terminal detachment. The session gate
 * protects the single claim. Claiming authorizes an attempt and supplies no proof of physical release.
 */
internal class CaptureReadBridge(
    internal val record: FrameRecord,
    internal val loan: RgbaLoan,
    private val readReturnCallback: (CaptureReadBridge, CaptureReadResult) -> Unit,
) : CaptureReadReturnPort {
    private enum class ClaimState { Open, Claimed, Detached, DetachedClaimed, }

    private var readResult: CaptureReadResult? = null
    private var claimState = ClaimState.Open

    /** Returns the recorded Capture result after its ordinary claim. */
    internal fun requireClaimedResultLocked(): CaptureReadResult {
        check(claimState == ClaimState.Claimed)
        return checkNotNull(readResult)
    }

    override fun onReadReturned(result: CaptureReadResult) {
        readReturnCallback(this, result)
    }

    internal fun recordReturnLocked(result: CaptureReadResult): Boolean {
        if ((claimState == ClaimState.Claimed) || (readResult != null)) return false
        readResult = result
        return true
    }

    internal fun claimReturnLocked(): Boolean {
        if (!canClaimReturnLocked()) return false
        claimState = ClaimState.Claimed
        return true
    }

    internal fun canClaimReturnLocked(): Boolean = claimState == ClaimState.Open && readResult != null

    internal fun claimPreEntryRejectionLocked(): Boolean {
        if (readResult != null) return false
        claimState = when (claimState) {
            ClaimState.Open -> ClaimState.Claimed
            ClaimState.Detached -> ClaimState.DetachedClaimed
            ClaimState.Claimed, ClaimState.DetachedClaimed -> return false
        }
        return true
    }

    internal fun commitDetachLocked() {
        claimState = ClaimState.Detached
    }

    internal fun claimDetachedSettlementLocked(): Boolean {
        if (claimState != ClaimState.Detached || readResult == null) return false
        claimState = ClaimState.DetachedClaimed
        return true
    }

    internal fun isDetachedLocked(): Boolean = claimState == ClaimState.Detached || claimState == ClaimState.DetachedClaimed

    internal fun canDetachLocked(): Boolean = (claimState == ClaimState.Open) && (readResult == null)
}
