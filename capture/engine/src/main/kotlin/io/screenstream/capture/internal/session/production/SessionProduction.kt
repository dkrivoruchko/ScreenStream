package io.screenstream.capture.internal.session.production

import io.screenstream.capture.FrameRate
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.encoder.CaptureRevision
import io.screenstream.capture.internal.capture.CaptureReadResult
import io.screenstream.capture.internal.capture.isExactWritableRgbaCarrier
import io.screenstream.capture.internal.encoding.EncodingInput
import io.screenstream.capture.internal.runtime.AndroidCaptureRuntime.NANOS_PER_SECOND

/**
 * Owns the exact capture read, fresh capture cadence, and capture statistics.
 *
 * Callers hold the session gate.
 */
internal class SessionProduction(creationElapsedRealtimeNanos: Long) {
    internal sealed interface FreshGrantDecision {
        data object InvalidEvidence : FreshGrantDecision
        class Deferred(internal val targetNanos: Long) : FreshGrantDecision
        class Grant(
            private val owner: SessionProduction,
            private val generation: Long,
            internal val grantNanos: Long,
            internal val frameRate: FrameRate,
            internal val nextPhase: Int?,
            internal val nextRequiredGapNanos: Long,
        ) : FreshGrantDecision {
            internal fun isCurrent(expectedOwner: SessionProduction): Boolean =
                (owner === expectedOwner) && (generation == expectedOwner.generation)
        }
    }

    internal class StatsCandidate(
        private val owner: SessionProduction,
        private val statsGeneration: Long,
        internal val stats: ScreenCaptureStats,
        internal val sampleNanos: Long,
    ) {
        internal fun isCurrent(expectedOwner: SessionProduction): Boolean = (owner === expectedOwner) &&
                (statsGeneration == expectedOwner.statsGeneration) &&
                expectedOwner.statsAccumulator.hasUnpublishedChanges && !expectedOwner.terminalCommitted
    }

    internal class PacingWake(internal val targetNanos: Long, internal val configRevision: Long)

    internal class QuarantinedRead(
        internal val uninstalledRead: SessionReadBridge?,
        internal val installedRead: SessionReadBridge?,
        internal val record: SessionProductionRecord?,
    )

    internal class TerminalSnapshot(
        private val owner: SessionProduction,
        private val generation: Long,
        internal val uninstalledRead: SessionReadBridge?,
        internal val installedRead: SessionReadBridge?,
        internal val currentRecord: SessionProductionRecord?,
        internal val finalStats: ScreenCaptureStats,
        internal val quarantine: QuarantinedRead?,
    ) {
        internal fun isCurrent(expectedOwner: SessionProduction): Boolean = (owner === expectedOwner) &&
                (generation == expectedOwner.generation) && !expectedOwner.terminalCommitted &&
                (expectedOwner.uninstalledRead === uninstalledRead) && (expectedOwner.installedRead === installedRead) &&
                (expectedOwner.currentRecord === currentRecord) && (expectedOwner.readQuarantine === quarantine)
    }

    private val statsAccumulator = SessionStatsAccumulator()
    private var generation = 0L
    private var statsGeneration = 0L
    private var lastStatsPublicationNanos = creationElapsedRealtimeNanos
    private var lastFreshGrantNanos: Long? = null
    private var captureCadenceHistory: CadenceHistory? = null
    private var installedRead: SessionReadBridge? = null
    private var uninstalledRead: SessionReadBridge? = null
    private var currentRecord: SessionProductionRecord? = null
    private var readQuarantine: QuarantinedRead? = null
    private var pacingWake: PacingWake? = null
    private var terminalCommitted = false

    init {
        require(creationElapsedRealtimeNanos >= 0L)
    }

    internal fun allocateRecord(
        configRevision: Long,
        captureRevision: CaptureRevision,
    ): SessionProductionRecord {
        require(configRevision > 0L)
        check(!terminalCommitted && !hasMaterializedProduction)
        val record = SessionProductionRecord(this, configRevision, captureRevision)
        changed()
        return record
    }

