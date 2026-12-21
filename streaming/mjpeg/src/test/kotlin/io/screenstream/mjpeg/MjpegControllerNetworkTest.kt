package io.screenstream.mjpeg

import android.Manifest
import android.os.SystemClock
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.performClick
import io.screenstream.core.module.StreamingModule.CaptureAttemptId
import io.screenstream.core.networkaddress.InterfaceType
import io.screenstream.core.networkaddress.NetworkAddress
import io.screenstream.core.networkaddress.NetworkAddressFilter
import io.screenstream.core.networkaddress.NetworkAddressMonitor
import io.screenstream.mjpeg.http.HttpDelivery
import io.screenstream.mjpeg.settings.MjpegSettings
import io.screenstream.mjpeg.settings.NetworkSettings
import io.screenstream.mjpeg.settings.StreamBehaviorSettings
import io.screenstream.mjpeg.ui.MjpegTestTheme
import io.screenstream.mjpeg.ui.UiController
import io.screenstream.mjpeg.ui.UiController.ServerStatus.PermissionRequired
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid
import io.screenstream.mjpeg.MjpegCaptureSession.State.Status as CaptureStatus

private val vpn = address(2, InterfaceType.Vpn)
private val mobile = address(3, InterfaceType.Mobile)

private suspend fun MjpegServiceTestHost.observe(state: NetworkAddressMonitor.State) {
    check(monitor.state.value != state)
    val before = http.plans.value.size
    monitor.publish(state)
    http.plans.awaitValue { it.size > before }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class MjpegControllerAdmissionTest : ControllerButtonTest() {
    @Test
    fun queuedStartRejectsEmptySelection() = rejectQueuedStart { monitor.publish(snapshot()) }

    @Test
    fun queuedStartRejectsAReplacementInterfaceWithTheSameIp() = rejectQueuedStart {
        val replacement = NetworkAddress(wifi.ip, "wlan1", InterfaceType.Wifi)
        http.onPlan = { http.publishServer(replacement, state = HttpDelivery.ServerState.Pending) }
        monitor.publish(snapshot(replacement))
    }

    @Test
    fun queuedStartRejectsPendingListener() = rejectQueuedStart { http.updateServerState(HttpDelivery.ServerState.Pending) }

    @Test
    fun queuedStartRejectsFailedListener() = rejectQueuedStart { http.updateServerState(serverFailure) }

    @Test
    fun queuedStartWaitsForTheNewPortToListen() = withHost {
        ready()
        val old = controller.state.value.addressServers.single()
        assertNotNull(old.accessUrl)
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        http.onPlan = {
            entered.complete(Unit)
            resume.await()
            // Delivery replaces the previous port's entire plan before configureServers returns.
            http.publishServer(port = 9000, state = HttpDelivery.ServerState.Pending)
        }
        try {
            settings.updateData { copy(network = network.copy(httpPort = 9000)) }
            entered.awaitResult()
            clickStart()
        } finally {
            http.onPlan = {}
            resume.complete(Unit)
        }
        settingsTurn()
        val pending = controller.state.awaitValue { it.action == UiController.Action.Start(false) }.addressServers.single()
        assertEquals(9000, pending.port)
        assertNotEquals(old.serverId, pending.serverId)
        assertNull(pending.accessUrl)
        assertTrue(http.registrations.isEmpty())
        assertTrue(access.consentRequests.value.isEmpty())

        http.updateServerState(HttpDelivery.ServerState.Listening)
        val ready = controller.state.awaitValue { it.action == UiController.Action.Start(true) }.addressServers.single()
        assertEquals(pending.serverId, ready.serverId)
        assertEquals("http://${wifi.ip.hostAddress}:9000/", ready.accessUrl?.value)
        startAttempt()
    }

    @Test
    fun queuedStartRequiresCurrentIp() = rejectQueuedStart { http.publishServer(address(3)) }

    private fun rejectQueuedStart(change: MjpegServiceTestHost.() -> Unit) = withHost {
        ready()
        duringConfiguration {
            clickStart()
            change()
        }
        settingsTurn()
        controller.state.awaitValue { it.action == UiController.Action.Start(false) }
        assertTrue(http.registrations.isEmpty())
        assertTrue(access.consentRequests.value.isEmpty())

        http.onPlan = {}
        awaitListener()
        val recovered = startAttempt()
        assertEquals(listOf(recovered), http.registrations)
        assertEquals(listOf(recovered), access.consentRequests.value)
    }

    @Test
    fun queuedRetryCannotTargetAReplacementServer() = withHost {
        awaitListener()
        val displayedId = http.info.value.servers.single().id
        val retry = showFailedServerRetry()
        lateinit var replacementId: Uuid
        duringConfiguration {
            retry.assertIsEnabled().performClick()
            replacementId = http.publishServer(state = serverFailure)
            assertNotEquals(displayedId, replacementId)
        }
        settingsTurn()
        assertTrue(http.retryRequests.isEmpty())
        assertTrue(access.consentRequests.value.isEmpty())

        controller.state.awaitValue { it.addressServers.singleOrNull()?.serverId == replacementId }
        retry.assertIsEnabled().performClick()
        settingsTurn()
        assertEquals(listOf(replacementId), http.retryRequests)
    }

    @Test
    fun queuedRetryRejectsAnAddressMissingFromTheLatestSnapshot() = retryAfterWithdrawal(removeAddress = true)

    @Test
    fun queuedRetryRejectsALostSecondaryOwnerBeforeDiscoveryIsProcessed() = retryAfterWithdrawal(removeAddress = false)

    private fun retryAfterWithdrawal(removeAddress: Boolean) = withHost(data = broadNetwork()) {
        awaitListener()
        val secondary = NetworkAddress(wifi.ip, "tun0", InterfaceType.Vpn)
        observe(snapshot(wifi, secondary))
        val owners = mapOf(wifi.ipKey to setOf(wifi.interfaceName, secondary.interfaceName))
        http.plans.awaitValue { it.last().owners == owners }
        assertEquals(listOf(wifi), http.currentPlan.addresses)
        val retry = showFailedServerRetry()
        val displayed = http.info.value.servers.single()
        duringConfiguration {
            // Enqueue Retry first. Its handler must consult the newer monitor value even while
            // the displayed failed listener and the controller's processed owners are unchanged.
            retry.assertIsEnabled().performClick()
            monitor.publish(if (removeAddress) snapshot() else snapshot(wifi))
        }
        settingsTurn()
        val remaining = if (removeAddress) emptyList() else listOf(wifi)
        http.plans.awaitValue { it.last() == ControlledHttpDelivery.Plan(remaining, 8080) }
        assertEquals(displayed, http.info.value.servers.single())
        assertTrue(http.retryRequests.isEmpty())

        if (removeAddress) {
            monitor.publish(snapshot(wifi))
            http.plans.awaitValue { it.last() == ControlledHttpDelivery.Plan(listOf(wifi), 8080) }
        }
        val replacement = http.publishServer(state = serverFailure)
        assertNotEquals(displayed.id, replacement)
        controller.state.awaitValue { it.addressServers.singleOrNull()?.serverId == replacement }
        retry.assertIsEnabled().performClick()
        settingsTurn()
        assertEquals(listOf(replacement), http.retryRequests)
    }

    private suspend fun MjpegServiceTestHost.showFailedServerRetry(): SemanticsNodeInteraction {
        http.updateServerState(serverFailure)
        controller.state.awaitValue { it.addressServers.singleOrNull()?.status is UiController.ServerStatus.Failed }
        compose.setContent {
            MjpegTestTheme {
                controller.Content { ui -> ui.sections.single { it.id == "interfaces" }.content() }
            }
        }
        val url = "http://${wifi.ip.hostAddress}:${http.currentPlan.port}/"
        val label = service.getString(R.string.mjpeg_server_retry_description, url)
        return compose.onNode(SemanticsMatcher("Retry action: $label") { it.config.getOrNull(SemanticsActions.OnClick)?.label == label })
    }

    @Test
    fun duplicateStartsAdmitOneAttemptAndOldStopsCannotEndItsSuccessor() = withHost {
        ready()
        duringConfiguration {
            clickStart()
            clickStart()
        }
        val first = access.consentRequests.awaitValue { it.isNotEmpty() }.single()
        awaitStatus { it.captureAttempt == first }
        controller.requestStreamStop(CaptureAttemptId(controller.instanceId))
        settingsTurn()
        assertEquals(listOf(first), http.registrations)
        assertTrue(access.projectionCreationFinishes.isEmpty())
        assertEquals(ControlledHttpDelivery.Capture(first, CaptureStatus.WaitingForPermission), http.capture.value)

        controller.requestStreamStop(first)
        controller.requestStreamStop(first)
        awaitIdle()
        val second = startAttempt()
        assertNotEquals(first, second)
        controller.requestStreamStop(first, fromNotification = true)
        settingsTurn()
        assertEquals(listOf(first), access.projectionCreationFinishes)
        assertEquals(ControlledHttpDelivery.Capture(second, CaptureStatus.WaitingForPermission), http.capture.value)
        assertEquals(second, managerObservation.status.value?.captureAttempt)
        stopAndAwaitIdle(second)
        assertEquals(listOf(first, second), access.projectionCreationFinishes)
        assertFalse(http.closed)
    }

    @Test
    fun pendingConsentCleanupPrecedesServiceStopButNotHttpOrMonitorCleanup() {
        val guard = HeldCall()
        val access = ControlledCaptureAccess(onFinish = guard::hold)
        withHost(access = access) {
            ready()
            val attempt = startAttempt()
            try {
                controller.requestModuleShutdown()
                guard.entered.awaitResult()
                http.stopSettled.awaitResult()
                monitor.closeSettled.awaitResult()
                assertServiceStopPending()
                assertEquals(listOf(attempt), access.projectionCreationFinishes)
            } finally {
                guard.resume()
            }
            awaitStopRequested()
            destroy()
            assertTrue(controller.awaitCleanup())
        }
    }

    @Test
    fun shutdownDuringRegistrationRetiresTheAdmittedAttempt() = withHost(data = screenOffSettings()) {
        ready()
        val registration = HeldCall()
        http.onRegister = { registration.hold() }
        coroutineScope {
            try {
                clickStart()
                registration.entered.awaitResult()
                assertEquals(1, screenOffReceivers().size)
                // Terminal failure closes Core admission before synchronously requesting controller shutdown.
                launch(Dispatchers.IO) { managerHandle.reportTerminalFailure() }
                withTimeout(5.seconds) { while (managerHandle.isAdmitted()) yield() }
            } finally {
                registration.resume()
            }
        }
        awaitFailure()
        awaitStopRequested()
        destroy()
        assertTrue(controller.awaitCleanup())
        assertTrue(screenOffReceivers().isEmpty())
        val admitted = http.acceptedAttempts.single()
        assertEquals(listOf(admitted), http.registrations)
        assertEquals(ControlledHttpDelivery.Capture(admitted, CaptureStatus.Stopped), http.capture.value)
        // Cancellation before the capture coroutine first runs acquires no projection guard.
        val requests = access.consentRequests.value
        if (requests.isNotEmpty()) assertEquals(listOf(admitted), requests)
        if (requests.isNotEmpty() || access.projectionCreationFinishes.isNotEmpty()) {
            assertEquals(listOf(admitted), access.projectionCreationFinishes)
        }
    }

    @Test
    fun projectionGuardCleanupFailureNeverAppliesDeferredPort() = withHost(cleanupExpected = false) {
        ready()
        val attempt = startAttempt()
        settingsTurn { copy(network = network.copy(httpPort = 9000)) }
        access.finishProjectionFailure = IllegalStateException("Guard failed")
        controller.requestStreamStop(attempt)
        awaitFailure()
        assertEquals(listOf(attempt), http.registrations)
        assertTrue(http.plans.value.none { it.port == 9000 })
        assertEquals(MjpegSettings.EditPolicy.LiveOnly, controller.state.value.editPolicy)
    }
}

private fun broadNetwork(): MjpegSettings.Data = defaults().copy(
    network = NetworkSettings(filter = allIpv4),
    behavior = StreamBehaviorSettings(addressLossTimeoutSeconds = 10),
)

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
internal class MjpegControllerNetworkTest : ControllerHostTest() {
    @Test
    fun initialDiscoveryUsesAvailableRowsAndFilterEditsReuseTheMonitor() = withHost(data = broadNetwork()) {
        http.initialConfiguration.awaitResult()
        assertTrue(controller.state.value.isDiscovering)
        monitor.publish(snapshot(wifi, vpn, discovering = true))
        http.plans.awaitValue { it.lastOrNull()?.addresses == listOf(wifi, vpn) }
        http.publishServer(vpn)
        val partial = controller.state.awaitValue { it.action == UiController.Action.Start(true) }
        assertTrue(partial.isDiscovering)
        assertEquals(2, partial.addressServers.size)
        settingsTurn { copy(network = network.copy(filter = vpnOnly)) }
        http.plans.awaitValue { it.last().addresses == listOf(vpn) }
        settingsTurn { copy(network = network.copy(filter = allIpv4)) }
        http.plans.awaitValue { it.last().addresses == listOf(wifi, vpn) }
        assertEquals(1, monitor.startCount.get())
    }

    @Test
    @Config(sdk = [37])
    fun anySelectedLocalOwnerGatesTheSharedIp() = withoutLanGrant {
        withHost(data = broadNetwork(), targetSdk = 37) {
            http.initialConfiguration.awaitResult()
            val local = NetworkAddress(mobile.ip, "wlan0", InterfaceType.Wifi)
            val mobileOnly = NetworkAddressFilter(allIpv4.families, setOf(InterfaceType.Mobile), allIpv4.categories)
            monitor.publish(snapshot(mobile, local))
            controller.state.awaitValue { it.addressServers.singleOrNull()?.status == PermissionRequired }
            assertTrue(http.currentPlan.addresses.isEmpty())
            settingsTurn { copy(network = network.copy(filter = mobileOnly)) }
            http.plans.awaitValue { it.last().addresses == listOf(mobile) }
            http.publishServer(mobile)
            controller.state.awaitValue { it.action == UiController.Action.Start(true) }
            settingsTurn { copy(network = network.copy(filter = allIpv4)) }
            controller.state.awaitValue { it.addressServers.singleOrNull()?.status == PermissionRequired }
            assertTrue(http.currentPlan.addresses.isEmpty())
        }
    }

    @Test
    @Config(sdk = [24, 36])
    fun legacyRuntimeKeepsLocalAddresses() = permissionPlan(target = 37, localAllowed = true)

    @Test
    @Config(sdk = [37])
    fun legacyTargetKeepsLocalAddresses() = permissionPlan(target = 36, localAllowed = true)

    @Test
    @Config(sdk = [37])
    fun deniedPermissionDropsOnlyLocalInterfaces() = permissionPlan(target = 37, localAllowed = false)

    private fun permissionPlan(target: Int, localAllowed: Boolean) = withoutLanGrant {
        withHost(data = broadNetwork(), targetSdk = target) {
            http.initialConfiguration.awaitResult()
            val loopback = address(4, InterfaceType.Other, "127.0.0.1")
            val all = listOf(wifi, vpn, mobile, loopback, address(5, InterfaceType.Ethernet), address(6, InterfaceType.Other))
            monitor.publish(snapshot(*all.toTypedArray()))
            http.plans.awaitValue { it.lastOrNull()?.addresses?.isNotEmpty() == true }
            assertEquals(if (localAllowed) all else listOf(mobile, loopback), http.currentPlan.addresses)
            controller.state.awaitValue { it.addressServers.size == all.size }
        }
    }

    @Test
    fun heartbeatReplansAMissingListenerWithTheSamePermissionAndSelection() = withHost {
        awaitListener()
        settingsTurn()
        val settled = http.plans.value
        http.info.value = http.info.value.copy(servers = emptyList())
        controller.state.awaitValue {
            it.addressServers.singleOrNull()?.status == UiController.ServerStatus.Pending && it.action == UiController.Action.Start(false)
        }
        ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
        settingsTurn()
        val plans = http.plans.awaitValue { it.size > settled.size }
        assertEquals(settled.last(), plans[settled.size])
        assertEquals(1, monitor.startCount.get())
    }

    @Test
    @Config(sdk = [37])
    fun heartbeatRechecksGrantAndRevocationWithoutAnotherScan() = withoutLanGrant {
        withHost(data = broadNetwork(), targetSdk = 37) {
            http.initialConfiguration.awaitResult()
            awaitStatus { it.captureAttempt == null }
            monitor.publish(snapshot(wifi, vpn, mobile))
            http.plans.awaitValue { it.lastOrNull()?.addresses == listOf(mobile) }
            val app = shadowOf(RuntimeEnvironment.getApplication())
            app.grantPermissions(Manifest.permission.ACCESS_LOCAL_NETWORK)
            ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
            http.publishServer(vpn)
            http.plans.awaitValue { it.last().addresses == listOf(wifi, vpn, mobile) }
            http.publishServer(vpn)
            controller.state.awaitValue { it.action == UiController.Action.Start(true) }
            app.denyPermissions(Manifest.permission.ACCESS_LOCAL_NETWORK)
            ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
            http.publishServer(vpn)
            http.plans.awaitValue { it.last().addresses == listOf(mobile) }
            http.publishServer(vpn)
            val rows = controller.state.awaitValue { it.action == UiController.Action.Start(false) }.addressServers
            assertEquals(listOf(wifi.ipKey, vpn.ipKey, mobile.ipKey), rows.map { it.ip })
            assertEquals(listOf(PermissionRequired, PermissionRequired), rows.take(2).map { it.status })
        }
    }
}

private fun withoutLanGrant(block: () -> Unit) {
    val app = RuntimeEnvironment.getApplication()
    val permission = Manifest.permission.ACCESS_LOCAL_NETWORK
    val originallyGranted = app.checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED
    shadowOf(app).denyPermissions(permission)
    try {
        block()
    } finally {
        if (originallyGranted) shadowOf(app).grantPermissions(permission) else shadowOf(app).denyPermissions(permission)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class MjpegControllerLanTest : ControllerButtonTest() {
    @Test
    fun reclassifiedAddressIsRejectedBeforeDiscoveryEventIsHandled() = withoutLanGrant {
        withHost(data = broadNetwork(), targetSdk = 37) {
            ready(mobile)
            val local = NetworkAddress(mobile.ip, mobile.interfaceName, InterfaceType.Wifi)
            duringConfiguration {
                clickStart()
                monitor.publish(snapshot(local))
            }
            settingsTurn()
            val denied = controller.state.awaitValue { it.addressServers.singleOrNull()?.status == PermissionRequired }
            assertNull(denied.addressServers.single().serverId)
            assertTrue(http.registrations.isEmpty())
            assertTrue(http.currentPlan.addresses.isEmpty())
            awaitListener(mobile)
            startAttempt()
        }
    }

    @Test
    fun freshMobileCannotOverrideProcessedDenialOfSameAddress() = withoutLanGrant {
        withHost(data = broadNetwork(), targetSdk = 37) {
            ready(mobile)
            val entered = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            http.onPlan = {
                entered.complete(Unit)
                resume.await()
            }
            try {
                // The new selection is processed, but the UI still displays the previous enabled action.
                monitor.publish(snapshot(NetworkAddress(mobile.ip, mobile.interfaceName, InterfaceType.Wifi)))
                entered.awaitResult()
                clickStart()
                monitor.publish(snapshot(mobile))
            } finally {
                http.onPlan = {}
                resume.complete(Unit)
            }
            settingsTurn()
            assertTrue(http.registrations.isEmpty())
            assertTrue(access.consentRequests.value.isEmpty())
            awaitListener(mobile)
            val recovered = startAttempt()
            assertEquals(listOf(recovered), http.registrations)
        }
    }

    @Test
    fun deniedOnlySelectionExpiresDuringConsent() = withoutLanGrant {
        withHost(data = broadNetwork(), targetSdk = 37) {
            ready(mobile)
            val attempt = startAttempt()
            observe(snapshot(wifi, vpn))
            settingsTurn()
            assertTrue(http.currentPlan.addresses.isEmpty())
            assertEquals(listOf(PermissionRequired, PermissionRequired), controller.state.value.addressServers.map { it.status })
            advanceLossClock(10)
            awaitLossStop(attempt)
        }
    }
}

private suspend fun MjpegServiceTestHost.beginLoss() {
    observe(snapshot())
    // The plan is published before the loop establishes the onset on its next pass.
    settingsTurn()
}

private suspend fun MjpegServiceTestHost.advanceLossClock(seconds: Long) {
    ShadowSystemClock.advanceBy(Duration.ofSeconds(seconds))
    val now = SystemClock.elapsedRealtime()
    settingsTurn()
    controller.state.awaitValue { it.statistics.history.lastOrNull()?.atElapsedRealtimeMillis == now }
}

private suspend fun MjpegServiceTestHost.awaitLossStop(attempt: CaptureAttemptId) {
    awaitIdle()
    assertEquals(ControlledHttpDelivery.Capture(attempt, CaptureStatus.Stopped), http.capture.value)
    assertTrue(access.projectionCreationFinishes.contains(attempt))
    assertFalse(http.closed)
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [InertMjpegProjectionShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
internal class MjpegControllerAddressLossTest : ControllerButtonTest() {
    @Test
    fun oneListeningEndpointPreventsLossUntilTheLastListenerFails() = withHost(data = broadNetwork()) {
        ready()
        val attempt = startAttempt()
        observe(snapshot(wifi, vpn))
        http.plans.awaitValue { it.last().addresses == listOf(wifi, vpn) }
        val first = http.info.value.servers.single().copy(state = serverFailure)
        val other = HttpDelivery.ServerInfo(Uuid.random(), vpn.ipKey, first.port, HttpDelivery.ServerState.Listening)
        http.info.value = http.info.value.copy(servers = listOf(first, other))
        controller.state.awaitValue { it.addressServers.lastOrNull()?.serverId == other.id }
        advanceLossClock(11)
        assertNull(controller.state.value.remainingSeconds)
        assertPending(attempt)

        http.info.value = http.info.value.copy(servers = listOf(first, other.copy(state = serverFailure)))
        controller.state.awaitValue { it.remainingSeconds == 10 }
        advanceLossClock(10)
        awaitLossStop(attempt)
    }

    @Test
    fun lossCountdownRoundsUpUntilTheExactDeadline() = withHost(data = broadNetwork()) {
        ready()
        val attempt = startAttempt()
        beginLoss()
        controller.state.awaitValue { it.remainingSeconds == 10 }
        // No uptime deadline or fresh sample is required to re-evaluate elapsed time.
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(9_999))
        settingsTurn()
        controller.state.awaitValue { it.remainingSeconds == 1 }
        assertPending(attempt)
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(1))
        settingsTurn()
        awaitLossStop(attempt)
        assertNull(controller.state.value.remainingSeconds)
    }

    @Test
    fun listeningRecoveryCancelsLossButAnotherFailureDoesNotExtendIt() = withHost(data = broadNetwork()) {
        ready()
        val attempt = startAttempt()
        advanceLossClock(12)
        assertNull(controller.state.value.remainingSeconds)
        http.updateServerState(serverFailure)
        controller.state.awaitValue { it.remainingSeconds == 10 }
        advanceLossClock(8)
        assertEquals(2, controller.state.value.remainingSeconds)
        http.updateServerState(HttpDelivery.ServerState.Listening)
        controller.state.awaitValue { it.remainingSeconds == null }
        advanceLossClock(3)
        assertPending(attempt)

        http.updateServerState(HttpDelivery.ServerState.Pending)
        controller.state.awaitValue { it.remainingSeconds == 10 }
        advanceLossClock(9)
        http.updateServerState(serverFailure)
        settingsTurn()
        assertEquals(1, controller.state.value.remainingSeconds)
        assertPending(attempt)
        advanceLossClock(1)
        awaitLossStop(attempt)
    }

    @Test
    fun extendingTimeoutKeepsOriginalOnset() = withHost(data = broadNetwork()) {
        ready()
        val attempt = startAttempt()
        beginLoss()
        advanceLossClock(8)
        settingsTurn { copy(behavior = behavior.copy(addressLossTimeoutSeconds = 20)) }
        advanceLossClock(2)
        assertPending(attempt)
        advanceLossClock(9)
        assertPending(attempt)
        advanceLossClock(1)
        awaitLossStop(attempt)
    }

    @Test
    fun lossExpiresWithoutAnotherCommandOrDiscoveryEvent() = withHost(data = broadNetwork()) {
        ready()
        val attempt = startAttempt()
        beginLoss()
        ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(10))
        awaitLossStop(attempt)
    }

    @Test
    fun shorterDeadlineIncludesDeepSleepAndExpiresImmediately() = withHost(data = lossAfterTwentySeconds()) {
        ready()
        val attempt = startAttempt()
        beginLoss()
        ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(11))
        settingsTurn { copy(behavior = behavior.copy(addressLossTimeoutSeconds = 10)) }
        awaitLossStop(attempt)
    }

    @Test
    fun shorteningTimeoutPreservesRemainingTime() = withHost(data = lossAfterTwentySeconds()) {
        ready()
        val attempt = startAttempt()
        beginLoss()
        advanceLossClock(8)
        settingsTurn { copy(behavior = behavior.copy(addressLossTimeoutSeconds = 10)) }
        advanceLossClock(1)
        assertPending(attempt)
        advanceLossClock(1)
        awaitLossStop(attempt)
    }

    private fun lossAfterTwentySeconds() = defaults().copy(behavior = StreamBehaviorSettings(addressLossTimeoutSeconds = 20))

    @Test
    fun expiryRechecksListenerRecoveryBeforeTheQueuedRefresh() = withHost(data = broadNetwork()) {
        ready()
        val attempt = startAttempt()
        http.updateServerState(serverFailure)
        controller.state.awaitValue { it.remainingSeconds == 10 }
        duringConfiguration {
            ShadowSystemClock.advanceBy(Duration.ofSeconds(10))
            http.updateServerState(HttpDelivery.ServerState.Listening)
        }
        settingsTurn()
        controller.state.awaitValue { it.remainingSeconds == null }
        assertPending(attempt)
    }

    @Test
    fun discoveryMustSettleBeforeTheCountdownStarts() = withHost(data = broadNetwork()) {
        http.initialConfiguration.awaitResult()
        monitor.publish(snapshot(wifi, discovering = true))
        http.plans.awaitValue { it.lastOrNull()?.addresses == listOf(wifi) }
        http.publishServer()
        showButton()
        val attempt = startAttempt()
        monitor.publish(snapshot(discovering = true))
        controller.state.awaitValue { it.addressServers.isEmpty() }
        advanceLossClock(10)
        assertNull(controller.state.value.remainingSeconds)
        assertPending(attempt)
        monitor.publish(snapshot())
        controller.state.awaitValue { it.remainingSeconds == 10 }
        advanceLossClock(10)
        awaitLossStop(attempt)
    }

    @Test
    fun newAddressWithoutAListenerCannotPreventExpiry() = expireWithoutListener(address(3))

    @Test
    fun filteredAddressCannotPreventExpiry() = expireWithoutListener(vpn)

    private fun expireWithoutListener(address: NetworkAddress) =
        withHost(data = defaults().copy(behavior = StreamBehaviorSettings(addressLossTimeoutSeconds = 10))) {
            ready()
            val attempt = startAttempt()
            beginLoss()
            duringConfiguration {
                ShadowSystemClock.advanceBy(Duration.ofSeconds(10))
                monitor.publish(snapshot(address))
            }
            awaitLossStop(attempt)
        }

    @Test
    fun changingFilterStartsANewLossInterval() = withHost(data = broadNetwork()) {
        ready()
        val attempt = startAttempt()
        beginLoss()
        advanceLossClock(8)
        settingsTurn { copy(network = network.copy(filter = vpnOnly)) }
        settingsTurn()
        advanceLossClock(2)
        assertPending(attempt)
        advanceLossClock(8)
        awaitLossStop(attempt)
    }

    @Test
    fun replacementAttemptHasAnIndependentDeadline() = withHost(data = broadNetwork(), engine = ControlledMjpegEngineSession()) {
        ready()
        val first = startAttempt()
        beginLoss()
        advanceLossClock(8)
        stopAndAwaitIdle(first)
        awaitListener(address(3))
        val second = startStreaming()
        assertNotEquals(first, second)
        beginLoss()
        advanceLossClock(2)
        assertEquals(ControlledHttpDelivery.Capture(second, CaptureStatus.Active), http.capture.value)
        assertEquals(UiController.Action.Stop(second), controller.state.value.action)
        advanceLossClock(8)
        awaitLossStop(second)
        assertTrue(access.savedGrants.isEmpty())
    }
}
