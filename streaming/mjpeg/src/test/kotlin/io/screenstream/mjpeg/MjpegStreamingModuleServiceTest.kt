package io.screenstream.mjpeg

import io.screenstream.core.StreamingModuleManager
import io.screenstream.core.module.StreamingModule
import io.screenstream.mjpeg.settings.IsolatedSettingsContext
import io.screenstream.mjpeg.settings.MjpegSettings
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
internal class MjpegStreamingModuleServiceTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun capturePromotionFailureShutsDownTheHostedInstance() = withRunningService { attempt ->
        val failure = SecurityException("Capture foreground promotion denied")
        shadowOf(service).setThrowInStartForeground(failure)
        val thrown = assertFailsWith<SecurityException> {
            service.enterCaptureForeground(attempt, requiresMicrophoneType = false)
        }
        assertTrue(generateSequence<Throwable>(thrown) { it.cause }.any { it === failure })
        awaitFailureAndResourceShutdown()
        verifyExpectedServiceStop()
    }

    @Test
    fun waitingForegroundFailureShutsDownTheHostedInstance() = withRunningService { attempt ->
        assertTrue(service.enterCaptureForeground(attempt, requiresMicrophoneType = false))
        val failure = SecurityException("Waiting foreground restoration denied")
        shadowOf(service).setThrowInStartForeground(failure)
        val thrown = assertFailsWith<SecurityException> { service.leaveCaptureForeground(attempt) }
        assertTrue(generateSequence<Throwable>(thrown) { it.cause }.any { it === failure })
        awaitFailureAndResourceShutdown()
        verifyExpectedServiceStop()
    }

    @Test
    fun destructionBeforeStopFailsCleanup() = withRunningService { attempt ->
        assertTrue(service.enterCaptureForeground(attempt, requiresMicrophoneType = false))
        assertFalse(shadowOf(service).isStoppedBySelf)
        destroy()
        awaitFailureAndResourceShutdown()
        assertFalse(withTimeout(5.seconds) { controller.awaitCleanup() })
    }

    private fun withRunningService(test: suspend MjpegServiceTestHost.(StreamingModule.CaptureAttemptId) -> Unit) = runBlocking {
        val context = IsolatedSettingsContext(RuntimeEnvironment.getApplication(), temporaryFolder.newFolder())
        val host = MjpegServiceTestHost(MjpegSettings(context))
        val failures = MjpegTestFailures()
        failures.attempt {
            withTimeout(5.seconds) {
                host.manager.state.first { it is StreamingModuleManager.State.Running && it.instanceId == host.controller.instanceId }
                host.monitor.started.first { it }
                host.http.initialConfiguration.await()
            }
            assertEquals(400, shadowOf(host.service).lastForegroundNotificationId)
            host.test(StreamingModule.CaptureAttemptId(host.controller.instanceId))
        }
        failures.attempt { host.close() }
        failures.rethrow()
    }

    private suspend fun MjpegServiceTestHost.awaitFailureAndResourceShutdown() {
        withTimeout(5.seconds) {
            manager.state.first { it is StreamingModuleManager.State.Failed && it.instanceId == controller.instanceId }
            http.stopSettled.await()
            monitor.closeSettled.await()
        }
        assertFalse(managerHandle.isAdmitted())
        assertTrue(http.closed)
        assertTrue(monitor.state.value.isClosed)
    }

    private suspend fun MjpegServiceTestHost.verifyExpectedServiceStop() {
        awaitStopRequested()
        destroy()
        // These direct foreground calls did not create a capture session with its own cleanup result.
        assertTrue(withTimeout(5.seconds) { controller.awaitCleanup() })
    }
}
