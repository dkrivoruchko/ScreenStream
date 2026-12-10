package io.screenstream.vnc.rfb.framebuffer

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Reserves payload allocation across peers before encoding, then accounts for the array held during delivery. */
internal class RfbUpdatePayloadBudget {
    // Serialize reservations so frequent small updates cannot starve a larger rectangle.
    private val reservationOrder = Mutex()
    private val availableBytes = MutableStateFlow(MAX_PAYLOAD_BYTES)

    suspend fun withReservation(byteCount: Int, encodeAndSend: suspend (retainBytes: (Int) -> Unit) -> Boolean): Boolean {
        require(byteCount in 1..MAX_PAYLOAD_BYTES)
        val reserved = reservationOrder.withLock {
            val available = availableBytes.first { it == STOPPED || it >= byteCount }
            if (available == STOPPED) return@withLock false
            availableBytes.updateAndGet { if (it == STOPPED) it else it - byteCount } != STOPPED
        }
        if (!reserved) return false

        var heldBytes = byteCount
        try {
            return encodeAndSend { retained ->
                check(retained in 1..heldBytes)
                val released = heldBytes - retained
                heldBytes = retained
                release(released)
            }
        } finally {
            release(heldBytes)
        }
    }

    fun stop() {
        availableBytes.value = STOPPED
    }

    private fun release(byteCount: Int) {
        availableBytes.update { if (it == STOPPED) it else it + byteCount }
    }

    private companion object {
        // One largest ZRLE encode can briefly hold a little over 72 MiB across its chunks and final array.
        const val MAX_PAYLOAD_BYTES = 80 * 1024 * 1024
        const val STOPPED = -1
    }
}
