package io.screenstream.vnc

import android.annotation.SuppressLint
import android.graphics.BitmapFactory
import android.media.projection.MediaProjection
import android.net.ConnectivityManager
import android.os.PowerManager
import android.os.SystemClock
import androidx.compose.runtime.Composable
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureEngine
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureSession
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.vnc.VncCaptureEncoder
import io.screenstream.capture.vnc.VncFrameInfo
import io.screenstream.capture.vnc.VncIdleImage
import io.screenstream.core.capture.ScreenCaptureAccess
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.permission.RuntimePermission
import io.screenstream.vnc.networkaddress.IpAddressKey
import io.screenstream.vnc.networkaddress.NetworkAddress
import io.screenstream.vnc.networkaddress.NetworkAddressFilter
import io.screenstream.vnc.networkaddress.NetworkAddressObservation
import io.screenstream.vnc.networkaddress.observeNetworkAddresses
import io.screenstream.vnc.networkaddress.select
import io.screenstream.vnc.rfb.RfbServer
import io.screenstream.vnc.rfb.framebuffer.RfbFramebuffer
import io.screenstream.vnc.rfb.security.RfbSecurityConfig
import io.screenstream.vnc.rfb.security.RfbSecurityMode
import io.screenstream.vnc.rfb.security.RfbTlsIdentity
import io.screenstream.vnc.rfb.security.VncPassword
import io.screenstream.vnc.screenoff.AndroidScreenOffObserver
import io.screenstream.vnc.settings.AccessSettings
import io.screenstream.vnc.settings.AutomationSettings
import io.screenstream.vnc.settings.ImageSettings
import io.screenstream.vnc.settings.VncPasswordSecret
import io.screenstream.vnc.settings.VncSettings
import io.screenstream.vnc.ui.VncContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

