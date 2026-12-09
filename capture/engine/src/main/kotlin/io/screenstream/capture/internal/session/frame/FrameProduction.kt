package io.screenstream.capture.internal.session.frame

import io.screenstream.capture.FrameRate
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.internal.capture.CaptureReadResult
import io.screenstream.capture.internal.runtime.NANOS_PER_SECOND
import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.sink.Rgba8888Layout
import io.screenstream.capture.sink.RgbaLoan

/**
 * Tracks one frame through read installation, handback and any deferred completion. The frame record can
 * outlive the read bridge. Committing the terminal snapshot freezes cadence and statistics independently of
 * loan settlement.
 *
 * Callers hold the session gate.
 */
internal class FrameProduction(creationElapsedRealtimeNanos: Long) {
    internal sealed interface FreshGrantDecision {
        data object InvalidEvidence : FreshGrantDecision
        class Deferred(internal val targetNanos: Long) : FreshGrantDecision

        /**
         * [grantNanos] is sampled before borrowing. The submission keeps that time even if the image is latched
         * later. Only read installation commits cadence. A rate reset or terminal freeze invalidates the proposal.
         * Once installed, the grant itself supplies the timestamp and any MaxFps phase and gap for the next read.
         */
        class Grant(
            private val owner: FrameProduction,
            private val cadenceGeneration: Long,
            internal val grantNanos: Long,
            frameRate: FrameRate,
            internal val phase: Int = 0,
            internal val requiredGapNanos: Long = 0L,
        ) : FreshGrantDecision {
            internal val hasMaxFpsHistory: Boolean = frameRate is FrameRate.MaxFps

            internal fun isCurrent(expectedOwner: FrameProduction): Boolean =
                (owner === expectedOwner) && !expectedOwner.terminalCommitted && (cadenceGeneration == expectedOwner.cadenceGeneration)
        }
    }

    internal class StatsCandidate(
        private val owner: FrameProduction,
        private val statsGeneration: Long,
        internal val stats: ScreenCaptureStats,
        internal val sampleNanos: Long,
    ) {
        internal fun isCurrent(expectedOwner: FrameProduction): Boolean = (owner === expectedOwner) &&
                (statsGeneration == expectedOwner.statsGeneration) &&
                expectedOwner.statsAccumulator.hasUncommittedChanges && !expectedOwner.terminalCommitted
    }

    internal class PacingWake(internal val targetNanos: Long, internal val configRevision: Long)

    internal class QuarantinedRead(
        internal val uninstalledRead: CaptureReadBridge?,
        internal val installedRead: CaptureReadBridge?,
        internal val record: FrameRecord?,
    )

    internal class TerminalSnapshot(
        private val owner: FrameProduction,
        private val generation: Long,
        internal val uninstalledRead: CaptureReadBridge?,
        internal val installedRead: CaptureReadBridge?,
        internal val currentRecord: FrameRecord?,
        internal val finalStats: ScreenCaptureStats,
        internal val quarantine: QuarantinedRead?,
    ) {
        internal fun isCurrent(expectedOwner: FrameProduction): Boolean = (owner === expectedOwner) &&
                (generation == expectedOwner.generation) && !expectedOwner.terminalCommitted &&
                (expectedOwner.uninstalledRead === uninstalledRead) && (expectedOwner.installedRead === installedRead) &&
                (expectedOwner.currentRecord === currentRecord) && (expectedOwner.readQuarantine === quarantine)
    }

    private val statsAccumulator = CaptureStatsAccumulator()
    private var generation = 0L
    private var statsGeneration = 0L
    private var cadenceGeneration = 0L
    private var lastCommittedStatsSampleNanos = creationElapsedRealtimeNanos
    private var lastFreshGrant: FreshGrantDecision.Grant? = null
    private var installedRead: CaptureReadBridge? = null
    private var uninstalledRead: CaptureReadBridge? = null
    private var currentRecord: FrameRecord? = null
    private var readQuarantine: QuarantinedRead? = null
    private var pacingWake: PacingWake? = null
    private var terminalCommitted = false

    init {
        require(creationElapsedRealtimeNanos >= 0L)
    }

    internal fun allocateRecord(
        configRevision: Long,
        captureRevision: CaptureRevision,
    ): FrameRecord {
        require(configRevision > 0L)
        check(!terminalCommitted && !hasTrackedFrame)
        val record = FrameRecord(this, configRevision, captureRevision)
        advanceGeneration()
        return record
    }

    internal fun createUninstalledRead(
        record: FrameRecord,
        loan: RgbaLoan,
        layout: Rgba8888Layout,
        readReturnCallback: (CaptureReadBridge, CaptureReadResult) -> Unit,
    ): CaptureReadBridge {
        check(!terminalCommitted && (uninstalledRead == null) && (installedRead == null) && (currentRecord == null))
        require(record.belongsTo(this))
        require(layout.acceptsReadbackBuffer(loan.buffer))
        val read = CaptureReadBridge(record, loan, readReturnCallback)
        uninstalledRead = read
        advanceGeneration()
        return read
    }

    internal fun clearUninstalledRead(expected: CaptureReadBridge): CaptureReadBridge? {
        if (uninstalledRead !== expected) return null
        uninstalledRead = null
        advanceGeneration()
        return expected
    }

