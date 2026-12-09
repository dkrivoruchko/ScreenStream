package io.screenstream.capture.internal.session.frame

import io.screenstream.capture.FrameRate
import io.screenstream.capture.internal.capture.CaptureReadResult
import io.screenstream.capture.internal.session.frame.FrameProduction.FreshGrantDecision
import io.screenstream.capture.sink.Rgba8888Layout
import io.screenstream.capture.sink.TestRgbaLoan
import io.screenstream.capture.sink.activeTestRevision
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

internal class FrameProductionTest {
    private val production = FrameProduction(0L)

    @Test
    fun abandoningAnUninstalledLoanLeavesTheSameInstantEligible() {
        val rate = FrameRate.SamplingInterval(1.seconds)
        val initial = production.newRead()
        production.commitFreshRead(initial, production.grant(rate, 0L))
        initial.onReadReturned(CaptureReadResult.Filled(0L))
        check(initial.claimReturnLocked())
        initial.loan.discard()
        assertSame(initial.record, production.clearProduction(initial, initial.record))

        val unusedGrant = production.grant(rate, 1_000_000_000L)
        val abandoned = production.newRead()
        assertNull(production.clearUninstalledRead(initial))
        abandoned.loan.discard()
        assertSame(abandoned, production.clearUninstalledRead(abandoned))
        val retry = production.grant(rate, unusedGrant.grantNanos)
        val next = production.newRead()
        production.commitFreshRead(next, retry)

        assertFalse(unusedGrant.isCurrent(production))
        val early = production.prepareFreshGrant(rate, 1_999_999_999L)
        assertEquals(2_000_000_000L, assertIs<FreshGrantDecision.Deferred>(early).targetNanos)
        production.grant(rate, 2_000_000_000L)
    }

    @Test
    fun dispatchRejectionAfterInstallationKeepsTheCommittedGrant() {
        val rate = FrameRate.MaxFps(3)
        val grant = production.grant(rate, 100L)
        val read = production.newRead()
        production.commitFreshRead(read, grant)
        check(read.claimPreEntryRejectionLocked())
        read.loan.discard()
        assertSame(read.record, production.clearProduction(read, read.record))

        val early = production.prepareFreshGrant(rate, 101L)
        assertEquals(333_333_433L, assertIs<FreshGrantDecision.Deferred>(early).targetNanos)
    }

    @Test
    fun foreignResetAndSpentGrantsCannotInstallARead() {
        val rate = FrameRate.MaxFps(10)
        val reset = production.grant(rate, 0L)
        production.resetForFrameRateChange()
        // Match the local cadence generation so only ownership distinguishes these proposals.
        val other = FrameProduction(0L)
        other.resetForFrameRateChange()
        val foreign = other.grant(rate, 0L)
        val read = production.newRead()
        assertFailsWith<IllegalStateException> { production.commitFreshRead(read, reset) }
        assertFailsWith<IllegalStateException> { production.commitFreshRead(read, foreign) }
        val fresh = production.grant(rate, 0L)
        production.commitFreshRead(read, fresh)
        check(read.claimPreEntryRejectionLocked())
        read.loan.discard()
        production.clearProduction(read, read.record)
        val successor = production.newRead()
        assertFailsWith<IllegalStateException> { production.commitFreshRead(successor, fresh) }
        assertSame(successor, production.clearUninstalledRead(successor))
        successor.loan.discard()
    }

    @Test
    fun deferredCompletionRequiresTheExactReadAndRecord() {
        val read = production.newRead()
        val foreign = FrameProduction(0L).newRead()
        production.commitFreshRead(read, production.grant(FrameRate.Auto, 0L))
        read.onReadReturned(CaptureReadResult.Filled(5L))
        check(read.claimReturnLocked())
        assertNull(production.clearProduction(foreign, read.record))
        assertFalse(production.clearReadKeepingRecord(read, foreign.record))
        assertTrue(production.matchesInstalledRead(read))
        assertTrue(production.clearReadKeepingRecord(read, read.record))
        assertNull(production.clearProduction(read, read.record))
        assertNull(production.clearProduction(null, foreign.record))
        assertTrue(production.currentRecordMatches(read.record))
        assertFailsWith<IllegalStateException> { production.allocateRecord(1L, activeTestRevision()) }
        assertSame(read.record, production.clearProduction(null, read.record))
        assertTrue(production.allocateRecord(2L, activeTestRevision()).belongsTo(production))
    }

