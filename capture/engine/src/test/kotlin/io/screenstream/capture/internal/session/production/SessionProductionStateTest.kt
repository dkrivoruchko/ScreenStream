package io.screenstream.capture.internal.session.production

import io.screenstream.capture.FrameRate
import io.screenstream.capture.testutil.TestInput
import io.screenstream.capture.testutil.testRevision
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class SessionProductionStateTest {
    // Verification: SES-06
    @Test
    fun recordIdentityAndOneUnresolvedProductionAreEnforcedAcrossReadConstruction() {
        val production = SessionProduction(creationElapsedRealtimeNanos = 0L)
        val foreignProduction = SessionProduction(creationElapsedRealtimeNanos = 0L)
        val record = production.allocateRecord(configRevision = 1L, captureRevision = testRevision())
        val foreignRecord = foreignProduction.allocateRecord(configRevision = 1L, captureRevision = testRevision())

        assertTrue(record.belongsTo(production))
        assertFalse(record.belongsTo(foreignProduction))
        assertFailsWith<IllegalArgumentException> {
            production.createUninstalledRead(
                foreignRecord,
                TestInput(),
                expectedByteCount = BYTE_COUNT,
            ) { _, _ -> }
        }

        val read = production.createUninstalledRead(
            record,
            TestInput(),
            expectedByteCount = BYTE_COUNT,
            returnSink = { _, _ -> },
        )
        assertTrue(production.hasMaterializedProduction)
        assertFalse(production.currentRecordMatches(record))
        assertFalse(production.currentReadMatches(read))
        assertFailsWith<IllegalStateException> {
            production.allocateRecord(configRevision = 2L, captureRevision = testRevision())
        }

        val foreignRead = SessionReadBridge(foreignRecord, TestInput()) { _, _ -> }
        assertNull(production.clearUninstalledRead(foreignRead))
        val grant = production.prepareFreshGrant(FrameRate.Auto, nowNanos = 10L)
                as SessionProduction.FreshGrantDecision.Grant
        production.commitFreshRead(read, grant)
        assertTrue(production.currentRecordMatches(record))
        assertTrue(production.currentReadMatches(read))
        assertNull(production.clearUninstalledRead(read))
        assertFailsWith<IllegalStateException> {
            production.allocateRecord(configRevision = 2L, captureRevision = testRevision())
        }

        assertSame(record, production.clearProduction(read, record))
        assertFalse(production.hasMaterializedProduction)
        val successor = production.allocateRecord(configRevision = 2L, captureRevision = testRevision())
        assertTrue(successor.belongsTo(production))
    }

    // Verification: SES-05
    @Test
    fun pacingWakeReplacementKeepsEarlierIdentity() {
        val production = SessionProduction(creationElapsedRealtimeNanos = 0L)

        val pacing = production.armPacingWake(targetNanos = 100L, configRevision = 1L)
            ?: error("first pacing wake was not armed")
        assertNull(production.armPacingWake(targetNanos = 100L, configRevision = 2L))
        assertNull(production.armPacingWake(targetNanos = 101L, configRevision = 2L))
        assertSame(pacing, production.currentPacingWake())
        val earlierPacing = production.armPacingWake(targetNanos = 90L, configRevision = 2L)
            ?: error("earlier pacing wake did not replace the installed wake")
        assertSame(earlierPacing, production.currentPacingWake())
        assertFalse(production.clearPacingWake(pacing))
        assertFalse(production.clearPacingWake(SessionProduction.PacingWake(90L, 2L)))
        assertTrue(production.clearPacingWake(earlierPacing))
        assertNull(production.currentPacingWake())
    }

    // Verification: SES-06
    @Test
    fun terminalSnapshotFreezesExactProductionRootsAndDisablesSuccessors() {
        val production = SessionProduction(creationElapsedRealtimeNanos = 0L)
        val exact = production.materializeCurrent(configRevision = 1L, grantNanos = 10L)
        val staleSnapshot = production.prepareTerminal()
        val pacingWake = production.armPacingWake(targetNanos = 40L, configRevision = 1L)
        assertFailsWith<IllegalStateException> { production.commitTerminal(staleSnapshot) }

        val terminal = production.prepareTerminal()
        assertSame(exact.record, terminal.currentRecord)
        assertSame(exact.read, terminal.installedRead)
        assertSame(pacingWake, production.currentPacingWake())
        assertTrue(terminal.isCurrent(production))

        production.commitTerminal(terminal)
        assertSame(exact.read, terminal.installedRead)
        assertFalse(production.hasMaterializedProduction)
        assertNull(production.currentPacingWake())
        assertNull(production.armPacingWake(targetNanos = 50L, configRevision = 3L))
        assertSame(
            SessionProduction.FreshGrantDecision.InvalidEvidence,
            production.prepareFreshGrant(FrameRate.Auto, nowNanos = 40L),
        )
        assertFailsWith<IllegalStateException> {
            production.allocateRecord(configRevision = 3L, captureRevision = testRevision())
        }
    }

    private class CurrentProduction(
        val record: SessionProductionRecord,
        val read: SessionReadBridge,
    )

    private fun SessionProduction.materializeCurrent(
        configRevision: Long,
        grantNanos: Long,
        frameRate: FrameRate = FrameRate.Auto,
    ): CurrentProduction {
        val record = allocateRecord(configRevision, captureRevision = testRevision())
        val read = createUninstalledRead(record, TestInput(), BYTE_COUNT) { _, _ -> }
        val grant = prepareFreshGrant(frameRate, grantNanos) as SessionProduction.FreshGrantDecision.Grant
        commitFreshRead(read, grant)
        return CurrentProduction(record, read)
    }

    private companion object {
        const val BYTE_COUNT = 16
    }
}
