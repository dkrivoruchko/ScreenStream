package io.screenstream.capture.internal.capture

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class SourceAvailabilityReservationTest {
    // Verification: CAP-02
    @Test
    fun sourceSignalsCoalesceAndSettlementControlsTheNextReservation() {
        val availability = SourceAvailability()

        assertFalse(availability.tryReserve())
        assertTrue(availability.markAvailable())
        assertFalse(availability.markAvailable())
        assertTrue(availability.tryReserve())
        assertFalse(availability.tryReserve())
        // Model the reservation transition directly. Real callbacks and reads share the Capture handler.
        assertFalse(availability.markAvailable())

        availability.settleReservation(sourceMayHaveBeenConsumed = false)

        assertTrue(availability.tryReserve())
        availability.settleReservation(sourceMayHaveBeenConsumed = true)
        assertFalse(availability.tryReserve())

        assertTrue(availability.markAvailable())
        assertTrue(availability.tryReserve())
    }
}
