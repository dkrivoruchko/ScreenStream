package io.screenstream.vnc.access

import android.os.SystemClock
import io.screenstream.vnc.settings.AccessSettings
import java.net.InetAddress
import kotlin.time.Duration.Companion.minutes

/**
 * Limits failed logins per peer IP for one mode entry, across both profiles and all listening addresses.
 * A full table refuses new peers instead of evicting live records.
 */
internal class LoginLimiter {
    private class FailureRecord(val failures: Int, val expiresAtMillis: Long) {
        fun isExpired(nowMillis: Long) = nowMillis >= expiresAtMillis
    }

    private val recordsByPeer = HashMap<InetAddress, FailureRecord>()
    private var enabled = true
    private var blockDuration = AccessSettings.DEFAULT_BLOCK_MINUTES.minutes

    @Synchronized
    fun configure(enabled: Boolean, blockMinutes: Int) {
        // Disabling the limiter clears all records. Changing the block duration leaves existing deadlines intact.
        this.enabled = enabled
        blockDuration = blockMinutes.minutes
        if (!enabled) recordsByPeer.clear()
    }

    /** Preliminary admission reserves no space. [verify] rechecks the peer and capacity. */
    @Synchronized
    fun allows(peer: InetAddress): Boolean = !enabled || canAttempt(peer, SystemClock.elapsedRealtime())

    /**
     * The selector serializes configuration changes and connection retirement with login decisions.
     * Admission, verification and recording share one lock. Keep [credentialsMatch] limited to
     * bounded local work such as encoding the expected password and comparing bytes.
     */
    @Synchronized
    fun verify(peer: InetAddress, credentialsMatch: () -> Boolean): Boolean {
        if (!enabled) return credentialsMatch()
        val nowMillis = SystemClock.elapsedRealtime()
        if (!canAttempt(peer, nowMillis)) return false
        if (credentialsMatch()) {
            recordsByPeer.remove(peer)
            return true
        }

        val failures = (recordsByPeer[peer]?.failures ?: 0) + 1
        val recordDuration = if (failures == MAX_FAILURES) blockDuration else FAILURE_IDLE_TIMEOUT
        recordsByPeer[peer] = FailureRecord(failures, nowMillis + recordDuration.inWholeMilliseconds)
        return false
    }

    private fun canAttempt(peer: InetAddress, nowMillis: Long): Boolean {
        val record = recordsByPeer[peer]
        if (record != null) {
            if (!record.isExpired(nowMillis)) return record.failures < MAX_FAILURES
            recordsByPeer.remove(peer)
        }
        // Only new peers need space. Never evict a live record to admit one.
        if (recordsByPeer.size == MAX_PEERS) {
            recordsByPeer.values.removeAll { it.isExpired(nowMillis) }
        }
        return recordsByPeer.size < MAX_PEERS
    }

    private companion object {
        const val MAX_PEERS = 1024
        const val MAX_FAILURES = 5
        val FAILURE_IDLE_TIMEOUT = 15.minutes
    }
}
