package io.screenstream.vnc.access

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import io.screenstream.shared.logging.Logger
import io.screenstream.vnc.access.VncTlsIdentity.LoadResult
import io.screenstream.vnc.access.VncTlsIdentity.Loaded
import io.screenstream.vnc.access.VncTlsIdentity.Loss
import io.screenstream.vnc.access.VncTlsIdentity.Retry
import io.screenstream.vnc.access.VncTlsIdentity.Unavailable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The controller loop owns identity adoption, loss confirmation and retry scheduling. */
internal class VncIdentityRecovery(
    private val logger: (() -> Logger)? = null,
    private val onCleanupFailure: (Throwable) -> Unit = {},
) {
    private var warned = false
    private var reported = false
    var current: VncTlsIdentity? = null
        private set

    // A retired identity can outlive its right to report failure, including after a failed renewal.
    private var failureSource: VncTlsIdentity? = null
    private var previousLoss: Loss? = null
    val needsProvisioning: Boolean get() = current == null && (previousLoss == null || previousLoss == Loss.Missing)
    var hasFailed = false
        private set
    var confirmedLoss: Loss? = null
        private set

    private var retryDelay = INITIAL_RETRY_DELAY
    var retryPolicy = Retry.Backoff
        private set
    var retryAtElapsedMillis = 0L
        private set

    // Cancelled retry workers can still be unregistering when the Service is destroyed.
    @Volatile
    var cleanupFailed = false
        private set

    /**
     * The identity cached while VncAuth was active may no longer match the stored key.
     * Retire it so TLS admission waits for a reload.
     */
    fun retireForTlsActivation() {
        if (current?.available != true) return
        failureSource = null
        current?.retire()
        retryAtElapsedMillis = 0L
    }

    fun retireForRenewal() {
        previousLoss = null
        confirmedLoss = null
        failureSource = null
        current?.retire()
    }

    fun onUnavailable(source: VncTlsIdentity, failure: Unavailable) {
        if (source !== failureSource) return
        failureSource = null
        scheduleRetry(failure)
        reportFailure(failure, "verify")
    }

    fun applyLoadResult(result: LoadResult, canReplaceCertificate: Boolean) {
        when (result) {
            is Loaded -> {
                val previous = current
                if (!canReplaceCertificate && previous != null && result.identity.certificate != previous.certificate) {
                    // Defer a different certificate while capture or another setup edit owns the current configuration.
                    scheduleRetry(Unavailable())
                    return
                }
                if (result.renewalFailure != null) {
                    reportFailure(result.renewalFailure, "renew")
                } else {
                    warned = false
                    reported = false
                }
                current = result.identity
                failureSource = result.identity
                previousLoss = null
                confirmedLoss = null
                hasFailed = false
                retryAtElapsedMillis = Long.MAX_VALUE
                retryDelay = INITIAL_RETRY_DELAY
                retryPolicy = Retry.Backoff
            }

            is Unavailable -> {
                scheduleRetry(result)
                reportFailure(result, if (result.generating) "generate" else "load")
            }
        }
    }

    private fun reportFailure(failure: Unavailable, operation: String) {
        if (logger == null || reported) return
        val cause = failure.cause
        val reason = when (failure.loss) {
            Loss.Missing -> if (current == null && !failure.generating) return else "Missing"
            Loss.Corrupted -> "Corrupted"
            Loss.Invalidated -> "Invalidated"
            is Loss.InvalidSelfSignature -> "InvalidSelfSignature"
            null -> if (cause == null && failure.retry == Retry.Backoff) return else "Unavailable"
        }
        val generationFailed = failure.generating && !failure.transientBackoff && failure.retry == Retry.Backoff
        val actionable = generationFailed || failure.retry == Retry.Stop || confirmedLoss == Loss.Corrupted
        val message = "VNC TLS identity unavailable: operation=$operation, reason=$reason, retry=${failure.retry}, type=${cause?.javaClass?.name ?: "none"}"
        if (actionable && cause != null) {
            reported = true
            val sanitized = Exception("VNC TLS identity unavailable").apply { stackTrace = cause.stackTrace }
            logger().e("TLS.identity", message, sanitized)
        } else if (!warned) {
            warned = true
            logger().w("TLS.identity", message)
        }
    }

    private fun scheduleRetry(failure: Unavailable) {
        // A service failure can look like an absent key. Confirm loss only after two consecutive identical observations.
        confirmedLoss = failure.loss?.takeIf { it == previousLoss }
        previousLoss = failure.loss
        hasFailed = current != null || failure.loss != Loss.Missing
        retryPolicy = failure.retry
        val now = SystemClock.elapsedRealtime()
        val delay = if (failure.loss == null) retryDelay else INITIAL_RETRY_DELAY
        // Confirming absence after a failed generation must not reset the next failure's backoff.
        if (failure.loss == null) retryDelay = minOf(delay * 2, MAX_RETRY_DELAY)
        retryAtElapsedMillis = if (failure.retry == Retry.Stop) {
            Long.MAX_VALUE
        } else {
            now + maxOf(delay.inWholeMilliseconds, failure.minimumDelayMillis).coerceAtMost(Long.MAX_VALUE - now)
        }
    }

    /** Waits for unlock or validated connectivity. Rechecks after registration and polls in case callbacks fail. */
    suspend fun awaitRetryPermission(context: Context, policy: Retry) {
        val changes = Channel<Unit>(Channel.CONFLATED)
        val unregister = try {
            watchRetryCondition(context, policy) { changes.trySend(Unit) }
        } catch (_: RuntimeException) {
            null
        }
        try {
            while (!canRetry(context, policy)) {
                // Callback delivery or registration may fail on a particular device.
                withTimeoutOrNull(MAX_RETRY_DELAY) { changes.receive() }
            }
        } finally {
            changes.close()
            try {
                unregister?.invoke()
            } catch (error: RuntimeException) {
                cleanupFailed = true
                onCleanupFailure(error)
            }
        }
    }

    private fun watchRetryCondition(context: Context, policy: Retry, changed: () -> Unit): () -> Unit {
        if (policy == Retry.Unlock) {
            val applicationContext = context.applicationContext
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) = changed()
            }
            try {
                applicationContext.registerReceiver(receiver, IntentFilter(Intent.ACTION_USER_PRESENT))
            } catch (failure: RuntimeException) {
                // Android can retain the local receiver before the system registration fails.
                try {
                    applicationContext.unregisterReceiver(receiver)
                } catch (_: IllegalArgumentException) {
                    // Registration failed before the receiver was retained.
                } catch (error: RuntimeException) {
                    cleanupFailed = true
                    onCleanupFailure(error)
                }
                throw failure
            }
            return { applicationContext.unregisterReceiver(receiver) }
        }

        val manager = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = changed()

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = changed()
        }
        manager.registerDefaultNetworkCallback(callback)
        return { manager.unregisterNetworkCallback(callback) }
    }

    private fun canRetry(context: Context, policy: Retry): Boolean = try {
        when (policy) {
            Retry.Connectivity -> {
                val manager = context.getSystemService(ConnectivityManager::class.java)
                manager?.getNetworkCapabilities(manager.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
            }

            Retry.Unlock -> context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == false
            Retry.Backoff -> true
            Retry.Stop -> false
        }
    } catch (_: RuntimeException) {
        false
    }

    private companion object {
        val INITIAL_RETRY_DELAY = 5.seconds
        val MAX_RETRY_DELAY = 5.minutes
    }
}
