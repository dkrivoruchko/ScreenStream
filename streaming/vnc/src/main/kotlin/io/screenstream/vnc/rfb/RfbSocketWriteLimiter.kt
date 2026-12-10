package io.screenstream.vnc.rfb

import kotlinx.coroutines.channels.Channel

/** Queued writers suspend on admission so listener close can wake them before they enter blocking I/O. */
internal class RfbSocketWriteLimiter {
    private val permits = Channel<Unit>(MAX_CONCURRENT_WRITES, onUndeliveredElement = { returnPermit() })

    init {
        repeat(MAX_CONCURRENT_WRITES) { returnPermit() }
    }

    suspend fun withWritePermit(action: () -> Boolean): Boolean {
        if (permits.receiveCatching().isClosed) return false
        try {
            return action()
        } finally {
            returnPermit()
        }
    }

    fun stop() {
        permits.cancel()
    }

    private fun returnPermit() {
        permits.trySend(Unit)
    }

    private companion object {
        const val MAX_CONCURRENT_WRITES = 4
    }
}
