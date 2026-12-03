package io.screenstream.capture.internal.session.production

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.time.Duration.Companion.nanoseconds

internal class SessionProductionStatsTest {
    // Verification: SES-07
    @Test
    fun ordinaryStatsWaitForNaturalOneSecondCadenceAndClearDirtyStateOnCommit() {
        val production = SessionProduction(creationElapsedRealtimeNanos = 0L)
        production.recordConsumerBusy()

        assertNull(production.prepareStats(publicationNanos = 999_999_999L))
        val first = production.prepareStats(publicationNanos = 1_000_000_000L)
            ?: error("dirty Stats were not cadence eligible")
        assertEquals(1L, first.stats.droppedDeliveries.byConsumerBusy)
        production.commitStatsPublication(first)
        assertNull(production.prepareStats(publicationNanos = 1_000_000_000L))

        production.recordCallbackFailure()
        assertNull(production.prepareStats(publicationNanos = 1_999_999_999L))
        val second = production.prepareStats(publicationNanos = 2_000_000_000L)
            ?: error("successor Stats were not cadence eligible")
        assertEquals(1L, second.stats.droppedDeliveries.byCallbackFailure)
    }

    // Verification: SES-07
    @Test
    fun unchangedPublicReadbackDoesNotConsumeStatsCadence() {
        val production = SessionProduction(creationElapsedRealtimeNanos = 0L)
        production.recordReadback(durationNanos = 1_000_000L)
        production.recordEncodeSuccess(durationNanos = 5L, encodedByteCount = 7)
        production.recordReadback(durationNanos = 1_000_000L)
        production.recordEncodeSuccess(durationNanos = 5L, encodedByteCount = 7)
        val first = production.prepareStats(publicationNanos = 1_000_000_000L)
            ?: error("initial Stats were not cadence eligible")
        assertEquals(1_000_000L.nanoseconds, first.stats.averageReadbackDuration)
        production.commitStatsPublication(first)

        production.recordReadback(durationNanos = 1_000_001L)
        assertNull(production.prepareStats(publicationNanos = 2_000_000_000L))

        production.recordEncodeSuccess(durationNanos = 5L, encodedByteCount = 7)
        val second = production.prepareStats(publicationNanos = 2_010_000_000L)
            ?: error("Stats were not cadence eligible after encoding")
        assertEquals(3L, second.stats.encodedFrameCount)
        assertEquals(first.stats.averageReadbackDuration, second.stats.averageReadbackDuration)

        // Both one-nanosecond increases contribute to the final rounded mean.
        production.recordReadback(durationNanos = 1_000_001L)
        assertEquals(1_000_001L.nanoseconds, production.prepareTerminal().finalStats.averageReadbackDuration)
    }

    // Verification: SES-07
    @Test
    fun terminalSnapshotFreezesFinalStatsAndIgnoresLaterAccounting() {
        val production = SessionProduction(creationElapsedRealtimeNanos = 0L)
        production.recordReadback(durationNanos = 3L)
        production.recordEncodeSuccess(durationNanos = 5L, encodedByteCount = 7)
        production.recordProductionFailure()

        val terminal = production.prepareTerminal()
        assertEquals(1L, terminal.finalStats.encodedFrameCount)
        assertEquals(1L, terminal.finalStats.frameProductionDrops.byFailure)
        assertEquals(0.0, terminal.finalStats.averageProducedFps, 0.0)
        production.commitTerminal(terminal)

        production.recordReadback(durationNanos = 30L)
        production.recordEncodeSuccess(durationNanos = 50L, encodedByteCount = 70)
        production.recordProductionFailure()
        production.recordConsumerBusy()
        assertNull(production.prepareStats(publicationNanos = Long.MAX_VALUE))
    }
}
