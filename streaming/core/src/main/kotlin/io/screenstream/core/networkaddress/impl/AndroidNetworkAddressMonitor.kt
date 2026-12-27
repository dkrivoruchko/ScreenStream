package io.screenstream.core.networkaddress.impl

import android.Manifest
import android.content.Context
import android.os.SystemClock
import androidx.annotation.RequiresPermission
import io.screenstream.core.networkaddress.NetworkAddressFilter
import io.screenstream.core.networkaddress.NetworkAddressMonitor
import io.screenstream.core.networkaddress.NetworkAddressMonitor.State
import io.screenstream.core.networkaddress.impl.AddressReconciler.Change
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds

internal class AndroidNetworkAddressMonitor(
    private val source: AddressSource,
    initialFilter: NetworkAddressFilter,
    private val clock: () -> Long,
    dispatcher: CoroutineDispatcher,
    private val ioDispatcher: CoroutineDispatcher,
) : NetworkAddressMonitor {

    @RequiresPermission(Manifest.permission.ACCESS_NETWORK_STATE)
    constructor(context: Context, filter: NetworkAddressFilter) : this(
        source = AndroidAddressSource(context),
        initialFilter = filter,
        clock = SystemClock::elapsedRealtime,
        dispatcher = Dispatchers.Default,
        ioDispatcher = Dispatchers.IO,
    )

    // Only wakeups are conflated. Apply each change under the gate and keep blocking reads outside it.
    private val gate = Any()
    private val wakeups = Channel<Unit>(Channel.CONFLATED)
    private val reconciler = AddressReconciler()
    private val published = MutableStateFlow(State())
    override val state: StateFlow<State> = published.asStateFlow()

    // The first incomplete read sets a fixed deadline. Null means discovery has settled.
    private var discoveryDeadline: Long? = Long.MAX_VALUE
    private var filter = initialFilter
    private var revision = 0L
    private var isScanning = false
    private var nextScanAt = 0L
    private var lastScanStartedAt = -RECHECK_INTERVAL_MILLIS
    private var retryDeadline = 0L
    private var followUpAt = Long.MAX_VALUE
    private var lossRescanAt = Long.MAX_VALUE
    private var lossRescanDeadline = 0L

    private val worker = CoroutineScope(dispatcher).async {
        coroutineScope {
            launch(ioDispatcher) { maintainRegistration { source.observeNetworks { handle, link -> applyChange { reconciler.updateNetwork(handle, link) } } } }
            launch(ioDispatcher) { maintainRegistration { source.observeTethering { types -> applyChange { now -> reconciler.updateTethering(types, now) } } } }
            try {
                while (isActive) {
                    val waitMillis = synchronized(gate) {
                        if (published.value.isClosed) return@coroutineScope
                        val now = clock()
                        if (expire(now)) publishObservations(now)
                        val dueAt = minOf(nextScanAt, followUpAt, lossRescanAt)
                        if (!isScanning && (dueAt <= now)) {
                            val knownInterfaceNames = reconciler.knownInterfaceNames()
                            val scanRevision = revision
                            isScanning = true
                            nextScanAt = Long.MAX_VALUE
                            if (now >= followUpAt) followUpAt = Long.MAX_VALUE
                            if (now >= lossRescanAt) scheduleNextLossRescan(now)
                            lastScanStartedAt = now
                            launch(ioDispatcher) { scan(knownInterfaceNames, scanRevision) }
                        }
                        val nextExpiry = minOf(reconciler.nextExpiry(), discoveryDeadline ?: Long.MAX_VALUE)
                        val wakeAt = if (isScanning) nextExpiry else minOf(nextExpiry, dueAt)
                        if (wakeAt == Long.MAX_VALUE) null else wakeAt - now
                    }
                    if (waitMillis == null) wakeups.receiveCatching()
                    else if (waitMillis > 0) withTimeoutOrNull(waitMillis.milliseconds) { wakeups.receiveCatching() }
                }
            } finally {
                // Stop publication before coroutineScope waits for unregister or a blocked read.
                markClosed()
            }
        }
    }

    override fun updateFilter(filter: NetworkAddressFilter) {
        synchronized(gate) {
            if (published.value.isClosed) return
            expire(clock())
            this.filter = filter
            lossRescanAt = Long.MAX_VALUE
            publish()
        }
    }

    private fun expire(now: Long): Boolean {
        val expired = reconciler.expire(now)
        if (now < (discoveryDeadline ?: Long.MAX_VALUE)) return expired
        discoveryDeadline = null
        return true
    }

    private fun publish() {
        published.value = State(reconciler.select(filter), isDiscovering = discoveryDeadline != null)
    }

    private fun publishObservations(now: Long) {
        val hadAddresses = published.value.addresses.isNotEmpty()
        publish()
        if (published.value.addresses.isNotEmpty()) {
            lossRescanAt = Long.MAX_VALUE
        } else if (hadAddresses) {
            lossRescanAt = now + RECHECK_INTERVAL_MILLIS
            lossRescanDeadline = now + LOSS_RESCAN_COUNT * RECHECK_INTERVAL_MILLIS
            // The follow-up must survive cancellation of the loss rescans.
            if ((followUpAt > now) && (followUpAt != Long.MAX_VALUE)) followUpAt = lossRescanAt
        }
    }

    private fun scheduleNextLossRescan(now: Long) {
        while ((lossRescanAt <= now) && (lossRescanAt < lossRescanDeadline)) lossRescanAt += RECHECK_INTERVAL_MILLIS
        if (lossRescanAt <= now) lossRescanAt = Long.MAX_VALUE
    }

    private fun applyChange(change: (Long) -> Change) {
        synchronized(gate) {
            if (published.value.isClosed) return
            val now = clock()
            val expired = expire(now)
            val result = change(now)
            when (result) {
                // A change outside our model can still hint at a native change. Keep a running read valid.
                Change.Unchanged -> nextScanAt = minOf(nextScanAt, maxOf(now, lastScanStartedAt + RECHECK_INTERVAL_MILLIS))
                else -> {
                    revision++
                    nextScanAt = now
                    if (result == Change.Withdrawn) followUpAt = now + RECHECK_INTERVAL_MILLIS
                }
            }
            if (expired || (result != Change.Unchanged)) publishObservations(now)
            wakeups.trySend(Unit)
        }
    }

    private suspend fun scan(knownInterfaceNames: Set<String>, scanRevision: Long) {
        try {
            val result = source.scan(knownInterfaceNames)
            synchronized(gate) {
                if (published.value.isClosed) return
                isScanning = false
                val now = clock()
                // Even a superseded incomplete read starts the discovery deadline.
                if (!result.isComplete && (discoveryDeadline == Long.MAX_VALUE)) discoveryDeadline = now + ADDRESS_GRACE_MILLIS
                if (scanRevision == revision) {
                    expire(now)
                    val changes = reconciler.applyScan(result, now)
                    if (changes.hasNewContradiction) followUpAt = now + RECHECK_INTERVAL_MILLIS
                    if (result.isComplete) {
                        discoveryDeadline = null
                        retryDeadline = 0L
                    } else {
                        // Keep an elapsed deadline until the next complete read so persistent failures cannot restart retries.
                        if ((retryDeadline == 0L) || changes.enteredGrace) retryDeadline = now + ADDRESS_GRACE_MILLIS
                    }
                    val retryAt = now + RECHECK_INTERVAL_MILLIS
                    nextScanAt = minOf(nextScanAt, if (retryAt < retryDeadline) retryAt else now + REFRESH_INTERVAL_MILLIS)
                    publishObservations(now)
                }
                wakeups.trySend(Unit)
            }
        } catch (failure: Throwable) {
            markClosed()
            if (failure is CancellationException) {
                currentCoroutineContext().ensureActive()
                throw IllegalStateException("Address scan cancelled by source", failure)
            }
            throw failure
        }
    }

    private suspend fun maintainRegistration(register: () -> (() -> Unit)) {
        while (true) {
            val unregister = try {
                register()
            } catch (_: Exception) {
                // Registration is independent of native discovery and the other observer.
                delay(REFRESH_INTERVAL_MILLIS.milliseconds)
                continue
            }
            try {
                awaitCancellation()
            } finally {
                try {
                    unregister()
                } catch (failure: CancellationException) {
                    throw IllegalStateException("Address observer cleanup cancelled by source", failure)
                }
            }
        }
    }

    private fun markClosed() {
        synchronized(gate) {
            published.value = State(isDiscovering = false, isClosed = true)
            wakeups.close()
        }
    }

    override suspend fun close() {
        markClosed()
        worker.cancel()
        try {
            worker.await()
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
        }
    }

    internal companion object {
        private const val REFRESH_INTERVAL_MILLIS = 30_000L
        private const val RECHECK_INTERVAL_MILLIS = 1_000L
        private const val LOSS_RESCAN_COUNT = 4
        const val ADDRESS_GRACE_MILLIS = 4_000L
    }
}
