package io.screenstream.capture.internal.session.production

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.nanoseconds

internal class SessionProductionStatsTest {
    // Verification: SES-07
    @Test
    fun statsEligibilityUsesCaptureActivityAndCountsEqualDurationSamples() {
        val production = SessionProduction(10L)
        production.recordReadback(3L)
        assertNull(production.prepareStatsPublication(1_000_000_009L))
        assertNotNull(production.prepareStatsPublication(1_000_000_010L))

        val first = assertNotNull(production.prepareStatsPublication(1_250_000_010L))
        assertEquals(1L, first.stats.capturedFrameCount)
        production.commitStatsPublication(first)

        production.recordReadback(3L)
        assertNull(production.prepareStatsPublication(2_000_000_010L))
        assertNull(production.prepareStatsPublication(2_250_000_009L))
        val second = assertNotNull(production.prepareStatsPublication(2_250_000_010L))
        assertEquals(2L, second.stats.capturedFrameCount)
        assertEquals(3.nanoseconds, second.stats.averageReadbackDuration)
        production.commitStatsPublication(second)

        assertNull(production.prepareStatsPublication(3_250_000_010L))
    }
}
