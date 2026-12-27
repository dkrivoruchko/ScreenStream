package io.screenstream.vnc

import io.mockk.coVerify
import io.mockk.every
import io.screenstream.core.networkaddress.NetworkAddressMonitor.State
import io.screenstream.vnc.settings.VncSettings.EditPolicy
import kotlinx.coroutines.CancellationException
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class VncStreamingModuleControllerFailureTest {
    @Test
    fun unexpectedDiscoveryClosureFailsTheMode() = withVncController(terminalFailure = true) { host ->
        host.monitor.state.value = State(isDiscovering = false, isClosed = true)
        host.awaitFailure()
        assertEquals(1, host.monitor.closes.get())
    }

    @Test
    fun settingsAndDiscoveryFailuresBothReachTheManagerWhileAdmitted() = withVncController(terminalFailure = true) { host ->
        host.observations.close(CancellationException("Settings read cancelled"))
        host.manager.firstFailure.await()
        host.monitor.state.value = State(isDiscovering = false, isClosed = true)
        host.awaitFailure(reports = 2)
    }

    @Test
    fun revokingAdmissionInsideTheFailureReportStillCompletesShutdown() = withVncController(terminalFailure = true) { host ->
        host.manager.onFailure = {
            host.manager.admitted = false
            host.controller.requestModuleShutdown()
        }
        host.observations.close(IOException("Settings read failed"))
        host.awaitFailure()
        assertFalse(host.manager.admitted)
    }

    @Test
    fun cancelledSettingsActivationFailsTheModeBeforeDiscovery() = withVncController(started = false, terminalFailure = true) { host ->
        host.controller.startModule()
        host.store.nextWrite(EditPolicy.All).fail(CancellationException("Storage cancelled activation"))
        host.awaitFailure()
        assertTrue(host.initialFilters.isEmpty())
    }

    @Test
    fun monitorCreationFailureStopsTheEventLoop() = withVncController(started = false, terminalFailure = true) { host ->
        host.monitorFailure = SecurityException("Discovery denied")
        host.controller.startModule()
        host.store.nextWrite(EditPolicy.All).commit()
        host.store.collections.receive().send(host.store.saved)
        host.awaitFailure()
        assertEquals(0, host.monitor.closes.get())
    }

    @Test
    fun lateEngineShutdownFailureKeepsForegroundAndFailsCleanup() =
        withVncController(terminalFailure = true, cleanupExpected = false) { host ->
            val (request, engine) = host.startStream()
            host.awaitDelayedStop(request)
            engine.shutdown.completeExceptionally(IllegalStateException("Engine shutdown failed"))
            host.awaitCleanupFailure()
            coVerify(exactly = 0) { host.service.leaveCaptureForeground(any()) }
        }

    @Test
    fun stopAndDiscoveryFailuresFailCleanupAndTheModule() =
        withVncController(terminalFailure = true, cleanupExpected = false, onMonitorClose = { throw IOException("Discovery close failed") }) { host ->
            val (request, engine) = host.startStream()
            every { engine.session.requestStop() } answers {
                engine.stopRequested.complete(Unit)
                throw SecurityException("Engine stop failed")
            }
            host.controller.stop(request.attempt)
            engine.stopRequested.await()
            engine.finish()
            host.awaitCleanupFailure()
        }

    private suspend fun VncControllerFixture.awaitCleanupFailure() {
        serviceStopping.await()
        assertFalse(controller.awaitCleanup())
        assertEquals(listOf<Int?>(R.string.vnc_mode_failed), manager.failures.toList())
    }

    private suspend fun VncControllerFixture.awaitFailure(reports: Int = 1) {
        serviceStopping.await()
        assertTrue(controller.awaitCleanup())
        assertEquals(List<Int?>(reports) { R.string.vnc_mode_failed }, manager.failures.toList())
    }
}
