package io.screenstream.capture.internal.capture

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class SourceAvailabilityTest {
    @Test
    fun repeatedSignalsOfferOneReservationUntilAConsumingReadSettles() {
        val source = SourceAvailability()
        assertFalse(source.tryReserve())
        assertTrue(source.tryMarkAvailable())
        assertFalse(source.tryMarkAvailable())
        assertTrue(source.tryReserve())
        assertFalse(source.tryReserve())
        // Exercise coalescing directly. Real frame callbacks and reads share the capture handler.
        assertFalse(source.tryMarkAvailable())
        source.settleReservation(sourceMayHaveBeenConsumed = true)

        assertFalse(source.tryReserve())
        assertTrue(source.tryMarkAvailable())
        assertTrue(source.tryReserve())
    }

    @Test
    fun nonConsumingReadRestoresTheOpportunityWithoutAnotherSignal() {
        val source = SourceAvailability()
        assertTrue(source.tryMarkAvailable())
        assertTrue(source.tryReserve())
        assertFalse(source.tryMarkAvailable())
        source.settleReservation(sourceMayHaveBeenConsumed = false)

        assertTrue(source.isAvailable)
        assertTrue(source.tryReserve())
        source.settleReservation(sourceMayHaveBeenConsumed = true)
        assertFalse(source.tryReserve())
    }

    @Test
    fun settlementWithoutReservationCannotCreateOrRemoveAnOpportunity() {
        val source = SourceAvailability()
        assertFailsWith<IllegalStateException> { source.settleReservation(sourceMayHaveBeenConsumed = false) }
        assertFalse(source.tryReserve())
        assertTrue(source.tryMarkAvailable())
        assertFailsWith<IllegalStateException> { source.settleReservation(sourceMayHaveBeenConsumed = true) }
        assertTrue(source.tryReserve())
    }

    @Test
    fun duplicateSettlementLeavesAnotherTargetsOpportunityIntact() {
        val first = SourceAvailability()
        val second = SourceAvailability()
        assertTrue(first.tryMarkAvailable())
        assertTrue(first.tryReserve())
        assertTrue(second.tryMarkAvailable())
        first.settleReservation(sourceMayHaveBeenConsumed = true)

        assertFailsWith<IllegalStateException> { first.settleReservation(sourceMayHaveBeenConsumed = false) }
        assertFalse(first.tryReserve())
        assertTrue(second.tryReserve())
        second.settleReservation(sourceMayHaveBeenConsumed = false)
        assertTrue(second.isAvailable)
    }
}