    @Test
    fun onlyAnEarlierWakeReplacesThePendingDeadline() {
        val later = assertNotNull(production.armPacingWake(100L, 1L))
        assertNull(production.armPacingWake(100L, 1L))
        assertNull(production.armPacingWake(110L, 1L))
        val earlier = assertNotNull(production.armPacingWake(90L, 1L))
        assertFalse(production.clearPacingWake(later))
        assertSame(earlier, production.currentPacingWake())
        assertTrue(production.clearPacingWake(earlier))
        assertFalse(production.clearPacingWake(earlier))
    }

    @Test
    fun rateResetAndReadInstallationCancelPendingWakes() {
        val reset = assertNotNull(production.armPacingWake(120L, 1L))
        production.resetForFrameRateChange()
        assertNull(production.currentPacingWake())
        assertFalse(production.clearPacingWake(reset))
        val installed = assertNotNull(production.armPacingWake(200L, 2L))
        production.commitFreshRead(production.newRead(), production.grant(FrameRate.Auto, 200L))
        assertNull(production.currentPacingWake())
        assertFalse(production.clearPacingWake(installed))
    }

    @Test
    fun terminalFreezeInvalidatesGrantsAndReleasesTheFrameRecord() {
        checkTerminalFreeze(quarantine = false)
    }

    @Test
    fun terminalFreezeRetainsTheQuarantinedReadAndRecord() {
        checkTerminalFreeze(quarantine = true)
    }

    private fun checkTerminalFreeze(quarantine: Boolean) {
        val owner = FrameProduction(0L)
        val stale = owner.prepareTerminal()
        val read = owner.newRead()
        owner.commitFreshRead(read, owner.grant(FrameRate.Auto, 0L))
        assertFalse(stale.isCurrent(owner))
        val proposed = owner.grant(FrameRate.Auto, 1L)
        val ordinary = owner.prepareTerminal()
        val retained = if (quarantine) owner.quarantineRead() else null
        assertEquals(!quarantine, ordinary.isCurrent(owner))
        val snapshot = owner.prepareTerminal(retained)
        assertFalse(snapshot.isCurrent(production))
        assertTrue(snapshot.isCurrent(owner))
        assertSame(read, snapshot.installedRead)
        assertSame(read.record, snapshot.currentRecord)
        if (quarantine) {
            val evidence = assertNotNull(snapshot.quarantine)
            assertSame(read, evidence.installedRead)
            assertSame(read.record, evidence.record)
        } else {
            assertNull(snapshot.quarantine)
        }
        owner.commitTerminal(snapshot)
        assertFalse(snapshot.isCurrent(owner))
        assertFalse(proposed.isCurrent(owner))
        assertSame(FreshGrantDecision.InvalidEvidence, owner.prepareFreshGrant(FrameRate.Auto, 1L))
        assertNull(owner.armPacingWake(5L, 1L))
        assertEquals(quarantine, owner.currentRecordMatches(read.record))
        assertFailsWith<IllegalStateException> { owner.allocateRecord(2L, activeTestRevision()) }
    }

    private fun FrameProduction.grant(rate: FrameRate, nowNanos: Long): FreshGrantDecision.Grant =
        assertIs<FreshGrantDecision.Grant>(prepareFreshGrant(rate, nowNanos))

    private fun FrameProduction.newRead(): CaptureReadBridge {
        val record = allocateRecord(1L, activeTestRevision())
        return createUninstalledRead(record, TestRgbaLoan(), Rgba8888Layout.create(2, 2)) { read, result ->
            read.recordReturnLocked(result)
        }
    }
}