    internal fun prepareFreshGrant(frameRate: FrameRate, nowNanos: Long): FreshGrantDecision {
        if (terminalCommitted) return FreshGrantDecision.InvalidEvidence
        return PacingCalculator.evaluateFreshGrant(this, cadenceGeneration, frameRate, nowNanos, lastFreshGrant)
    }

    internal fun commitFreshRead(read: CaptureReadBridge, grant: FreshGrantDecision.Grant) {
        check(grant.isCurrent(this) && (uninstalledRead === read) && (installedRead == null) && (currentRecord == null))
        uninstalledRead = null
        installedRead = read
        currentRecord = read.record
        lastFreshGrant = grant
        cadenceGeneration += 1L
        pacingWake = null
        advanceGeneration()
    }

    internal fun clearProduction(expectedRead: CaptureReadBridge?, expectedRecord: FrameRecord): FrameRecord? {
        if ((installedRead !== expectedRead) || (currentRecord !== expectedRecord)) return null
        if ((expectedRead != null) && (expectedRead.record !== expectedRecord)) return null
        installedRead = null
        currentRecord = null
        advanceGeneration()
        return expectedRecord
    }

    internal fun clearReadKeepingRecord(expectedRead: CaptureReadBridge, expectedRecord: FrameRecord): Boolean {
        if ((installedRead !== expectedRead) || (currentRecord !== expectedRecord)) return false
        installedRead = null
        advanceGeneration()
        return true
    }

    internal fun resetForFrameRateChange() {
        lastFreshGrant = null
        cadenceGeneration += 1L
        pacingWake = null
        advanceGeneration()
    }

    internal val hasTrackedFrame: Boolean
        get() = (uninstalledRead != null) || (currentRecord != null)

    internal fun currentRecordMatches(expected: FrameRecord): Boolean = currentRecord === expected

    internal fun matchesInstalledRead(expected: CaptureReadBridge): Boolean =
        !terminalCommitted && uninstalledRead == null && installedRead === expected && currentRecord === expected.record

    internal fun armPacingWake(targetNanos: Long, configRevision: Long): PacingWake? {
        require((targetNanos >= 0L) && (configRevision > 0L))
        if (terminalCommitted) return null
        val currentWake = pacingWake
        if ((currentWake != null) && (currentWake.targetNanos <= targetNanos)) return null
        val wake = PacingWake(targetNanos, configRevision)
        pacingWake = wake
        advanceGeneration()
        return wake
    }

    internal fun currentPacingWake(): PacingWake? = pacingWake

    internal fun clearPacingWake(expected: PacingWake): Boolean {
        if (pacingWake !== expected) return false
        pacingWake = null
        advanceGeneration()
        return true
    }

    internal fun suppressPacingWake() {
        if (pacingWake == null) return
        pacingWake = null
        advanceGeneration()
    }

    internal fun recordReadback(durationNanos: Long) = recordStatsMutation { it.recordReadback(durationNanos) }

    internal fun recordStaleInputDrop() = recordStatsMutation(CaptureStatsAccumulator::recordStaleInputDrop)

    internal fun recordFailedInputDrop() = recordStatsMutation(CaptureStatsAccumulator::recordFailedInputDrop)

    /**
     * Uses [sampleNanos] to check for one elapsed second since the last committed ordinary sample, initially session
     * creation. Control checks during ordinary work without a separate timer. Committing a changed snapshot advances
     * cadence before the separate Flow assignment.
     */
    internal fun prepareStatsPublication(sampleNanos: Long): StatsCandidate? {
        require(sampleNanos >= 0L)
        val accounting = statsAccumulator
        if (!accounting.hasUncommittedChanges || terminalCommitted) return null
        val eligibleAtNanos = Math.addExact(lastCommittedStatsSampleNanos, NANOS_PER_SECOND)
        if (sampleNanos < eligibleAtNanos) return null
        return StatsCandidate(this, statsGeneration, accounting.snapshot(), sampleNanos)
    }

    internal fun commitStatsPublication(candidate: StatsCandidate) {
        check(candidate.isCurrent(this))
        statsAccumulator.markSnapshotCommitted()
        lastCommittedStatsSampleNanos = candidate.sampleNanos
        advanceStatsGeneration()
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
        lastFreshGrant = null
        pacingWake = null
        terminalCommitted = true
        advanceGeneration()
    }

    private inline fun recordStatsMutation(mutation: (CaptureStatsAccumulator) -> Unit) {
        if (terminalCommitted) return
        mutation(statsAccumulator)
        advanceStatsGeneration()
    }

    private fun advanceStatsGeneration() {
        statsGeneration += 1L
        advanceGeneration()
    }

    private fun advanceGeneration() {
        generation += 1L
    }
}

/**
 * Internal identity of a single frame. A late read or handback keeps its original configuration and capture
 * revision. A submission retained by the sink must never hold this record or its owner.
 */
internal class FrameRecord(
    private val owner: FrameProduction,
    internal val configRevision: Long,
    internal val captureRevision: CaptureRevision,
) {
    init {
        require(configRevision > 0L)
    }

    internal fun belongsTo(expectedOwner: FrameProduction): Boolean = owner === expectedOwner
}
