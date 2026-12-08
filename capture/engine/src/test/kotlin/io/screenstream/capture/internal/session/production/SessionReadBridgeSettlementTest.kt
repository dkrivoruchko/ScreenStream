package io.screenstream.capture.internal.session.production

import io.screenstream.capture.internal.capture.CaptureReadResult
import io.screenstream.capture.internal.encoding.EncodingInput
import io.screenstream.capture.testutil.TestInput
import io.screenstream.capture.testutil.testRevision
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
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
        val contradictory = CaptureReadResult.CutoffInert
        lateinit var observedBridge: SessionReadBridge
        lateinit var observedResult: CaptureReadResult
        val bridge = SessionReadBridge(fixture.record, fixture.input) { returnedBridge, returnedResult ->
            observedBridge = returnedBridge
            observedResult = returnedResult
        }

        bridge.onReadReturned(result)
        assertSame(bridge, observedBridge)
        assertSame(result, observedResult)
        assertSame(fixture.input, bridge.input)

        assertTrue(bridge.recordReturnLocked(result))
        assertFalse(bridge.recordReturnLocked(contradictory))
        assertFailsWith<IllegalStateException> { bridge.requireClaimedResult() }
        assertTrue(bridge.claimReturnedLocked())
        assertFalse(bridge.claimReturnedLocked())
        assertSame(result, bridge.requireClaimedResult())
        assertFalse(bridge.canDetachLocked())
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
        assertFalse(bridge.canDetachLocked())
        assertFailsWith<IllegalStateException> { bridge.requireClaimedResult() }
    }

    // Verification: SES-06
    @Test
    fun detachedBridgeAllowsOneRealLateSettlement() {
        val fixture = Fixture()
        val bridge = SessionReadBridge(fixture.record, fixture.input) { _, _ -> }
        val result = CaptureReadResult.CutoffInert
        val contradictory = CaptureReadResult.Filled(readbackDurationNanos = 9L)

        assertTrue(bridge.canDetachLocked())
        bridge.detachLocked()
        assertTrue(bridge.isDetachedLocked())
        assertFalse(bridge.canDetachLocked())
        assertFalse(bridge.claimDetachedSettlementLocked())

        assertTrue(bridge.recordReturnLocked(result))
        assertFalse(bridge.recordReturnLocked(contradictory))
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
        val bridge = SessionReadBridge(fixture.record, fixture.input) { _, _ -> }
        bridge.detachLocked()

        assertTrue(bridge.claimRejectedBeforeEntryLocked())
        assertFalse(bridge.claimRejectedBeforeEntryLocked())
        assertFalse(bridge.claimDetachedSettlementLocked())
        assertFailsWith<IllegalStateException> { bridge.requireClaimedResult() }
    }

    private class Fixture {
        private val production = SessionProduction(creationElapsedRealtimeNanos = 0L)
        val record = production.allocateRecord(configRevision = 1L, captureRevision = testRevision())
        val input: EncodingInput = TestInput()
    }
}
