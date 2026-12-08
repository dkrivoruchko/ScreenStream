package io.screenstream.capture.internal.session.production

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.nanoseconds

internal class SessionProductionStatsTest {
    // Verification: SES-07
    @Test
    fun statsEligibilityUsesCaptureActivityAndCountsEqualDurationSamples() {
        val production = SessionProduction(10L)
        production.recordReadback(3L)
        assertNull(production.prepareStatsPublication(1_000_000_009L))
        val first = checkNotNull(production.prepareStatsPublication(1_000_000_010L))
        assertEquals(1L, first.stats.capturedFrameCount)
        production.commitStatsPublication(first)
        assertNull(production.prepareStatsPublication(2_000_000_010L))
        production.recordReadback(3L)
        val second = checkNotNull(production.prepareStatsPublication(2_000_000_010L))
        assertEquals(2L, second.stats.capturedFrameCount)
        assertEquals(3.nanoseconds, second.stats.averageReadbackDuration)
    }
}
