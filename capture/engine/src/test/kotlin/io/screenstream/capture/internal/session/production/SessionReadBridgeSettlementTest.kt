package io.screenstream.capture.internal.session.production

import io.screenstream.capture.internal.capture.CaptureReadResult
import io.screenstream.capture.internal.encoding.EncodingInput
import io.screenstream.capture.testutil.TestInput
import io.screenstream.capture.testutil.testRevision
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Separates recording Capture evidence from claiming authority to settle the exact input. Terminal detachment still
 * requires a real late return or definite pre-entry rejection.
 */
internal class SessionReadBridgeSettlementTest {
    // Verification: SES-06
    @Test
    fun exactReturnCanBeRecordedAndClaimedOnlyOnce() {
        val fixture = Fixture()
        val result = CaptureReadResult.Filled(readbackDurationNanos = 7L)
        val bridge = SessionReadBridge(fixture.record, fixture.input) { returnedBridge, returnedResult ->
            returnedBridge.recordReturnLocked(returnedResult)
        }

        bridge.onReadReturned(result)
        bridge.onReadReturned(CaptureReadResult.CutoffInert)

        assertFalse(bridge.claimRejectedBeforeEntryLocked())
        assertTrue(bridge.claimReturnedLocked())
        assertEquals(7L, assertIs<CaptureReadResult.Filled>(bridge.requireClaimedResult()).readbackDurationNanos)
        assertFalse(bridge.claimReturnedLocked())
        assertFalse(bridge.claimRejectedBeforeEntryLocked())
    }

    // Verification: SES-06
    @Test
    fun rejectedBeforeEntryClaimsWithoutAResult() {
        val fixture = Fixture()
        val bridge = SessionReadBridge(fixture.record, fixture.input) { _, _ -> }

        assertTrue(bridge.claimRejectedBeforeEntryLocked())
        assertFalse(bridge.claimRejectedBeforeEntryLocked())
        assertFalse(bridge.recordReturnLocked(CaptureReadResult.CutoffInert))
        assertFalse(bridge.claimReturnedLocked())
    }

    // Verification: SES-06
    @Test
    fun detachedBridgeAllowsOneRealLateSettlement() {
        val fixture = Fixture()
        val bridge = SessionReadBridge(fixture.record, fixture.input) { _, _ -> }
        val result = CaptureReadResult.CutoffInert
        val contradictory = CaptureReadResult.Filled(readbackDurationNanos = 9L)

        bridge.detachLocked()
        assertFalse(bridge.claimDetachedSettlementLocked())

        assertTrue(bridge.recordReturnLocked(result))
        assertFalse(bridge.recordReturnLocked(contradictory))
        assertFalse(bridge.claimRejectedBeforeEntryLocked())
        assertFalse(bridge.claimReturnedLocked())
        assertTrue(bridge.claimDetachedSettlementLocked())
        assertFalse(bridge.claimDetachedSettlementLocked())
        assertFalse(bridge.claimRejectedBeforeEntryLocked())
        assertFalse(bridge.recordReturnLocked(contradictory))
    }

    // Verification: SES-06
    @Test
    fun detachedRejectedBeforeEntrySettlementIsAlsoOnceOnly() {
        val fixture = Fixture()
        val bridge = SessionReadBridge(fixture.record, fixture.input) { returnedBridge, returnedResult ->
            returnedBridge.recordReturnLocked(returnedResult)
        }
        bridge.detachLocked()

        assertTrue(bridge.claimRejectedBeforeEntryLocked())
        bridge.onReadReturned(CaptureReadResult.Filled(readbackDurationNanos = 9L))
        assertFalse(bridge.claimRejectedBeforeEntryLocked())
        assertFalse(bridge.claimDetachedSettlementLocked())
    }

    private class Fixture {
        private val production = SessionProduction(creationElapsedRealtimeNanos = 0L)
        val record = production.allocateRecord(configRevision = 1L, captureRevision = testRevision())
        val input: EncodingInput = TestInput()
    }
}
