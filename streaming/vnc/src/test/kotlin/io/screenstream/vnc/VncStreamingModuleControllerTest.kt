package io.screenstream.vnc

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import io.screenstream.capture.OutputSize
import io.screenstream.core.capture.ScreenCaptureAccess
import io.screenstream.core.capture.ScreenCaptureAccess.ConsentResult
import io.screenstream.core.module.StreamingModule.Status
import io.screenstream.vnc.server.VncServerFixture
import io.screenstream.vnc.settings.ImageSettings
import io.screenstream.vnc.settings.PasswordSettings
import io.screenstream.vnc.settings.SecretValue
import io.screenstream.vnc.settings.VncSettings
import io.screenstream.vnc.settings.VncSettings.EditPolicy
import io.screenstream.vnc.ui.UiController.Action
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class VncStreamingModuleControllerTest {
    private val idle = Status(isStreaming = false, hasConsumer = false, captureAttempt = null, error = null)

    @Test
    fun startupReportsIdleBeforeSettingsLoad() = withVncController(started = false) { host ->
        host.controller.startModule()
        assertEquals(idle, host.manager.reports.single())
        val activation = host.store.nextWrite(EditPolicy.All)
        assertEquals(Action.Busy, host.state.value.action)
        assertTrue(host.initialFilters.isEmpty())
        activation.commit()
        host.store.collections.receive().send(host.store.saved)
        host.awaitReady()
    }

    @Test
    fun heartbeatCountsUptimeAndSkipsTimeAsleep() = withVncController { host ->
        assertEquals(idle, host.manager.awaitStatus { true })
        ShadowSystemClock.simulateDeepSleep(30.seconds.toJavaDuration())
        host.observations.send(host.store.saved.copy(name = "Awake"))
        host.state.first { it.settings?.name == "Awake" }
        assertEquals(listOf(idle), host.manager.reports.toList())
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        host.observations.send(host.store.saved.copy(name = "Next heartbeat"))
        assertEquals(idle, host.manager.awaitStatus { true })
        assertEquals(listOf(idle, idle), host.manager.reports.toList())
    }

    @Test
    fun shutdownBeforeStartSurvivesCancellationOfOneWaiter() = runBlocking {
        val manager = VncTestManager()
        val service = mockk<VncStreamingModuleService>()
        val settings = lazy<VncSettings> { error("Shutdown must not open storage") }
        val stopping = CompletableDeferred<Unit>()
        val destroyed = CompletableDeferred<Unit>()
        every { service.closeForegroundAdmission() } just runs
        coEvery { service.stopAndAwaitDestruction() } coAnswers {
            stopping.complete(Unit)
            destroyed.await()
            true
        }
        val controller = VncStreamingModuleController(manager, service, settings, mockk<ScreenCaptureAccess>()) { _, _ ->
            error("Shutdown must not start discovery")
        }
        try {
            withTimeout(10.seconds) {
                controller.requestModuleShutdown()
                controller.startModule()
                val cancelled = async(start = CoroutineStart.UNDISPATCHED) { controller.awaitCleanup() }
                val survivor = async(start = CoroutineStart.UNDISPATCHED) { controller.awaitCleanup() }
                stopping.await()
                cancelled.cancelAndJoin()
                controller.requestModuleShutdown()
                assertFalse(survivor.isCompleted)
                destroyed.complete(Unit)
                assertTrue(survivor.await())
            }
        } finally {
            destroyed.complete(Unit)
            withTimeout(10.seconds) { assertTrue(controller.awaitCleanup()) }
        }
        assertTrue(manager.reports.isEmpty())
        assertTrue(manager.failures.isEmpty())
        assertFalse(settings.isInitialized())
        verify(exactly = 1) { service.closeForegroundAdmission() }
        coVerify(exactly = 1) { service.stopAndAwaitDestruction() }
    }

    @Test
    fun revokedInstanceStopsBeforeOpeningSettings() = withVncController(started = false) { host ->
        host.manager.admitted = false
        host.controller.startModule()
        host.serviceStopping.await()
        assertTrue(host.controller.awaitCleanup())
        assertTrue(host.manager.reports.isEmpty())
        assertTrue(host.initialFilters.isEmpty())
        coVerify(exactly = 0) { host.store.settings.updateData(any(), any()) }
    }

    @Test
    fun shutdownWaitsForDiscoveryEvenAfterTheServiceStops() = checkShutdown(discoveryFails = false)

    @Test
    fun failedDiscoveryCloseStillWaitsForTheService() = checkShutdown(discoveryFails = true)

    private fun checkShutdown(discoveryFails: Boolean) {
        val closing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val stopping = CompletableDeferred<Unit>()
        val destroyed = CompletableDeferred<Unit>()
        val firstFinished = CompletableDeferred<Unit>()
        withVncController(cleanupExpected = !discoveryFails, onMonitorClose = {
            closing.complete(Unit)
            release.await()
            firstFinished.complete(Unit)
            if (discoveryFails) error("Discovery close failed")
        }) { host ->
            coEvery { host.service.stopAndAwaitDestruction() } coAnswers {
                stopping.complete(Unit)
                destroyed.await()
                firstFinished.complete(Unit)
                true
            }
            try {
                host.controller.requestModuleShutdown()
                closing.await()
                stopping.await()
                if (discoveryFails) release.complete(Unit) else destroyed.complete(Unit)
                firstFinished.await()
                assertNull(withTimeoutOrNull(100.milliseconds) { host.controller.awaitCleanup() })
            } finally {
                destroyed.complete(Unit)
                release.complete(Unit)
            }
            assertEquals(!discoveryFails, host.controller.awaitCleanup())
        }
    }

    @Test
    fun failedServiceDestructionStillClosesDiscoveryAndFailsLaterWaiters() = withVncController(cleanupExpected = false) { host ->
        coEvery { host.service.stopAndAwaitDestruction() } returns false
        host.controller.requestModuleShutdown()
        assertFalse(host.controller.awaitCleanup())
        assertEquals(1, host.monitor.closes.get())
    }

    @Test
    fun userStopSavesTheGrantAfterTheEngineStops() = withVncController { host ->
        val (request, engine) = host.startStream()
        val grant = (request.result.await() as ConsentResult.Granted).grant
        host.controller.stop(request.attempt)
        assertEquals(request.attempt to false, host.notifications.receive())
        verify(exactly = 0) { host.access.saveConsentForReuse(any()) }
        engine.finish()
        val standby = host.awaitReady()
        verify(exactly = 1) { host.access.saveConsentForReuse(grant) }
        assertEquals(engine.stats, standby.statistics.captureStatistics)
        assertTrue(standby.statistics.encoderStatistics != null)

        val next = host.startCapture()
        assertNull(next.published.statistics.captureStatistics)
        assertNull(next.published.statistics.encoderStatistics)
        host.controller.stop(next.attempt)
        host.awaitReady()
    }

    @Test
    fun serviceDestructionPreventsConsentReuseDuringPendingStop() = withVncController { host ->
        val (request, engine) = host.startStream()
        host.controller.stop(request.attempt)
        assertEquals(request.attempt to false, host.notifications.receive())
        host.controller.onServiceDestroyed()
        engine.finish()
        host.awaitReady()
        verify(exactly = 0) { host.access.saveConsentForReuse(any()) }
    }

    @Test
    fun standbyViewerCountsAsAConsumerUntilAnUnsupportedFormatDisconnectsIt() = withVncController { host ->
        val current = host.store.saved
        val settings = current.copy(
            name = "Standby",
            access = current.access.copy(vncAuth = PasswordSettings(permanent = true, password = SecretValue("12345678"))),
            image = ImageSettings(
                outputSelection = ImageSettings.OutputSelection.TargetSize,
                targetSize = OutputSize.TargetSize(257, 257, OutputSize.ContentMode.Stretch),
            ),
            behavior = current.behavior.copy(warnOnViewerDisconnect = false),
        )
        host.observations.send(settings)
        host.state.first { it.settings == settings && it.action == Action.Start(true) }
        Socket().use { socket ->
            socket.soTimeout = 5000
            socket.connect(InetSocketAddress(host.ip, settings.network.port), 5000)
            val viewer = VncServerFixture.Peer(socket)
            viewer.authenticate()
            assertEquals(idle.copy(hasConsumer = true), host.manager.awaitStatus { it.hasConsumer })
            val client = host.state.first { it.statistics.clients.isNotEmpty() }.statistics.clients.single()
            assertEquals(socket.localPort, client.remotePort)
            assertFalse(client.disconnected)
            viewer.sendUnsupportedFormat()
            viewer.assertClosed()
            assertEquals(idle, host.manager.awaitStatus { !it.hasConsumer })
            val disconnected = host.state.first { it.statistics.clients.singleOrNull()?.disconnected == true }
            val last = disconnected.statistics.clients.single()
            assertEquals(client.id, last.id)
            assertEquals(R.string.vnc_stats_unsupported_pixel_format, last.disconnectReasonRes)
            assertNull(disconnected.attempt)
        }
    }
}