    internal fun createUninstalledRead(
        record: SessionProductionRecord,
        input: EncodingInput,
        expectedByteCount: Int,
        returnSink: (SessionReadBridge, CaptureReadResult) -> Unit,
    ): SessionReadBridge {
        check(!terminalCommitted && (uninstalledRead == null) && (installedRead == null) && (currentRecord == null))
        require(record.belongsTo(this))
        require(input.buffer.isExactWritableRgbaCarrier(expectedByteCount))
        val read = SessionReadBridge(record, input, returnSink)
        uninstalledRead = read
        changed()
        return read
    }

    internal fun clearUninstalledRead(expected: SessionReadBridge): SessionReadBridge? {
        if (uninstalledRead !== expected) return null
        uninstalledRead = null
        changed()
        return expected
    }

    internal fun prepareFreshGrant(frameRate: FrameRate, nowNanos: Long): FreshGrantDecision {
        if (terminalCommitted) return FreshGrantDecision.InvalidEvidence
        return when (val proposal = PacingCalculator.freshCapture(frameRate, nowNanos, lastFreshGrantNanos, captureCadenceHistory)) {
            PacingDecision.InvalidEvidence -> FreshGrantDecision.InvalidEvidence
            is PacingDecision.Deferred -> FreshGrantDecision.Deferred(proposal.eligibleAtNanos)
            is PacingDecision.Eligible -> FreshGrantDecision.Grant(
                owner = this,
                generation = generation,
                grantNanos = nowNanos,
                frameRate = frameRate,
                nextPhase = proposal.nextPhase,
                nextRequiredGapNanos = proposal.nextRequiredGapNanos,
            )
        }
    }

    internal fun commitFreshRead(read: SessionReadBridge, grant: FreshGrantDecision.Grant) {
        check(grant.isCurrent(this) && (uninstalledRead === read) && (installedRead == null) && (currentRecord == null))
        val cadence = cadenceHistory(grant.frameRate, grant.grantNanos, grant.nextPhase, grant.nextRequiredGapNanos)
        uninstalledRead = null
        installedRead = read
        currentRecord = read.record
        read.captureGrantNanos = grant.grantNanos
        lastFreshGrantNanos = grant.grantNanos
        captureCadenceHistory = cadence
        pacingWake = null
        changed()
    }

    internal fun clearProduction(expectedRead: SessionReadBridge?, expectedRecord: SessionProductionRecord): SessionProductionRecord? {
        if ((installedRead !== expectedRead) || (currentRecord !== expectedRecord)) return null
        if ((expectedRead != null) && (expectedRead.record !== expectedRecord)) return null
        installedRead = null
        currentRecord = null
        changed()
        return expectedRecord
    }

    internal fun clearReadKeepProduction(expectedRead: SessionReadBridge, expectedRecord: SessionProductionRecord): Boolean {
        if ((installedRead !== expectedRead) || (currentRecord !== expectedRecord)) return false
        installedRead = null
        changed()
        return true
    }

    internal fun resetForFrameRateChange() {
        lastFreshGrantNanos = null
        captureCadenceHistory = null
        pacingWake = null
        changed()
    }

    internal val hasMaterializedProduction: Boolean
        get() = (uninstalledRead != null) || (currentRecord != null)

    internal fun currentRecordMatches(expected: SessionProductionRecord): Boolean = currentRecord === expected

    internal fun matchesInstalledRead(expected: SessionReadBridge): Boolean =
        !terminalCommitted && uninstalledRead == null && installedRead === expected && currentRecord === expected.record

    internal fun armPacingWake(targetNanos: Long, configRevision: Long): PacingWake? {
        require((targetNanos >= 0L) && (configRevision > 0L))
        if (terminalCommitted) return null
        val installed = pacingWake
        if ((installed != null) && (installed.targetNanos <= targetNanos)) return null
        val wake = PacingWake(targetNanos, configRevision)
        pacingWake = wake
        changed()
        return wake
    }

