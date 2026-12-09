package io.screenstream.capture.internal.session.production

import io.screenstream.capture.internal.capture.CaptureReadResult
import io.screenstream.capture.internal.capture.CaptureReadReturnPort
import io.screenstream.capture.internal.encoding.EncodingInput

/**
 * Binds one exact Capture read to its production record and encoder-owned RGBA buffer loan.
 *
 * Before Capture request installation, Session can directly discard the exact unentered input. After installation,
 * settlement requires a matching Capture return or definite pre-entry rejection. Terminal detachment leaves the
 * obligation with the bridge for an exact late return or rejection. The coordinator's session gate protects the
 * single settlement claim. A failed handback supplies failure evidence. Physical release needs separate evidence.
 */
internal class SessionReadBridge(
    internal val record: SessionProductionRecord,
    internal val input: EncodingInput,
    private val returnSink: (SessionReadBridge, CaptureReadResult) -> Unit,
) : CaptureReadReturnPort {
    private enum class Decision { Open, Claimed, Detached, }

    /**
     * Elapsed-realtime nanoseconds sampled for the fresh-read grant. Read installation records this sample. The
     * encoder receives it as `presentationTimeNs` when the loan is submitted for encoding.
     */
    internal var captureGrantNanos: Long = 0L

    private var readResult: CaptureReadResult? = null
    private var decision = Decision.Open
    private var detachedSettlementClaimed = false

    /** Returns the recorded Capture result after its ordinary claim. */
    internal fun requireClaimedResult(): CaptureReadResult {
        check(decision == Decision.Claimed)
        return checkNotNull(readResult)
    }

    override fun onReadReturned(result: CaptureReadResult) {
        returnSink(this, result)
    }

    internal fun recordReturnLocked(result: CaptureReadResult): Boolean {
        if ((decision == Decision.Claimed) || (readResult != null)) return false
        readResult = result
        return true
    }

    internal fun claimReturnedLocked(): Boolean {
        if (!canClaimReturnedLocked()) return false
        decision = Decision.Claimed
        return true
    }

    internal fun canClaimReturnedLocked(): Boolean = decision == Decision.Open && readResult != null

    internal fun claimRejectedBeforeEntryLocked(): Boolean {
        return (readResult == null) && when (decision) {
            Decision.Open -> {
                decision = Decision.Claimed
                true
            }

            Decision.Detached -> {
                if (detachedSettlementClaimed) {
                    false
                } else {
                    detachedSettlementClaimed = true
                    true
                }
            }

            Decision.Claimed -> false
        }
    }

    internal fun detachLocked() {
        check(canDetachLocked())
        commitDetachLocked()
    }

    internal fun commitDetachLocked() {
        decision = Decision.Detached
    }

    internal fun claimDetachedSettlementLocked(): Boolean {
        if ((decision != Decision.Detached) || detachedSettlementClaimed) return false
        if (readResult == null) return false
        detachedSettlementClaimed = true
        return true
    }

    internal fun isDetachedLocked(): Boolean = decision == Decision.Detached

    internal fun canDetachLocked(): Boolean = (decision == Decision.Open) && (readResult == null)
}