internal class VncStreamingModuleController(
    private val manager: StreamingModule.Controller.ManagerHandle,
    private val service: VncStreamingModuleService,
    private val captureAccess: ScreenCaptureAccess,
    private val settings: VncSettings,
) : StreamingModule.Controller {
    override val instanceId: StreamingModule.InstanceId = manager.instanceId

    private val instanceJob = SupervisorJob()
    private val scope = CoroutineScope(instanceJob + Dispatchers.Main.immediate)
    private val gate = Any()
    private val accessMutex = Mutex()
    private val screenOffObserver = AndroidScreenOffObserver(service)
    private val state = MutableStateFlow(VncState(localNetworkPermissionGranted = RuntimePermission.LocalNetwork.isGranted(service)))
    private val frames = MutableStateFlow(RfbFramebuffer(null, null, null))
    private var started = false
    private var closing = false
    private var resourcesReleased = true
    private val latestAddressObservation = MutableStateFlow<NetworkAddressObservation?>(null)
    private var addressObservation: NetworkAddressObservation? = null
    private var automation = AutomationSettings()
    private var listener: Listener? = null
    private var failedListenerSettings: ListenerSettings? = null
    private var attempt: CaptureAttempt? = null

    private val cleanup = CoroutineScope(Dispatchers.Default).async(start = CoroutineStart.LAZY) {
        val (captureJob, listenerJob) = synchronized(gate) { attempt?.job to listener?.job }
        captureJob?.join()
        listenerJob?.join()
        // The server drains TLS under the instance job. Cancel the parent only after the listener settles.
        instanceJob.cancel()
        val serviceStopped = runCatching { service.stopAndAwaitDestruction() }.getOrDefault(false)
        instanceJob.join()
        serviceStopped && synchronized(gate) { resourcesReleased && screenOffObserver.cleanupSucceeded }
    }

    override fun startModule() {
        if (!manager.isCurrent()) {
            requestModuleShutdown()
            return
        }
        synchronized(gate) {
            if (closing || started) return
            started = true
        }
        scope.launch {
            accessMutex.withLock { loadInitialSettings() }
            refreshNetwork()
            settings.saved.collect { applySavedSettings() }
        }
        scope.launch {
            while (isActive) {
                refreshNetwork()
                if (synchronized(gate) { admitted() }) reportStatus()
                delay(750)
            }
        }
        scope.launch {
            if (!synchronized(gate) { admitted() }) return@launch
            service.getSystemService(ConnectivityManager::class.java).observeNetworkAddresses(service) {
                latestAddressObservation.value = it
            }.catch {
                val unavailable = NetworkAddressObservation(emptyList(), complete = false)
                latestAddressObservation.value = unavailable
                emit(unavailable)
            }.collect { refreshNetwork(observedAddresses = it) }
        }
    }

    override fun requestStreamStart() {
        scope.launch {
            if (!accessMutex.tryLock()) return@launch
            val nextAttempt = try {
                synchronized(gate) { applySavedSettingsLocked() }
                refreshNetwork()
                synchronized(gate) {
                    val captureListener = listener ?: return@launch
                    val snapshot = state.value
                    if (!admitted() || attempt != null || !snapshot.canStartCapture) return@launch
                    val newAttempt = CaptureAttempt(captureListener)
                    if (automation.stopOnScreenOff && !registerScreenOffLocked(newAttempt)) {
                        newAttempt.job.cancel()
                        return@launch
                    }
                    attempt = newAttempt
                    val maskPassword = snapshot.profile.access.hidePasswordOnCaptureStart
                    state.value = snapshot.copy(
                        capturePhase = VncCapturePhase.Consent,
                        captureAttempt = newAttempt.id,
                        passwordMaskRevision = snapshot.passwordMaskRevision + if (maskPassword) 1 else 0,
                        captureError = null,
                    )
                    newAttempt
                }
            } finally {
                accessMutex.unlock()
            }
            nextAttempt.job.invokeOnCompletion { retireCapture(nextAttempt) }
            nextAttempt.job.start()
        }
    }

    override fun requestStreamStop(attempt: StreamingModule.CaptureAttemptId, fromNotification: Boolean) {
        val stopped = synchronized(gate) {
            if (this.attempt?.id != attempt) return
            beginCaptureStopLocked(reuseConsent = true)
        }
        stopped?.job?.cancel()
    }

    override fun requestModuleShutdown() {
        val stopped = synchronized(gate) {
            if (closing) return
            closing = true
            beginCaptureStopLocked()
        }
        service.closeForegroundAdmission()
        closeListener()
        stopped?.job?.cancel()
        cleanup.start()
    }

    override suspend fun awaitCleanup(): Boolean = cleanup.await()

    override fun onServiceDestroyed() {
        try {
            manager.reportFailed()
        } finally {
            requestModuleShutdown()
        }
    }

    @Composable
    override fun Content(layout: @Composable (StreamingModule.Ui) -> Unit) {
        VncContent(
            state = state,
            settings = settings,
            canSaveSettings = ::canSaveSettings,
            editAccess = ::editAccess,
            setPassword = ::setPassword,
            regeneratePassword = ::regeneratePassword,
            retryAddress = ::retryAddress,
            startCapture = ::requestStreamStart,
            stopCapture = { requestStreamStop(it) },
            layout = layout,
        )
    }

    private fun isCurrentSettingsOwner(): Boolean = synchronized(gate) { admitted() }

    private fun canSaveSettings(): Boolean = synchronized(gate) { admitted() && state.value.accessReady }

    private fun applySavedSettings() {
        val networkChanged = synchronized(gate) { applySavedSettingsLocked() }
        if (networkChanged) refreshNetwork()
    }

    // Call under gate and sample the latest commit, which may be newer than the collector's emission.
    private fun applySavedSettingsLocked(): Boolean {
        val current = state.value
        if (!admitted() || !current.accessReady) return false
        val saved = settings.saved.value ?: return false
        val previous = current.profile
        val port = current.editPolicy.effectivePort(previous.port, saved.connection.port)
        val filter = saved.connection.filter
        val access = previous.access.copy(hidePasswordOnCaptureStart = saved.access.hidePasswordOnCaptureStart)
        val portChanged = port != previous.port
        val filterChanged = filter != previous.filter
        val delayChanged = saved.automation.stopAfterNetworkLossSeconds != automation.stopAfterNetworkLossSeconds
        if (!portChanged && !filterChanged && access == previous.access && automation == saved.automation) return false
        if (portChanged) closeListener()
        if (!admitted()) return false

        val latest = state.value
        val maskPassword = latest.captureAttempt != null && access.hidePasswordOnCaptureStart &&
                !previous.access.hidePasswordOnCaptureStart
        val updated = latest.copy(
            profile = previous.copy(port = port, filter = filter, access = access),
            passwordMaskRevision = latest.passwordMaskRevision + if (maskPassword) 1 else 0,
            captureError = if (portChanged || filterChanged) null else latest.captureError,
        )
        state.value = if (filterChanged) updated.withNetworkSelection(latest.localNetworkPermissionGranted) else updated
        applyAutomationLocked(saved.automation)
        return portChanged || filterChanged || delayChanged
    }

    private suspend fun loadInitialSettings() {
        val generatedPassword by lazy { VncPassword.generate() }
        var retryDelay = 1_000L
        while (true) {
            try {
                // Initialize from the durable snapshot before opening a listener.
                val saved = settings.updateData(::isCurrentSettingsOwner) {
                    val prepared = if (access.passwordPolicy == AccessSettings.PasswordPolicy.Permanent && access.permanentPassword == null) {
                        access.copy(permanentPassword = VncPasswordSecret(generatedPassword))
                    } else {
                        access
                    }
                    copy(access = prepared)
                }
                val access = saved.access
                val password = access.permanentPassword?.value ?: generatedPassword
                synchronized(gate) {
                    if (!admitted()) return
                    val current = state.value
                    automation = saved.automation
                    state.value = current.copy(
                        profile = current.profile.copy(
                            port = saved.connection.port,
                            filter = saved.connection.filter,
                            access = access,
                            password = password,
                        ),
                        accessReady = true,
                        accessSettingsFailed = false,
                    ).withNetworkSelection(current.localNetworkPermissionGranted)
                }
                return
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                synchronized(gate) {
                    if (!admitted()) return
                    state.value = state.value.copy(accessSettingsFailed = true)
                }
                if (failure !is IOException) return
            }
            delay(retryDelay)
            retryDelay = (retryDelay * 2).coerceAtMost(30_000L)
        }
    }

    private fun editAccess(edit: AccessSettings.() -> AccessSettings) {
        updateAccess { copy(access = access.edit()).withPassword(password) }
    }

    private fun setPassword(value: String) {
        if (!VncPassword.isValid(value)) return
        updateAccess { if (access.passwordPolicy == AccessSettings.PasswordPolicy.Permanent) withPassword(value) else null }
    }

    private fun regeneratePassword() {
        updateAccess(regenerate = true) { withPassword(VncPassword.generate(previous = password)) }
    }

    private fun updateAccess(regenerate: Boolean = false, edit: VncProfile.() -> VncProfile?) {
        if (!state.value.accessReady) return
        scope.launch {
            accessMutex.withLock {
                val base = synchronized(gate) {
                    val current = state.value
                    if (!admitted() || !current.editPolicy.canEditStreamSetup) return@withLock
                    state.value = current.copy(accessWriting = true)
                    current.profile
                }
                var failed = false
                val updated = try {
                    if (regenerate && base.access.passwordPolicy == AccessSettings.PasswordPolicy.NewOnModuleOpen) {
                        base.edit()
                    } else {
                        var proposed: VncProfile? = null
                        val saved = settings.updateData(::canSaveSettings) {
                            val edited = base.copy(access = access).edit() ?: return@updateData this
                            proposed = edited
                            copy(access = edited.access)
                        }
                        proposed?.copy(access = saved.access)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    failed = true
                    null
                }
                synchronized(gate) {
                    if (!admitted()) return@withLock
                    val current = state.value
                    val profile = if (updated == null) current.profile else current.profile.copy(
                        access = updated.access.copy(hidePasswordOnCaptureStart = current.profile.access.hidePasswordOnCaptureStart),
                        password = updated.password,
                    )
                    // Stop admitting peers under the old configuration before publishing the new one.
                    if (profile.listenerSettings() != current.profile.listenerSettings()) closeListener()
                    if (!admitted()) return@withLock
                    state.value = state.value.copy(
                        profile = profile,
                        accessWriting = false,
                        accessSettingsFailed = failed,
                    )
                    applySavedSettingsLocked()
                }
                refreshNetwork()
            }
        }
    }

    private fun ensureListener() {
        val next = synchronized(gate) {
            val current = state.value
            if (!admitted() || listener != null || attempt != null || !current.accessReady || current.accessWriting ||
                current.eligibleAddresses.isEmpty() || !current.profile.passwordValid
            ) return
            val config = current.profile.listenerSettings()
            if (failedListenerSettings == config) return
            failedListenerSettings = null
            Listener(config).also {
                listener = it
                state.value = current.copy(listenerPhase = VncListenerPhase.Opening, listenerFailed = false)
            }
        }
        next.job.invokeOnCompletion { retireListener(next) }
        next.job.start()
    }

    private fun retryAddress(address: NetworkAddress) {
        refreshNetwork()
        synchronized(gate) {
            val current = state.value
            if (!admitted() || current.eligibleAddresses.none { it.ipKey == address.ipKey }) return
            if (current.listenerFailed && listener == null) {
                failedListenerSettings = null
            } else {
                if (current.listenerPhase == VncListenerPhase.Closing) return
                listener?.server?.retryBinding(address.ip)
            }
        }
        refreshNetwork()
    }

    private fun closeListener(expected: Listener? = null, failed: Boolean = false) {
        val (current, stopped) = synchronized(gate) {
            val current = listener ?: return
            if ((expected != null && current !== expected) || state.value.listenerPhase == VncListenerPhase.Closing) return
            if (failed) failedListenerSettings = current.config
            state.value = state.value.copy(
                listenerPhase = VncListenerPhase.Closing,
                listenerFailed = failed,
                bindings = RfbServer.Bindings(),
                appliedPassword = null,
                tlsIdentity = null,
                viewers = 0,
            )
            current.server?.let { server ->
                closeServer(server, graceful = !failed && current.config.mode.usesTls)
                if (!RuntimePermission.LocalNetwork.isGranted(service)) {
                    val eligible = state.value.withNetworkSelection(granted = false).eligibleAddresses
                    server.abortClientsOn(current.revokedLanAddresses(eligible).map { it.ip })
                }
            }
            current to beginCaptureStopLocked()
        }
        current.job.cancel()
        stopped?.job?.cancel()
    }

    private fun retireListener(current: Listener) {
        synchronized(gate) {
            if (listener !== current) return
            listener = null
            state.value = state.value.copy(listenerPhase = VncListenerPhase.Closed)
        }
        scope.launch(Dispatchers.Main) { refreshNetwork() }
    }

    private fun applyAutomationLocked(saved: AutomationSettings) {
        val previous = automation
        automation = saved

        val current = attempt ?: return
        if (state.value.capturePhase == VncCapturePhase.Stopping) return
        if (saved.keepScreenAwake != previous.keepScreenAwake) current.updateScreenAwakeLocked(saved.keepScreenAwake)
        if (saved.stopOnScreenOff == previous.stopOnScreenOff) return
        if (!saved.stopOnScreenOff) {
            removeScreenOffLocked(current)
        } else if (!registerScreenOffLocked(current)) {
            beginCaptureStopLocked()?.let { stopped -> scope.launch(Dispatchers.Main) { stopped.job.cancel() } }
        }
    }

    private fun registerScreenOffLocked(current: CaptureAttempt): Boolean {
        val registration = Any()
        return try {
            val registered = screenOffObserver.register {
                scope.launch(Dispatchers.Main) {
                    val stopped = synchronized(gate) {
                        if (!admitted() || attempt !== current || current.screenOffRegistration !== registration ||
                            !automation.stopOnScreenOff
                        ) return@launch
                        beginCaptureStopLocked()
                    }
                    stopped?.job?.cancel()
                }
            }
            if (registered) current.screenOffRegistration = registration
            registered
        } catch (_: Exception) {
            state.value = state.value.copy(captureError = R.string.vnc_capture_failed)
            false
        }
    }

    private fun removeScreenOffLocked(current: CaptureAttempt) {
        if (current.screenOffRegistration == null) return
        current.screenOffRegistration = null
        try {
            screenOffObserver.unregister()
        } catch (_: Exception) {
            state.value = state.value.copy(captureError = R.string.vnc_capture_failed)
        }
    }

    // Call under gate. Frame publication can never cross this cutoff into the next attempt.
    private fun beginCaptureStopLocked(reuseConsent: Boolean = false): CaptureAttempt? {
        val current = attempt ?: return null
        if (state.value.capturePhase == VncCapturePhase.Stopping) return null
        current.reuseConsent = reuseConsent
        publishIdleFrame()
        state.value = state.value.copy(capturePhase = VncCapturePhase.Stopping)
        current.clearAddressLossLocked()
        current.updateScreenAwakeLocked(false)
        removeScreenOffLocked(current)
        return current
    }

    private fun retireCapture(current: CaptureAttempt) {
        val networkChanged = synchronized(gate) {
            if (attempt !== current) return
            current.updateScreenAwakeLocked(false)
            publishIdleFrame()
            attempt = null
            if (!admitted()) return
            state.value = state.value.copy(capturePhase = VncCapturePhase.Idle, captureAttempt = null)
            applySavedSettingsLocked()
        }
        if (networkChanged) scope.launch(Dispatchers.Main) { refreshNetwork() }
    }

    private fun publishIdleFrame(keepCapture: Boolean = false) {
        val previous = frames.value
        val captureEncoder = if (keepCapture) previous.captureEncoder else null
        if (previous.frame != null || previous.captureEncoder !== captureEncoder) {
            frames.value = RfbFramebuffer(captureEncoder, null, previous.size)
        }
    }

    private fun publishFrame(current: CaptureAttempt, encoder: VncCaptureEncoder, frame: VncFrameInfo?) {
        synchronized(gate) {
            if (attempt !== current || state.value.capturePhase != VncCapturePhase.Streaming || !admitted()) return
            if (frame == null) publishIdleFrame(keepCapture = true) else frames.value = RfbFramebuffer(encoder, frame, frame.finalImageSize)
        }
    }

    private fun refreshNetwork(observedAddresses: NetworkAddressObservation? = null, expectedListener: Listener? = null) {
        val stopped = synchronized(gate) {
            val current = listener
            val previous = state.value
            val draining = current != null && previous.listenerPhase == VncListenerPhase.Closing
            if ((!admitted() && !draining) || (expectedListener != null && current !== expectedListener)) return
            if (observedAddresses != null) addressObservation = observedAddresses

            val granted = RuntimePermission.LocalNetwork.isGranted(service)
            val selected = if (observedAddresses != null || previous.localNetworkPermissionGranted != granted) {
                previous.withNetworkSelection(granted)
            } else {
                previous
            }
            val server = current?.server
            if (current == null || server == null) {
                state.value = if (current == null && selected.accessReady && !selected.accessWriting) {
                    selected.copy(appliedPassword = selected.profile.listenerSettings().password)
                } else {
                    selected
                }
                return@synchronized null
            }

            val revokedAddresses = if (previous.localNetworkPermissionGranted && !granted) {
                current.revokedLanAddresses(selected.eligibleAddresses)
            } else {
                emptyList()
            }
            if (draining) {
                if (revokedAddresses.isNotEmpty()) server.abortClientsOn(revokedAddresses.map { it.ip })
                state.value = selected
                return
            }

            reconcileListenerBindings(current, server, previous, selected, revokedAddresses) ?: updateAddressLossLocked()
        }
        stopped?.job?.cancel()
        ensureListener()
    }

    private fun updateAddressLossLocked(): CaptureAttempt? {
        val current = attempt ?: return null
        val snapshot = state.value
        if (snapshot.capturePhase == VncCapturePhase.Stopping || addressObservation?.complete != true || snapshot.addresses.isNotEmpty()) {
            current.clearAddressLossLocked()
            return null
        }

        val now = SystemClock.elapsedRealtime()
        val filter = snapshot.profile.filter
        val episode = current.addressLoss?.takeIf { it.filter == filter } ?: run {
            current.clearAddressLossLocked()
            AddressLossEpisode(filter, now).also { current.addressLoss = it }
        }
        val deadline = episode.startedAtMillis + automation.stopAfterNetworkLossSeconds * 1_000L
        val remaining = deadline - now
        if (remaining <= 0L) {
            // A more recent scan can already show recovery while the collector is still queued.
            val latest = latestAddressObservation.value
            if (latest?.complete != true || latest.addresses.select(filter).isNotEmpty()) {
                current.clearAddressLossLocked()
                return null
            }
            return beginCaptureStopLocked()
        }

        if (episode.deadlineMillis != deadline || episode.timer == null) {
            episode.timer?.cancel()
            episode.deadlineMillis = deadline
            episode.timer = scope.launch(Dispatchers.Main) {
                delay(remaining)
                synchronized(gate) {
                    if (attempt !== current || current.addressLoss !== episode || episode.deadlineMillis != deadline) return@launch
                    episode.timer = null
                }
                refreshNetwork()
            }
        }
        return null
    }

    private class AddressLossEpisode(val filter: NetworkAddressFilter, val startedAtMillis: Long) {
        var deadlineMillis = 0L
        var timer: Job? = null
    }

    // Call under gate. Check both ready snapshots before updateBindings retires endpoints.
    private fun reconcileListenerBindings(
        listener: Listener,
        server: RfbServer,
        previous: VncState,
        selected: VncState,
        revokedAddresses: List<NetworkAddress>,
    ): CaptureAttempt? {
        val revokedReadyEndpoint = if (revokedAddresses.isNotEmpty()) {
            val revokedKeys = revokedAddresses.mapTo(HashSet()) { it.ipKey }
            val readyEndpoints = previous.endpoints + server.bindings.value.endpoints
            readyEndpoints.any { IpAddressKey(it.address) in revokedKeys }
        } else {
            false
        }
        listener.updateBindings(server, selected.eligibleAddresses)
        val bindings = server.bindings.value
        val awaitingFirstBind = previous.listenerPhase == VncListenerPhase.Opening && bindings.endpoints.isEmpty() && bindings.pending
        state.value = selected.copy(
            listenerPhase = if (awaitingFirstBind) VncListenerPhase.Opening else VncListenerPhase.Listening,
            bindings = bindings,
            viewers = server.clientCount.value,
        )
        return if (revokedReadyEndpoint) beginCaptureStopLocked() else null
    }

    // Call under gate. Grant filtering precedes deduplication of interface alternatives.
    private fun VncState.withNetworkSelection(granted: Boolean): VncState {
        val filter = profile.filter
        val discoveredAddresses = addressObservation?.addresses.orEmpty()
        val matching = discoveredAddresses.select(filter)
        val eligible = if (granted) matching else discoveredAddresses.select(filter, allowLocalNetwork = false)
        return copy(addresses = matching, eligibleAddresses = eligible, localNetworkPermissionGranted = granted)
    }

    private fun admitted(): Boolean = started && !closing && manager.isCurrent()

    private fun reportStatus() {
        val snapshot = state.value
        val error = when {
            snapshot.accessSettingsFailed -> R.string.vnc_access_settings_failed
            snapshot.captureError != null -> snapshot.captureError
            snapshot.listenerFailed -> R.string.vnc_listener_failed
            else -> null
        }
        manager.reportRunning(
            StreamingModule.Status(
                isStreaming = snapshot.capturePhase == VncCapturePhase.Streaming,
                hasConsumer = snapshot.viewers > 0,
                captureAttempt = snapshot.captureAttempt,
                error = error?.let { StreamingModule.Status.Error(service.getString(it)) },
            ),
            heartbeatAtUptimeMillis = SystemClock.uptimeMillis(),
        )
    }

    private fun closeServer(server: RfbServer, graceful: Boolean) {
        val stopped = runCatching { if (graceful) server.closeGracefully() else server.close() }.isSuccess
        if (!stopped) {
            runCatching { server.close() }
            failCleanup()
        }
    }

    private fun failCleanup() {
        synchronized(gate) { resourcesReleased = false }
        try {
            manager.reportFailed(R.string.vnc_cleanup_failed)
        } finally {
            requestModuleShutdown()
        }
    }

    private data class ListenerSettings(
        val port: Int,
        val mode: RfbSecurityMode,
        val password: VncPasswordSecret?,
        val wrongPasswordBlockMinutes: Int?,
    )

    private fun VncProfile.listenerSettings(): ListenerSettings {
        val mode = this.mode
        return ListenerSettings(
            port = port,
            mode = mode,
            password = if (mode.requiresPassword) VncPasswordSecret(password) else null,
            wrongPasswordBlockMinutes = access.blockMinutes.takeIf { mode.requiresPassword && access.limitWrongPasswords },
        )
    }

    private inner class Listener(val config: ListenerSettings) {
        val job: Job = scope.launch(start = CoroutineStart.LAZY) { run() }

        // Set under gate while Opening; closing prevents further assignment.
        var server: RfbServer? = null
            private set
        private var requestedAddresses = emptyList<NetworkAddress>()

        // Call under gate. Compare scoped IPs so interface metadata changes do not restart a bind.
        fun updateBindings(server: RfbServer, addresses: List<NetworkAddress>) {
            if (addresses === requestedAddresses) return
            val changed = addresses.map { it.ipKey } != requestedAddresses.map { it.ipKey }
            requestedAddresses = addresses
            if (changed) server.updateBindings(addresses.map { it.ip })
        }

        // Call under gate before removing the old sockets and replacing their classification.
        fun revokedLanAddresses(eligible: List<NetworkAddress>): List<NetworkAddress> {
            val eligibleKeys = eligible.mapTo(HashSet()) { it.ipKey }
            return requestedAddresses.filter { it.requiresLocalNetworkPermission && it.ipKey !in eligibleKeys }
        }

        private suspend fun run() {
            try {
                val (idleImage, identity) = withContext(Dispatchers.IO) {
                    val logo = service.assets.open("vnc/screenstream-logo.jpg").use { checkNotNull(BitmapFactory.decodeStream(it)) }
                    val idleImage = try {
                        VncIdleImage(logo)
                    } finally {
                        logo.recycle()
                    }
                    idleImage to if (config.mode.usesTls) RfbTlsIdentity.loadOrCreate() else null
                }
                val security = RfbSecurityConfig(
                    mode = config.mode,
                    password = config.password?.value,
                    tlsIdentity = identity,
                    wrongPasswordBlockMinutes = config.wrongPasswordBlockMinutes,
                )
                val ownedServer = synchronized(gate) {
                    if (!admitted() || listener !== this || state.value.listenerPhase != VncListenerPhase.Opening) return
                    RfbServer(
                        scope,
                        frames,
                        idleImage,
                        config.port,
                        security,
                        streamName = { checkNotNull(settings.saved.value).connection.streamName },
                    ).also {
                        server = it
                        state.value = state.value.copy(tlsIdentity = identity, appliedPassword = config.password)
                    }
                }
                refreshNetwork(expectedListener = this)
                coroutineScope {
                    // A plan update can publish bindings or counts synchronously while the controller holds gate.
                    val bindings = launch(Dispatchers.Main) {
                        ownedServer.bindings.collect { refreshNetwork(expectedListener = this@Listener) }
                    }
                    val clients = launch(Dispatchers.Main) {
                        ownedServer.clientCount.collect {
                            synchronized(gate) {
                                if (listener === this@Listener && state.value.listenerPhase == VncListenerPhase.Listening) {
                                    state.value = state.value.copy(viewers = ownedServer.clientCount.value)
                                }
                            }
                        }
                    }
                    try {
                        ownedServer.awaitClosed()
                    } finally {
                        bindings.cancel()
                        clients.cancel()
                    }
                }
                closeListener(this, failed = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                closeListener(this, failed = true)
            } finally {
                closeListener(this)
                withContext(NonCancellable) {
                    server?.let { ownedServer ->
                        if (runCatching { ownedServer.awaitClosed() }.isFailure) failCleanup()
                    }
                }
            }
        }
    }

    private inner class CaptureAttempt(private val captureListener: Listener) {
        val id = StreamingModule.CaptureAttemptId(instanceId)
        val job: Job = scope.launch(start = CoroutineStart.LAZY) { runCaptureAttempt() }
        var reuseConsent = false
        var screenOffRegistration: Any? = null
        var addressLoss: AddressLossEpisode? = null
        private var screenWakeLock: PowerManager.WakeLock? = null

        fun clearAddressLossLocked() {
            addressLoss?.timer?.cancel()
            addressLoss = null
        }

        @Suppress("DEPRECATION")
        @SuppressLint("WakelockTimeout") // The accepted Stop cuts off this attempt's display wake lock.
        fun updateScreenAwakeLocked(enabled: Boolean) {
            if (!enabled || state.value.capturePhase != VncCapturePhase.Streaming) {
                releaseScreenAwakeLocked()
                return
            }
            try {
                val wakeLock = screenWakeLock ?: checkNotNull(service.getSystemService(PowerManager::class.java))
                    .newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "ScreenStream:VNC:KeepScreenAwake")
                    .also {
                        it.setReferenceCounted(false)
                        screenWakeLock = it
                    }
                if (!wakeLock.isHeld) wakeLock.acquire()
            } catch (_: Exception) {
                // Keeping the display on is best effort and does not alter the attempt.
            }
        }

        private fun releaseScreenAwakeLocked() {
            try {
                screenWakeLock?.let { if (it.isHeld) it.release() }
                screenWakeLock = null
            } catch (_: Exception) {
                // Keep the handle so retirement can try releasing it again.
            }
        }

        // Call under gate.
        private fun isCurrentCapture(): Boolean =
            admitted() && attempt === this && state.value.capturePhase != VncCapturePhase.Stopping &&
                    listener === captureListener && state.value.listenerPhase == VncListenerPhase.Listening

        private fun captureAllowed(): Boolean {
            refreshNetwork(expectedListener = captureListener)
            return synchronized(gate) { isCurrentCapture() }
        }

        private suspend fun observeImageSettings(engineSession: ScreenCaptureSession, initialParameters: ScreenCaptureParameters) {
            var submittedParameters = initialParameters
            settings.saved.collect {
                val parameters = checkNotNull(settings.saved.value).image.captureParameters()
                if (parameters == submittedParameters) return@collect
                synchronized(gate) {
                    if (!isCurrentCapture()) return@synchronized
                    try {
                        engineSession.updateParameters(parameters)
                        submittedParameters = parameters
                    } catch (_: IllegalStateException) {
                        // Engine shutdown can close admission before the controller sees its terminal state.
                    }
                }
            }
        }

        private suspend fun runCaptureAttempt() {
            var grant: ScreenCaptureAccess.Grant? = null
            var projectionBeforeHandoff: MediaProjection? = null
            var engineSession: ScreenCaptureSession? = null
            var creationRequested = false
            var captureConfirmed = false
            var captureFailed = false
            try {
                if (!captureAllowed()) return
                when (val consent = captureAccess.requestConsent(id, currentCoroutineContext().job) {
                    captureAllowed() && service.enterCaptureForeground(id, requiresMicrophoneType = false) && captureAllowed()
                }) {
                    is ScreenCaptureAccess.ConsentResult.Granted -> grant = consent.grant
                    is ScreenCaptureAccess.ConsentResult.NotGranted -> {
                        if (consent.reason == ScreenCaptureAccess.NoGrantReason.Busy ||
                            consent.reason == ScreenCaptureAccess.NoGrantReason.HostUnavailable
                        ) markCaptureFailed()
                        return
                    }
                }
                if (!captureAllowed()) return
                synchronized(gate) {
                    if (!isCurrentCapture()) return
                    state.value = state.value.copy(capturePhase = VncCapturePhase.Starting)
                }
                val captureEncoder = VncCaptureEncoder()
                withContext(Dispatchers.IO) {
                    ensureActive()
                    creationRequested = true
                    val projection = captureAccess.createProjection(checkNotNull(grant))
                    projectionBeforeHandoff = projection
                    ensureActive()
                    engineSession = ScreenCaptureEngine.createSession(service, projection, captureEncoder)
                    projectionBeforeHandoff = null
                    captureAccess.finishProjectionCreation(id)
                    creationRequested = false
                }
                val createdSession = checkNotNull(engineSession)
                val saved = settings.awaitSaved()
                val initialParameters = synchronized(gate) {
                    if (!isCurrentCapture()) return
                    saved.image.captureParameters()
                }
                createdSession.start(initialParameters)
                if (!captureAllowed()) return
                service.updateCaptureNotification(id, active = true)
                synchronized(gate) {
                    if (!isCurrentCapture()) return
                    captureConfirmed = true
                    state.value = state.value.copy(capturePhase = VncCapturePhase.Streaming)
                    updateScreenAwakeLocked(automation.keepScreenAwake)
                }
                captureFailed = observeEngineSession(createdSession, captureEncoder, initialParameters)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                captureFailed = true
                markCaptureFailed()
            } finally {
                synchronized(gate) { if (attempt === this) beginCaptureStopLocked() }
                cleanupCaptureAttempt(
                    grant = grant,
                    projectionBeforeHandoff = projectionBeforeHandoff,
                    engineSession = engineSession,
                    creationRequested = creationRequested,
                    captureConfirmed = captureConfirmed,
                    captureFailed = captureFailed,
                )
            }
        }

        private suspend fun observeEngineSession(
            engineSession: ScreenCaptureSession,
            captureEncoder: VncCaptureEncoder,
            initialParameters: ScreenCaptureParameters,
        ): Boolean = coroutineScope {
            val imageUpdates = launch { observeImageSettings(engineSession, initialParameters) }
            val publication = launch {
                captureEncoder.latestFrameInfo.collect { frame -> publishFrame(this@CaptureAttempt, captureEncoder, frame) }
            }
            try {
                val terminal = engineSession.state.first { it is ScreenCaptureState.Stopped || it is ScreenCaptureState.Failed }
                val failed = terminal is ScreenCaptureState.Failed
                if (failed) markCaptureFailed()
                failed
            } finally {
                synchronized(gate) { if (attempt === this@CaptureAttempt) beginCaptureStopLocked() }
                imageUpdates.cancel()
                publication.cancel()
            }
        }

        private suspend fun cleanupCaptureAttempt(
            grant: ScreenCaptureAccess.Grant?,
            projectionBeforeHandoff: MediaProjection?,
            engineSession: ScreenCaptureSession?,
            creationRequested: Boolean,
            captureConfirmed: Boolean,
            captureFailed: Boolean,
        ): Unit = withContext(NonCancellable + Dispatchers.IO) {
            val mediaStopped = runCatching {
                if (engineSession != null) engineSession.stop() else projectionBeforeHandoff?.stop()
            }.isSuccess
            val guardReleased = !creationRequested || runCatching { captureAccess.finishProjectionCreation(id) }.isSuccess
            // Close foreground admission before releasing a failed rollback's exact foreground owner.
            if (!mediaStopped || !guardReleased) failCleanup()
            val foregroundReleased = runCatching { service.leaveCaptureForeground(id) }.isSuccess
            if (!foregroundReleased) failCleanup()
            val terminal = engineSession?.state?.value as? ScreenCaptureState.Stopped
            if (mediaStopped && guardReleased && foregroundReleased && captureConfirmed && !captureFailed &&
                synchronized(gate) { reuseConsent } && terminal?.reason == ScreenCaptureStopReason.Requested
            ) {
                val consentSaved = runCatching { captureAccess.saveConsentForReuse(checkNotNull(grant)) }.isSuccess
                if (!consentSaved) failCleanup()
            }
        }

        private fun markCaptureFailed() {
            synchronized(gate) {
                if (attempt === this && state.value.capturePhase != VncCapturePhase.Stopping) {
                    state.value = state.value.copy(captureError = R.string.vnc_capture_failed)
                }
            }
        }

        private fun ImageSettings.captureParameters(): ScreenCaptureParameters = ScreenCaptureParameters(
            sourceRegion = sourceRegion,
            crop = if (cropEnabled) cropInsets else CropInsetsPx.ZERO,
            outputSize = when (outputSelection) {
                ImageSettings.OutputSelection.Scale -> OutputSize.ScaleFactor(scalePercent / 100.0)
                ImageSettings.OutputSelection.TargetSize -> checkNotNull(targetSize)
            },
            rotation = rotation,
            mirror = mirror,
            colorMode = colorMode,
            frameRate = frameRate,
        )
    }
}