    internal fun currentPacingWake(): PacingWake? = pacingWake

    internal fun clearPacingWake(expected: PacingWake): Boolean {
        if (pacingWake !== expected) return false
        pacingWake = null
        changed()
        return true
    }

    internal fun suppressPacingWake() {
        if (pacingWake == null) return
        pacingWake = null
        changed()
    }

    internal fun recordReadback(durationNanos: Long) {
        if (terminalCommitted) return
        statsAccumulator.recordReadback(durationNanos)
        statsChanged()
        changed()
    }

    internal fun recordStaleProductionDrop() = recordStatsMutation(SessionStatsAccumulator::recordStaleProductionDrop)

    internal fun recordFailedProductionDrop() = recordStatsMutation(SessionStatsAccumulator::recordFailedProductionDrop)

    /**
     * Uses [sampleNanos] to check for one elapsed second since the last committed ordinary sample, initially session
     * creation. Control checks during ordinary work without a separate timer. Committing a changed snapshot advances
     * cadence before the separate Flow assignment.
     */
    internal fun prepareStatsPublication(sampleNanos: Long): StatsCandidate? {
        require(sampleNanos >= 0L)
        val accounting = statsAccumulator
        if (!accounting.hasUnpublishedChanges || terminalCommitted) return null
        val eligibleAt = Math.addExact(lastStatsPublicationNanos, NANOS_PER_SECOND)
        if (sampleNanos < eligibleAt) return null
        return StatsCandidate(this, statsGeneration, accounting.snapshot(), sampleNanos)
    }

    internal fun commitStatsPublication(candidate: StatsCandidate) {
        check(candidate.isCurrent(this))
        statsAccumulator.markSnapshotCommitted()
        lastStatsPublicationNanos = candidate.sampleNanos
        statsChanged()
        changed()
    }

    internal fun quarantineRead(): QuarantinedRead =
        QuarantinedRead(uninstalledRead, installedRead, currentRecord).also { readQuarantine = it }

    internal fun prepareTerminal(quarantine: QuarantinedRead? = null): TerminalSnapshot {
        check(!terminalCommitted)
        check(readQuarantine === quarantine)
        if (quarantine == null) {
            check((uninstalledRead == null) || ((installedRead == null) && (currentRecord == null)))
            check((installedRead == null) || (installedRead?.record === currentRecord))
        } else {
            check(uninstalledRead === quarantine.uninstalledRead && installedRead === quarantine.installedRead && currentRecord === quarantine.record)
        }
        val finalStats = statsAccumulator.snapshot()
        return TerminalSnapshot(
            owner = this,
            generation = generation,
            uninstalledRead = uninstalledRead,
            installedRead = installedRead,
            currentRecord = currentRecord,
            finalStats = finalStats,
            quarantine = quarantine,
        )
    }

    internal fun commitTerminal(candidate: TerminalSnapshot) {
        if (candidate.quarantine == null) {
            uninstalledRead = null
            installedRead = null
            currentRecord = null
        }
        pacingWake = null
        terminalCommitted = true
        changed()
    }

    private fun cadenceHistory(frameRate: FrameRate, grantNanos: Long, nextPhase: Int?, nextRequiredGapNanos: Long): CadenceHistory? =
        if (frameRate is FrameRate.MaxFps) {
            CadenceHistory(grantNanos, checkNotNull(nextPhase), nextRequiredGapNanos)
        } else {
            null
        }

    private inline fun recordStatsMutation(mutation: (SessionStatsAccumulator) -> Unit) {
        if (terminalCommitted) return
        mutation(statsAccumulator)
        statsChanged()
        changed()
    }

    private fun statsChanged() {
        statsGeneration += 1L
    }

    private fun changed() {
        generation += 1L
    }
}
