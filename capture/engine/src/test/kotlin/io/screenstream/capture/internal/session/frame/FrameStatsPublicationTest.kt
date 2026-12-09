package io.screenstream.capture.internal.session.frame

import io.screenstream.capture.ScreenCaptureStats
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.nanoseconds

internal class FrameStatsPublicationTest {
    @Test
    fun onlyCommittedSamplesAdvanceThePublicationDeadline() {
        val production = FrameProduction(10L)
        production.recordReadback(3L)
        assertNull(production.prepareStatsPublication(1_000_000_009L))
        val uncommitted = assertNotNull(production.prepareStatsPublication(1_000_000_010L))
        assertTrue(uncommitted.isCurrent(production))
        val first = assertNotNull(production.prepareStatsPublication(1_250_000_010L))
        assertEquals(1L, first.stats.capturedFrameCount)
        production.commitStatsPublication(first)
        assertFalse(uncommitted.isCurrent(production))

        production.recordReadback(3L)
        assertNull(production.prepareStatsPublication(2_000_000_010L))
        assertNull(production.prepareStatsPublication(2_250_000_009L))
        val second = assertNotNull(production.prepareStatsPublication(2_250_000_010L))
        assertEquals(ScreenCaptureStats.create(2L, 3.nanoseconds, 0L, 0L), second.stats)
        production.commitStatsPublication(second)
        assertNull(production.prepareStatsPublication(3_250_000_010L))
        production.recordFailedInputDrop()
        val dropOnly = assertNotNull(production.prepareStatsPublication(3_250_000_010L))
        assertEquals(ScreenCaptureStats.create(2L, 3.nanoseconds, 0L, 1L), dropOnly.stats)
    }

    @Test
    fun foreignCandidateCannotConsumePendingStatistics() {
        val production = FrameProduction(0L)
        val other = FrameProduction(0L)
        other.recordReadback(4L)
        production.recordReadback(4L)
        val old = assertNotNull(production.prepareStatsPublication(1_000_000_000L))
        assertFailsWith<IllegalStateException> { other.commitStatsPublication(old) }
        val own = assertNotNull(other.prepareStatsPublication(1_000_000_000L))
        assertEquals(ScreenCaptureStats.create(1L, 4.nanoseconds, 0L, 0L), own.stats)
        other.commitStatsPublication(own)
        assertTrue(old.isCurrent(production))
    }

    @Test
    fun staleCandidatesCannotPublishNewDropsOrOverwriteFinalStatistics() {
        val production = FrameProduction(0L)
        production.recordReadback(4L)
        val old = assertNotNull(production.prepareStatsPublication(1_000_000_000L))
        production.recordStaleInputDrop()
        assertFailsWith<IllegalStateException> { production.commitStatsPublication(old) }
        val due = assertNotNull(production.prepareStatsPublication(1_000_000_000L))
        val terminal = production.prepareTerminal()
        assertTrue(terminal.isCurrent(production))
        production.commitTerminal(terminal)
        assertFailsWith<IllegalStateException> { production.commitStatsPublication(due) }
        production.recordReadback(13L)
        production.recordFailedInputDrop()
        assertNull(production.prepareStatsPublication(2_000_000_000L))
        assertEquals(ScreenCaptureStats.create(1L, 4.nanoseconds, 1L, 0L), terminal.finalStats)
    }

    @Test
    fun invalidSampleDoesNotConsumePendingDrops() {
        val production = FrameProduction(0L)
        production.recordFailedInputDrop()
        assertFailsWith<IllegalArgumentException> { production.prepareStatsPublication(-1L) }
        val due = assertNotNull(production.prepareStatsPublication(1_000_000_000L))
        assertEquals(ScreenCaptureStats.create(0L, null, 0L, 1L), due.stats)
    }

    @Test
    fun deadlineOverflowStillAllowsFinalAccounting() {
        val production = FrameProduction(Long.MAX_VALUE - 1L)
        production.recordFailedInputDrop()
        assertFailsWith<IllegalArgumentException> { production.prepareStatsPublication(-1L) }
        assertFailsWith<ArithmeticException> { production.prepareStatsPublication(Long.MAX_VALUE) }
        assertEquals(ScreenCaptureStats.create(0L, null, 0L, 1L), production.prepareTerminal().finalStats)
    }
}
