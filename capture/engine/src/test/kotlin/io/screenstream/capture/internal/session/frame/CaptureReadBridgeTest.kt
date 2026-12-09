package io.screenstream.capture.internal.session.frame

import io.screenstream.capture.internal.capture.CaptureReadResult
import io.screenstream.capture.sink.TestRgbaLoan
import io.screenstream.capture.sink.activeTestRevision
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Separates recording Capture evidence from claiming authority to settle the exact input. Terminal detachment still
 * requires a real late return or definite pre-entry rejection.
 */
internal class CaptureReadBridgeTest {
    @Test
    fun firstReturnWinsAndCanBeClaimedOnce() {
        val loan = TestRgbaLoan()
        val result = CaptureReadResult.Filled(readbackDurationNanos = 7L)
        val bridge = newBridge(loan)

        assertFalse(bridge.claimReturnLocked())
        assertSame(loan, bridge.loan)
        bridge.onReadReturned(result)
        assertFalse(bridge.canDetachLocked())
        bridge.onReadReturned(CaptureReadResult.CutoffInert)

        assertFalse(bridge.claimPreEntryRejectionLocked())
        assertTrue(bridge.claimReturnLocked())
        assertEquals(7L, assertIs<CaptureReadResult.Filled>(bridge.requireClaimedResultLocked()).readbackDurationNanos)
        assertFalse(bridge.claimReturnLocked())
        assertFalse(bridge.claimPreEntryRejectionLocked())
    }

    @Test
    fun preEntryRejectionPreventsAClaimOnALateReturn() {
        val bridge = newBridge()

        assertTrue(bridge.claimPreEntryRejectionLocked())
        assertFalse(bridge.claimPreEntryRejectionLocked())
        assertFailsWith<IllegalStateException> { bridge.requireClaimedResultLocked() }
        assertFalse(bridge.recordReturnLocked(CaptureReadResult.CutoffInert))
        assertFalse(bridge.claimReturnLocked())
    }

    @Test
    fun detachedReadNeedsARealReturnForOneSettlement() {
        val bridge = newBridge()
        val result = CaptureReadResult.CutoffInert
        val contradictory = CaptureReadResult.Filled(readbackDurationNanos = 9L)

        assertTrue(bridge.canDetachLocked())
        bridge.commitDetachLocked()
        assertFalse(bridge.claimDetachedSettlementLocked())

        assertTrue(bridge.recordReturnLocked(result))
        assertFalse(bridge.recordReturnLocked(contradictory))
        assertFalse(bridge.claimPreEntryRejectionLocked())
        assertFalse(bridge.claimReturnLocked())
        assertTrue(bridge.claimDetachedSettlementLocked())
        assertFalse(bridge.claimDetachedSettlementLocked())
        assertFalse(bridge.claimPreEntryRejectionLocked())
        assertFalse(bridge.recordReturnLocked(contradictory))
    }

    @Test
    fun detachedRejectionPreventsSettlementOfALateReturn() {
        val bridge = newBridge()
        assertTrue(bridge.canDetachLocked())
        bridge.commitDetachLocked()

        assertTrue(bridge.claimPreEntryRejectionLocked())
        bridge.onReadReturned(CaptureReadResult.Filled(readbackDurationNanos = 9L))
        assertFalse(bridge.claimPreEntryRejectionLocked())
        assertFalse(bridge.claimDetachedSettlementLocked())
    }

    private fun newBridge(loan: TestRgbaLoan = TestRgbaLoan()): CaptureReadBridge {
        val production = FrameProduction(creationElapsedRealtimeNanos = 0L)
        val record = production.allocateRecord(configRevision = 1L, captureRevision = activeTestRevision())
        return CaptureReadBridge(record, loan) { bridge, result -> bridge.recordReturnLocked(result) }
    }
}
