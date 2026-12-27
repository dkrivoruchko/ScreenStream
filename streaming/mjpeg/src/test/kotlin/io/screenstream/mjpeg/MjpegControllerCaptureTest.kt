package io.screenstream.mjpeg

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Looper
import android.os.PowerManager
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.core.module.StreamingModule.CaptureAttemptId
import io.screenstream.core.module.StreamingModule.Status.Error
import io.screenstream.core.module.StreamingModuleNotifications.ForegroundAction
import io.screenstream.mjpeg.http.HttpDelivery
import io.screenstream.mjpeg.http.KtorHttpDelivery
import io.screenstream.mjpeg.http.awaitHttpInfo
import io.screenstream.mjpeg.http.httpTestAddress
import io.screenstream.mjpeg.http.httpTestContext
import io.screenstream.mjpeg.http.requestHttpJpeg
import io.screenstream.mjpeg.http.stopHttpTestDelivery
import io.screenstream.mjpeg.settings.AccessSettings
import io.screenstream.mjpeg.settings.NetworkSettings
import io.screenstream.mjpeg.settings.SecretValue
import io.screenstream.mjpeg.settings.StreamBehaviorSettings
import io.screenstream.mjpeg.ui.UiController
import io.screenstream.mjpeg.ui.closeTestModal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowContextImpl
import org.robolectric.shadows.ShadowPowerManager
import org.robolectric.shadows.ShadowSystemClock
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import io.screenstream.mjpeg.MjpegCaptureSession.State.Status as CaptureStatus

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [InertMjpegProjectionShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class MjpegControllerCaptureTest : ControllerButtonTest() {
    @Test
    fun captureAndConsumerLifetimesAreIndependent() {
        val engine = ControlledMjpegEngineSession(holdStart = true, holdStop = true)
        withHost(engine = engine) {
            ready()
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, service.foregroundServiceType)
            val attempt = startAttempt(grant = true)
            awaitCapture(CaptureStatus.Active)
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, service.foregroundServiceType)
            assertEquals(UiController.Action.Busy, controller.state.value.action)
            engine.publish(suspendedCapture)
            val paused = controller.state.awaitValue { it.suspensionProblem != null }
            assertEquals(UiController.Action.Stop(attempt), paused.action)
            assertFalse(checkNotNull(managerObservation.status.value).isStreaming)
            assertIs<ForegroundAction.Exit>(notifications.actions.last())

            engine.publish(activeCapture)
            controller.state.awaitValue { it.suspensionProblem == null && it.action == UiController.Action.Busy }
            engine.allowStartToReturn.complete(Unit)
            awaitStatus { it.isStreaming && it.captureAttempt == attempt }
            assertIs<ForegroundAction.StopStream>(notifications.actions.last())
            engine.publish(suspendedCapture)
            controller.state.awaitValue { it.suspensionProblem != null }
            assertEquals(UiController.Action.Stop(attempt), controller.state.value.action)
            assertIs<ForegroundAction.StopStream>(notifications.actions.last())
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, service.foregroundServiceType)
            val client = http.info.value.servers.single().client()
            http.info.value = http.info.value.copy(clients = listOf(client))
            assertTrue(awaitStatus { it.hasConsumer && it.captureAttempt == attempt }.isStreaming)

            controller.requestStreamStop(attempt)
            engine.stopEntered.awaitResult()
            val stopping = awaitStatus { !it.isStreaming && it.captureAttempt == attempt }
            assertTrue(stopping.hasConsumer)
            assertEquals(UiController.Action.Busy, controller.state.value.action)
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, service.foregroundServiceType)
            engine.allowStopToReturn.complete(Unit)
            awaitIdle()
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, service.foregroundServiceType)
            assertTrue(checkNotNull(managerObservation.status.value).hasConsumer)
            assertIs<ForegroundAction.Exit>(notifications.actions.last())
            http.info.value = http.info.value.copy(clients = listOf(client.copy(state = HttpDelivery.ClientInfo.State.Disconnected)))
            assertNull(awaitStatus { !it.hasConsumer }.captureAttempt)
            assertFalse(http.closed)
        }
    }

    @Test
    fun suspendedStartupOffersStopBeforeReadyWithoutReportingStreaming() {
        val engine = ControlledMjpegEngineSession(holdStart = true)
        withHost(engine = engine) {
            ready()
            val attempt = startAttempt(grant = true)
            awaitCapture(CaptureStatus.Active)
            engine.publish(suspendedCapture)
            val paused = controller.state.awaitValue { it.suspensionProblem != null }
            assertEquals(UiController.Action.Stop(attempt), paused.action)
            assertFalse(checkNotNull(managerObservation.status.value).isStreaming)
            assertIs<ForegroundAction.Exit>(notifications.actions.last())
            compose.onNodeWithContentDescription(service.getString(R.string.mjpeg_stream_stop_capture)).assertIsEnabled().performClick()
            awaitIdle()
            assertTrue(access.savedGrants.isEmpty())
        }
    }

    @Test
    fun exactStopCancelsUnconfirmedStartup() {
        val engine = ControlledMjpegEngineSession(holdStart = true)
        withHost(engine = engine) {
            ready()
            val attempt = startAttempt(grant = true)
            awaitCapture(CaptureStatus.Active)
            controller.requestStreamStop(CaptureAttemptId(controller.instanceId))
            settingsTurn()
            assertFalse(engine.stopEntered.isCompleted)
            stopAndAwaitIdle(attempt)
            assertTrue(engine.stopEntered.isCompleted)
            assertTrue(access.savedGrants.isEmpty())
        }
    }

    @Test
    fun confirmedRetryClearsEarlierFailure() {
        val first = ControlledMjpegEngineSession().apply { startFailure = IllegalStateException("Startup failed") }
        val second = ControlledMjpegEngineSession(holdStop = true).apply { startFailure = IllegalStateException("Startup failed again") }
        val third = ControlledMjpegEngineSession(holdStart = true)
        val engines = ArrayDeque(listOf(first, second, third))
        withHost(engine = third, engineFactory = { _, _, _ -> engines.removeFirst() }) {
            ready()
            startAttempt(grant = true, awaitAdmission = false)
            first.stopEntered.awaitResult()
            val failed = awaitStatus { it.captureAttempt == null && it.error != null }
            assertEquals(Error.Visible(R.string.mjpeg_error_capture_failed, offersRestart = false), failed.error)
            try {
                val failedRetry = startAttempt(grant = true, awaitAdmission = false)
                second.stopEntered.awaitResult()
                val cleaningUp = awaitStatus { it.captureAttempt == failedRetry && it.error is Error.Visible }
                assertEquals(Error.Visible(null, offersRestart = false), cleaningUp.error)
                assertEquals(UiController.Action.Busy, controller.state.value.action)
            } finally {
                second.allowStopToReturn.complete(Unit)
            }
            val repeated = awaitStatus { it.captureAttempt == null && it.error != null }
            assertEquals(Error.Visible(R.string.mjpeg_error_capture_failed, offersRestart = true), repeated.error)
            assertEquals(UiController.Action.Start(true), controller.state.value.action)

            http.updateServerState(serverFailure)
            awaitStatus { it.error == Error.Visible(null, offersRestart = true) }
            controller.state.awaitValue { it.action == UiController.Action.Start(false) }
            http.updateServerState(HttpDelivery.ServerState.Listening)
            awaitStatus { it.error == repeated.error }

            val retry = startAttempt(grant = true)
            third.startEntered.awaitResult()
            awaitStatus { it.captureAttempt == retry && it.error == Error.Hidden }
            third.allowStartToReturn.complete(Unit)
            awaitStatus { it.isStreaming && it.error == null }
        }
    }

    @Test
    fun invalidRequestHasSpecificMessageOnlyWhenRetryIsAvailable() {
        val engine = ControlledMjpegEngineSession(holdStart = true, activateOnStart = false)
        withHost(engine = engine) {
            ready()
            startAttempt(grant = true)
            engine.startEntered.awaitResult()
            engine.publish(MjpegEngineState(MjpegEngineState.Phase.Failed, ScreenCaptureProblem.InvalidRequest))
            val retryable = awaitStatus { it.captureAttempt == null && it.error != null }
            assertEquals(Error.Visible(R.string.mjpeg_error_invalid_image_settings, offersRestart = false), retryable.error)
            http.updateServerState(serverFailure)
            awaitStatus { it.error == Error.Visible(null, offersRestart = false) }
            assertEquals(UiController.Action.Start(false), controller.state.value.action)
        }
    }

    @Test
    fun mediaFailureClosesAdmissionWhileJpegCleanupIsPending() {
        val engine = ControlledMjpegEngineSession(holdConsumer = true).apply { stopFailure = IllegalStateException("Media stop failed") }
        withHost(engine = engine, cleanupExpected = false) {
            ready()
            val attempt = startStreaming()
            controller.requestStreamStop(attempt)
            engine.consumerUnregisterEntered.awaitResult()
            awaitFailure()
            assertServiceStopPending()
            assertEquals(listOf(attempt), http.acceptedAttempts)
            engine.allowConsumerUnregisterToReturn.complete(Unit)
            awaitStopRequested()
            destroy()
            assertFalse(controller.awaitCleanup())
        }
    }

    @Test
    fun delayedStopAppearsAtThreeSecondsAndClearsOnSuccess() = checkStopDelay(retainFailure = false)

    @Test
    fun delayedStopTemporarilyReplacesCaptureFailure() = checkStopDelay(retainFailure = true)

    @Test
    fun delayedCleanupOfCancelledRetryShowsStopWarningThenRestoresEarlierFailure() {
        val first = ControlledMjpegEngineSession().apply { startFailure = IllegalStateException("Startup failed") }
        val retryEngine = ControlledMjpegEngineSession(holdStart = true, holdStop = true)
        val engines = ArrayDeque(listOf(first, retryEngine))
        withHost(engine = retryEngine, engineFactory = { _, _, _ -> engines.removeFirst() }) {
            ready()
            startAttempt(grant = true, awaitAdmission = false)
            first.stopEntered.awaitResult()
            val earlierFailure = Error.Visible(R.string.mjpeg_error_capture_failed, offersRestart = false)
            awaitStatus { it.captureAttempt == null && it.error == earlierFailure }

            val retry = startAttempt(grant = true)
            retryEngine.startEntered.awaitResult()
            awaitStatus { it.captureAttempt == retry && it.error == Error.Hidden }
            controller.requestStreamStop(retry)
            retryEngine.stopEntered.awaitResult()

            ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(3000))
            val client = http.info.value.servers.single().client()
            http.info.value = http.info.value.copy(clients = listOf(client))
            val delayed = awaitStatus { it.captureAttempt == retry && it.hasConsumer }
            assertEquals(Error.Visible(R.string.mjpeg_stream_stop_delayed, offersRestart = true), delayed.error)
            assertEquals(UiController.Action.Busy, controller.state.value.action)

            retryEngine.allowStopToReturn.complete(Unit)
            awaitIdle()
            assertEquals(earlierFailure, managerObservation.status.value?.error)
        }
    }

    private fun checkStopDelay(retainFailure: Boolean) {
        val engine = ControlledMjpegEngineSession(holdStop = true)
        withHost(engine = engine) {
            ready()
            val attempt = startStreaming()
            if (retainFailure) engine.publish(MjpegEngineState(MjpegEngineState.Phase.Failed, ScreenCaptureProblem.InternalFailure))
            else controller.requestStreamStop(attempt)
            engine.stopEntered.awaitResult()
            val accepted = awaitStatus { !it.isStreaming && it.captureAttempt == attempt }
            val initialError = if (retainFailure) Error.Visible(null, offersRestart = false) else null
            assertEquals(initialError, accepted.error)
            assertFalse(accepted.hasConsumer)
            // Toggle consumer presence to distinguish each new Core report even when its error stays the same.
            val client = http.info.value.servers.single().client()
            ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(2999))
            controller.requestStreamStop(attempt)
            http.info.value = http.info.value.copy(clients = listOf(client))
            val before = awaitStatus { it.hasConsumer && it.captureAttempt == attempt }
            assertEquals(accepted.error, before.error)
            ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(1))
            http.info.value = http.info.value.copy(clients = listOf(client.copy(state = HttpDelivery.ClientInfo.State.Disconnected)))
            val atDeadline = awaitStatus { !it.hasConsumer && it.captureAttempt == attempt }
            assertEquals(Error.Visible(R.string.mjpeg_stream_stop_delayed, offersRestart = true), atDeadline.error)
            assertEquals(UiController.Action.Busy, controller.state.value.action)
            engine.allowStopToReturn.complete(Unit)
            awaitIdle()
            assertEquals(UiController.Action.Start(true), controller.state.value.action)
            val idleError = if (retainFailure) Error.Visible(R.string.mjpeg_error_capture_failed, offersRestart = false) else null
            assertEquals(idleError, managerObservation.status.value?.error)
        }
    }

    @Test
    fun revokedAdmissionBeforeShutdownPreventsConsentReuse() {
        val admitted = AtomicBoolean(true)
        val engine = ControlledMjpegEngineSession(holdStop = true)
        withHost(engine = engine, controllerAdmission = admitted::get) {
            ready()
            controller.requestStreamStop(startStreaming())
            engine.stopEntered.awaitResult()
            duringConfiguration {
                admitted.set(false)
                engine.allowStopToReturn.complete(Unit)
                awaitCapture(CaptureStatus.Stopped)
                assertFalse(http.closed)
                assertTrue(access.savedGrants.isEmpty())
            }
            http.stopEntered.awaitResult()
        }
    }

    @Test
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    fun subscriptionFailureClosesConsentReuseBeforeTheLoopProcessesIt() {
        val http = ControlledHttpDelivery()
        val subscribed = CompletableDeferred<Job>()
        val failSubscription = CompletableDeferred<Unit>()
        val delivery = object : HttpDelivery by http {
            override val info = object : StateFlow<HttpDelivery.Info> by http.info {
                override suspend fun collect(collector: FlowCollector<HttpDelivery.Info>): Nothing {
                    // Fail only the controller subscription. Direct reads must still see a healthy delivery.
                    val controllerSubscription = subscribed.complete(currentCoroutineContext().job)
                    coroutineScope {
                        if (controllerSubscription) launch {
                            failSubscription.await()
                            error("Subscription failed")
                        }
                        http.info.collect(collector)
                    }
                }
            }
        }
        val engine = ControlledMjpegEngineSession(holdStop = true)
        withHost(engine = engine, http = http, delivery = delivery) {
            ready()
            val subscription = subscribed.awaitResult()
            controller.requestStreamStop(startStreaming())
            engine.stopEntered.awaitResult()
            duringConfiguration {
                failSubscription.complete(Unit)
                // The outer collecting job finishes after the catch handler has enqueued the failure.
                withTimeout(5.seconds) { subscription.join() }
                engine.allowStopToReturn.complete(Unit)
                awaitCapture(CaptureStatus.Stopped)
                assertFalse(http.closed)
                assertTrue(access.savedGrants.isEmpty())
            }
            awaitFailure()
        }
    }

    @Test
    fun successfulUserStopOffersOnlyItsOwnGrant() = reuseAfterStop(Termination.None)

    @Test
    fun shutdownAfterUserStopPreventsConsentReuse() = reuseAfterStop(Termination.Shutdown)

    @Test
    fun deliveryFailureBeforeItsQueuedEventPreventsConsentReuse() = reuseAfterStop(Termination.Delivery)

    @Test
    fun discoveryFailureBeforeItsQueuedEventPreventsConsentReuse() = reuseAfterStop(Termination.Discovery)

    @Test
    fun monitorClosureBeforeItsQueuedEventPreventsConsentReuse() = reuseAfterStop(Termination.Closed)

    private enum class Termination { None, Shutdown, Delivery, Discovery, Closed }

    private fun reuseAfterStop(termination: Termination) {
        val engine = ControlledMjpegEngineSession(holdStop = true)
        withHost(engine = engine, cleanupExpected = termination != Termination.Discovery) {
            ready()
            val grant = access.grantNextConsent()
            val attempt = startAttempt()
            awaitStatus { it.isStreaming }
            controller.requestStreamStop(attempt)
            engine.stopEntered.awaitResult()
            awaitStatus { !it.isStreaming && it.captureAttempt == attempt }
            if (termination == Termination.Shutdown) {
                controller.requestModuleShutdown()
                engine.allowStopToReturn.complete(Unit)
                awaitStopRequested()
            } else {
                duringConfiguration {
                    when (termination) {
                        Termination.Delivery -> http.info.value = http.info.value.copy(fatalCause = IllegalStateException("Delivery failure"))
                        Termination.Discovery -> monitor.failDiscovery()
                        Termination.Closed -> monitor.endDiscovery()
                        Termination.None -> Unit
                        Termination.Shutdown -> error("Already closed")
                    }
                    engine.allowStopToReturn.complete(Unit)
                    awaitCapture(CaptureStatus.Stopped)
                }
                if (termination == Termination.None) awaitIdle() else awaitFailure()
            }
            if (termination == Termination.None) assertSame(grant, access.savedGrants.single())
            else assertTrue(access.savedGrants.isEmpty())
        }
    }

    @Test
    fun activeFpsInHistoryUsesEachAttemptsOwnBaselineAndDisappearsDuringSuspension() {
        val first = ControlledMjpegEngineSession().apply { jpegStats = jpegStatsWithPublications(5) }
        val second = ControlledMjpegEngineSession().apply { jpegStats = jpegStatsWithPublications(41) }
        val engines = ArrayDeque(listOf(first, second))
        val framesPerSample = AtomicInteger()
        withHost(engineFactory = { _, _, _ ->
            val engine = engines.removeFirst()
            object : MjpegEngineSession by engine {
                override fun snapshotJpegStats() = engine.run {
                    // Advance time and the counter together on each read, independent of worker scheduling.
                    val delta = framesPerSample.get()
                    if (delta > 0 && !mediaStopped) {
                        ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(2))
                        jpegStats = jpegStatsWithPublications(jpegStats.publishedFrameCount + delta)
                    }
                    jpegStats
                }
            }
        }) {
            ready()
            val attempt = startStreaming()
            val initial = controller.state.awaitValue { it.statistics.sessionStatistics?.jpegStats?.publishedFrameCount == 5L }
            assertNull(initial.statistics.currentFps)
            framesPerSample.set(6)
            val active = controller.state.awaitValue { it.statistics.sessionStatistics?.currentFps == 3.0 }
            assertEquals(3.0, active.statistics.currentFps)
            assertEquals(3.0, active.statistics.history.last().fps)

            first.publish(suspendedCapture)
            val paused = controller.state.awaitValue { it.suspensionProblem != null }
            assertEquals(3.0, paused.statistics.sessionStatistics?.currentFps)
            assertNull(paused.statistics.currentFps)
            assertNull(paused.statistics.history.last().fps)
            first.publish(activeCapture)
            val recovered = controller.state.awaitValue { it.suspensionProblem == null && it.statistics.currentFps == 3.0 }
            val point = recovered.statistics.history.last()
            assertEquals(3.0, point.fps)
            ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(1))
            stopAndAwaitIdle(attempt)
            framesPerSample.set(0)

            assertNotEquals(attempt, startStreaming())
            val baseline = controller.state.awaitValue { it.statistics.sessionStatistics?.jpegStats?.publishedFrameCount == 41L }
            assertNull(baseline.statistics.sessionStatistics?.currentFps)
            assertNull(baseline.statistics.currentFps)
            framesPerSample.set(14)
            val restarted = controller.state.awaitValue { it.statistics.sessionStatistics?.currentFps == 7.0 }
            assertEquals(7.0, restarted.statistics.currentFps)
            assertEquals(7.0, restarted.statistics.history.last().fps)
            assertTrue(point in restarted.statistics.history)
        }
    }

    @Test
    fun restartReplacesSessionStatisticsButKeepsModuleRatesAndHistory() {
        val engine = ControlledMjpegEngineSession().apply { jpegStats = jpegStatsWithPublications(5L) }
        withHost(engine = engine) {
            ready()
            publishSample(1000, 100, 40)
            ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(1))
            val point = publishSample(2000, 300, 140).history.last()
            ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(1))
            val first = startStreaming()
            val during = controller.state.awaitValue { it.statistics.sessionStatistics?.jpegStats?.publishedFrameCount == 5L }
            assertEquals(engine.captureStats.value, during.statistics.sessionStatistics?.captureStats)
            assertEquals(engine.jpegStats, during.statistics.sessionStatistics?.jpegStats)
            engine.jpegStats = jpegStatsWithPublications(9L)
            stopAndAwaitIdle(first)
            val final = controller.state.value.statistics
            assertEquals(engine.jpegStats, final.sessionStatistics?.jpegStats)
            assertEquals(engine.captureStats.value, final.sessionStatistics?.captureStats)
            assertNull(final.currentFps)
            assertFalse(http.closed)

            val second = startAttempt()
            assertNotEquals(first, second)
            val after = publishSample(3000, 700, 340)
            assertNull(after.sessionStatistics)
            assertNull(after.currentFps)
            assertEquals(400.0, after.outgoingBytesPerSecond)
            assertEquals(mapOf(1L to 200.0), after.clientBytesPerSecond)
            assertTrue(point in after.history)
            awaitStatus { !it.isStreaming && it.hasConsumer && it.captureAttempt == second }
        }
        withHost {
            awaitListener()
            val fresh = publishSample(4000, 9000, 9000)
            assertNull(fresh.outgoingBytesPerSecond)
            assertTrue(fresh.clientBytesPerSecond.isEmpty())
            assertNull(fresh.sessionStatistics)
            assertNull(fresh.currentFps)
            assertTrue(fresh.history.size <= 1)
        }
    }
}

private fun MjpegServiceTestHost.screenOff(receiver: BroadcastReceiver) {
    receiver.onReceive(service, Intent(Intent.ACTION_SCREEN_OFF))
}

private suspend fun MjpegServiceTestHost.whileAsleep(block: suspend () -> Unit) {
    val power = shadowOf(service.getSystemService(PowerManager::class.java))
    power.turnScreenOn(false)
    try {
        block()
    } finally {
        power.turnScreenOn(true)
        shadowOf(Looper.getMainLooper()).idle()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [InertMjpegProjectionShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class MjpegControllerScreenOffTest : ControllerButtonTest() {
    @Test
    fun nonInteractiveDisplayRejectsStartBeforeHttpRegistration() = withHost(data = screenOffSettings()) {
        ready()
        whileAsleep {
            clickStart()
            settingsTurn()
            assertTrue(http.registrations.isEmpty())
            assertTrue(access.consentRequests.value.isEmpty())
        }
        startAttempt()
    }

    @Test
    fun priorAttemptReceiverCannotStopSuccessor() = withHost(data = screenOffSettings()) {
        ready()
        val first = startAttempt()
        val previous = screenOffReceivers().single()
        stopAndAwaitIdle(first)
        assertTrue(screenOffReceivers().isEmpty())
        val current = startAttempt()
        screenOff(previous)
        settingsTurn()
        assertPending(current)
        screenOff(screenOffReceivers().single())
        awaitIdle()
        assertTrue(screenOffReceivers().isEmpty())
        assertFalse(http.closed)
    }

    @Test
    fun disabledRegistrationRemainsStaleAfterReenablingWithinOneAttempt() = withHost(data = screenOffSettings()) {
        ready()
        val attempt = startAttempt()
        val obsolete = screenOffReceivers().single()
        settingsTurn { copy(behavior = behavior.copy(stopOnScreenOff = false)) }
        settingsTurn()
        assertTrue(screenOffReceivers().isEmpty())
        screenOff(obsolete)
        settingsTurn()
        assertPending(attempt)
        settingsTurn { copy(behavior = behavior.copy(stopOnScreenOff = true)) }
        settingsTurn()
        screenOff(obsolete)
        settingsTurn()
        assertPending(attempt)
        screenOff(screenOffReceivers().single())
        awaitIdle()
    }

    @Test
    fun enablingScreenOffWhileAsleepEndsPendingConsent() = withHost {
        ready()
        val attempt = startAttempt()
        whileAsleep {
            settings.updateData { copy(behavior = behavior.copy(stopOnScreenOff = true)) }
            awaitIdle()
        }
        assertEquals(listOf(attempt), access.projectionCreationFinishes)
        assertFalse(http.closed)
    }

    @Test
    fun enablingScreenOffWhileAsleepStopsConfirmedCaptureWithoutSavingConsent() =
        withHost(engine = ControlledMjpegEngineSession()) {
            ready()
            startStreaming()
            whileAsleep {
                settings.updateData { copy(behavior = behavior.copy(stopOnScreenOff = true)) }
                awaitIdle()
            }
            assertNull(managerObservation.status.value?.error)
            assertTrue(access.savedGrants.isEmpty())
            assertTrue(screenOffReceivers().isEmpty())
        }

    @Test
    fun screenOffEndsConfirmedCaptureWithoutOfferingConsentForReuse() =
        withHost(data = screenOffSettings(), engine = ControlledMjpegEngineSession()) {
            ready()
            startStreaming()
            screenOff(screenOffReceivers().single())
            awaitIdle()
            assertTrue(access.savedGrants.isEmpty())
            assertTrue(screenOffReceivers().isEmpty())
        }

    @Test
    fun rejectedHttpRegistrationRetiresReceiverWithoutRequestingConsent() = withHost(data = screenOffSettings()) {
        ready()
        val subscribed = CompletableDeferred<Boolean>()
        http.onRegister = {
            subscribed.complete(screenOffReceivers().size == 1)
            http.requestStop()
        }
        clickStart()
        assertTrue(subscribed.awaitResult())
        // Closing delivery cannot subsequently accept a retry. Wait for publication after rejection.
        val id = http.publishServer(state = serverFailure)
        controller.state.awaitValue { it.addressServers.singleOrNull()?.serverId == id }
        assertTrue(http.acceptedAttempts.isEmpty())
        assertTrue(access.consentRequests.value.isEmpty())
        assertTrue(screenOffReceivers().isEmpty())
    }

    @Test
    fun wakeLockFollowsConfirmedCaptureAndIsReleasedBySuccessfulCleanup() {
        ShadowPowerManager.clearWakeLocks()
        val engine = ControlledMjpegEngineSession(holdStart = true)
        withHost(data = defaults().copy(behavior = StreamBehaviorSettings(keepScreenAwake = true)), engine = engine) {
            ready()
            val attempt = startAttempt(grant = true)
            awaitCapture(CaptureStatus.Active)
            assertNull(ShadowPowerManager.getLatestWakeLock())
            engine.allowStartToReturn.complete(Unit)
            awaitStatus { it.isStreaming }
            compose.waitUntil(5_000) { ShadowPowerManager.getLatestWakeLock()?.isHeld == true }
            val lock = checkNotNull(ShadowPowerManager.getLatestWakeLock())
            settings.updateData { copy(behavior = behavior.copy(keepScreenAwake = false)) }
            compose.waitUntil(5_000) { !lock.isHeld }
            settings.updateData { copy(behavior = behavior.copy(keepScreenAwake = true)) }
            compose.waitUntil(5_000) { lock.isHeld }
            engine.publish(suspendedCapture)
            controller.state.awaitValue { it.suspensionProblem != null }
            assertTrue(lock.isHeld)
            stopAndAwaitIdle(attempt)
            settingsTurn()
            assertFalse(lock.isHeld)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [FallibleScreenOffContextShadow::class, InertMjpegProjectionShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class MjpegControllerReceiverFailureTest : ControllerButtonTest() {
    @After
    fun resetReceiverFailures() {
        FallibleScreenOffContextShadow.failRegistration = false
        FallibleScreenOffContextShadow.failRemoval = false
        FallibleScreenOffContextShadow.leaked?.let { (context, receiver) ->
            FallibleScreenOffContextShadow.leaked = null
            context.unregisterReceiver(receiver)
        }
    }

    @Test
    fun failedRegistrationRejectsOnlyCurrentStart() = withHost(data = screenOffSettings()) {
        ready()
        FallibleScreenOffContextShadow.failRegistration = true
        clickStart()
        assertEquals(Error.Visible(null, offersRestart = true), awaitStatus { it.error != null }.error)
        assertTrue(http.registrations.isEmpty())
        assertTrue(access.consentRequests.value.isEmpty())
        FallibleScreenOffContextShadow.failRegistration = false
        startAttempt()
    }

    @Test
    fun failedRegistrationWhileEnablingEndsCurrentAttempt() = withHost {
        ready()
        val attempt = startAttempt()
        FallibleScreenOffContextShadow.failRegistration = true
        settings.updateData { copy(behavior = behavior.copy(stopOnScreenOff = true)) }
        val idle = awaitStatus { it.captureAttempt == null && it.error != null }
        assertEquals(Error.Visible(null, offersRestart = true), idle.error)
        assertEquals(listOf(attempt), access.projectionCreationFinishes)
        assertFalse(http.closed)
    }

    @Test
    fun failedRegistrationWhileEnablingStopsConfirmedCaptureWithoutSavingConsent() =
        withHost(engine = ControlledMjpegEngineSession()) {
            ready()
            startStreaming()
            FallibleScreenOffContextShadow.failRegistration = true
            settings.updateData { copy(behavior = behavior.copy(stopOnScreenOff = true)) }
            awaitIdle()
            assertEquals(Error.Visible(null, offersRestart = true), managerObservation.status.value?.error)
            assertTrue(access.savedGrants.isEmpty())
            assertTrue(screenOffReceivers().isEmpty())
        }

    @Test
    fun failedRemovalPreventsReregistrationAndFailsModuleCleanup() =
        withHost(data = screenOffSettings(), cleanupExpected = false) {
            ready()
            val attempt = startAttempt()
            FallibleScreenOffContextShadow.failRemoval = true
            stopAndAwaitIdle(attempt)
            assertEquals(Error.Visible(null, offersRestart = true), managerObservation.status.value?.error)
            FallibleScreenOffContextShadow.failRemoval = false
            clickStart()
            settingsTurn()
            assertEquals(listOf(attempt), http.registrations)
            assertEquals(listOf(attempt), access.consentRequests.value)
            assertTrue(managerHandle.isAdmitted())
        }

    @Test
    fun confirmationPreservesNewerReceiverRemovalFailure() {
        val engine = ControlledMjpegEngineSession(holdStart = true)
        withHost(data = screenOffSettings(), engine = engine, cleanupExpected = false) {
            ready()
            startAttempt(grant = true)
            engine.startEntered.awaitResult()
            FallibleScreenOffContextShadow.failRemoval = true
            settings.updateData { copy(behavior = behavior.copy(stopOnScreenOff = false)) }
            awaitStatus { it.error != null }
            engine.allowStartToReturn.complete(Unit)
            val streaming = awaitStatus { it.isStreaming }
            assertEquals(Error.Visible(null, offersRestart = true), streaming.error)
            assertFalse(http.closed)
        }
    }
}

@Implements(className = "android.app.ContextImpl", isInAndroidSdk = false)
internal class FallibleScreenOffContextShadow : ShadowContextImpl() {
    companion object {
        @Volatile
        var failRegistration = false

        @Volatile
        var failRemoval = false

        @Volatile
        var leaked: Pair<Context, BroadcastReceiver>? = null
    }

    @RealObject
    private lateinit var context: Context
    private val registrations = mutableSetOf<BroadcastReceiver>()

    @Implementation
    protected override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter): Intent? {
        val screenOff = filter.hasAction(Intent.ACTION_SCREEN_OFF)
        if (screenOff && failRegistration) throw SecurityException("Registration denied")
        val result = super.registerReceiver(receiver, filter)
        if (screenOff && receiver != null) registrations += receiver
        return result
    }

    @Implementation
    protected override fun unregisterReceiver(receiver: BroadcastReceiver) {
        if (receiver in registrations && failRemoval) {
            leaked = context to receiver
            throw IllegalStateException("Receiver removal failed")
        }
        super.unregisterReceiver(receiver)
        registrations -= receiver
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [InertMjpegProjectionShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class MjpegControllerCioTest : ControllerButtonTest() {
    @Test
    fun changingPinRevokesOldTokenBeforeStart() = checkAccessBeforeStart(protectedInitially = true)

    @Test
    fun enablingPinProtectionRevokesAnonymousAccessBeforeStart() = checkAccessBeforeStart(protectedInitially = false)

    private fun checkAccessBeforeStart(protectedInitially: Boolean) {
        val engine = ControlledMjpegEngineSession()
        val initial = AccessSettings(protectedInitially, AccessSettings.PinPolicy.Permanent, SecretValue("123456"))
        withCio(engine, initial, withAccess = true) { delivery, server, logo ->
            val endpoint = URI("http://127.0.0.1:${server.port}/jpeg")
            fun protectedUrl() = endpoint.resolve("/jpeg?token=${assertNotNull(delivery.appliedToken).value}")
            val previous = if (protectedInitially) protectedUrl() else endpoint
            assertViewerJpeg(previous, logo)

            // Keep the real UI save behind a transaction that already owns the store mutex.
            coroutineScope {
                val prior = HeldCall()
                launch {
                    settings.updateData {
                        prior.hold()
                        this
                    }
                }
                try {
                    prior.entered.awaitResult()
                    if (protectedInitially) {
                        compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_access_pin)).performClick()
                        compose.onNode(hasSetTextAction()).performTextReplacement("654321")
                        compose.closeTestModal()
                    } else {
                        togglePinProtection()
                    }
                    awaitStart(enabled = false)
                    assertTrue(access.consentRequests.value.isEmpty())
                } finally {
                    prior.resume()
                }
            }

            awaitStart(enabled = true)
            assertTrue(access.consentRequests.value.isEmpty())
            assertEquals(403, requestViewer(previous, logo.size).status)
            val current = protectedUrl()
            assertViewerJpeg(current, logo)
            startStreaming()
            val frame = byteArrayOf(-1, -40, 0x45, 0x67, -1, -39)
            engine.deliver(frame)
            assertViewerJpeg(current, frame)
            assertEquals(403, requestViewer(previous, logo.size).status)
        }
    }

    @Test
    fun stopRestoresPlaceholderOnSameCioListener() {
        val engine = ControlledMjpegEngineSession(holdStop = true)
        withCio(engine) { delivery, server, logo ->
            val attempt = startStreaming()
            val expected = byteArrayOf(-1, -40, 0x11, 0x22, -1, -39)
            val borrowed = expected.copyOf()
            engine.deliver(borrowed)
            borrowed.fill(0)
            val live = requestHttpJpeg(server.port)
            assertEquals(200, live.status)
            assertContentEquals(expected, live.bytes)

            fun assertPlaceholder() {
                assertEquals(listOf(server), delivery.info.value.servers)
                val placeholder = requestHttpJpeg(server.port)
                assertEquals(200, placeholder.status)
                assertContentEquals(logo, placeholder.bytes)
            }

            controller.requestStreamStop(attempt)
            try {
                engine.stopEntered.awaitResult()
                assertPlaceholder()
            } finally {
                engine.allowStopToReturn.complete(Unit)
            }
            awaitIdle()
            assertPlaceholder()
        }
    }

    @Test
    fun appliedLinkChangesOnlyAfterSuccessfulCleanup() {
        val engine = ControlledMjpegEngineSession(holdStop = true)
        val initial = AccessSettings(true, AccessSettings.PinPolicy.Permanent, SecretValue("123456"))
        withCio(engine, initial) { delivery, server, logo ->
            val endpoint = URI("http://127.0.0.1:${server.port}/jpeg")
            fun appliedUrl(): URI {
                val url = assertNotNull(controller.state.value.addressServers.single().accessUrl).value
                val token = assertNotNull(delivery.appliedToken)
                assertTrue(url == "http://127.0.0.1:${server.port}/?token=${token.value}")
                return URI(url)
            }

            fun exchange(link: URI): String {
                val response = requestViewer(link, logo.size)
                assertEquals(303, response.status)
                return assertNotNull(response.cookie).substringBefore(';')
            }

            val previous = appliedUrl()
            val cookie = exchange(previous)
            assertViewerJpeg(endpoint, logo, cookie)
            val attempt = startStreaming()
            assertTrue(controller.state.value.hidePinOnCapture)
            val replacement = SecretValue("654321")
            settings.updateData { copy(access = access.copy(pin = replacement, hidePinOnCaptureStart = false)) }
            val deferred = controller.state.awaitValue { it.action == UiController.Action.Stop(attempt) && !it.hidePinOnCapture }
            assertTrue(settings.data.first().access.pin == replacement)
            assertTrue(deferred.appliedPin == initial.pin)
            assertTrue(previous == appliedUrl())
            assertViewerJpeg(endpoint, logo, cookie)

            controller.requestStreamStop(attempt)
            engine.stopEntered.awaitResult()
            val stopping = controller.state.awaitValue { it.action == UiController.Action.Busy }
            assertTrue(stopping.appliedPin == initial.pin)
            assertTrue(previous == appliedUrl())
            val oldTokenRequest = endpoint.resolve("/jpeg?${previous.rawQuery}")
            assertViewerJpeg(oldTokenRequest, logo)
            engine.allowStopToReturn.complete(Unit)
            controller.state.awaitValue { it.action == UiController.Action.Start(true) && it.appliedPin == replacement }
            val successor = appliedUrl()
            assertTrue(previous != successor)
            assertEquals(403, requestViewer(oldTokenRequest, logo.size).status)
            assertEquals(403, requestViewer(endpoint, logo.size, cookie).status)
            assertViewerJpeg(endpoint, logo, exchange(successor))
        }
    }

    private fun withCio(
        engine: ControlledMjpegEngineSession,
        access: AccessSettings = AccessSettings(),
        withAccess: Boolean = false,
        block: suspend MjpegServiceTestHost.(KtorHttpDelivery, HttpDelivery.ServerInfo, ByteArray) -> Unit,
    ) {
        val loopback = InetAddress.getByName("127.0.0.1")
        val port = ServerSocket(0, 1, loopback).use { it.localPort }
        val data = defaults().copy(network = NetworkSettings(filter = allIpv4, httpPort = port), access = access)
        val realDelivery = KtorHttpDelivery(httpTestContext())
        try {
            withHost(data = data, engine = engine, delivery = realDelivery) {
                monitor.publish(snapshot(httpTestAddress().representative))
                val listening = realDelivery.awaitHttpInfo { it.servers.singleOrNull()?.state == HttpDelivery.ServerState.Listening }
                controller.state.awaitValue { it.action == UiController.Action.Start(true) }
                showButton(withAccess)
                val logo = service.assets.open("mjpeg/screenstream-logo.jpg").use { it.readBytes() }
                block(realDelivery, listening.servers.single(), logo)
                assertNull(realDelivery.info.value.fatalCause)
                assertFalse(managerObservation.failed.isCompleted)
            }
            // Only controller cleanup can have released this listener at this point.
            ServerSocket().use { socket ->
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(loopback, port))
            }
        } catch (failure: Throwable) {
            val failures = MjpegTestFailures(failure)
            runBlocking { failures.attempt { realDelivery.stopHttpTestDelivery() } }
            failures.rethrow()
        }
    }

    private fun assertViewerJpeg(url: URI, expected: ByteArray, cookie: String? = null) {
        val response = requestViewer(url, expected.size, cookie)
        assertEquals(200, response.status)
        assertContentEquals(expected, response.bytes)
    }

    private fun requestViewer(url: URI, maximumBodyBytes: Int, cookie: String? = null): ViewerResponse {
        val connection = url.toURL().openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 5_000
            connection.readTimeout = 5_000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Connection", "close")
            cookie?.let { connection.setRequestProperty("Cookie", it) }
            val status = connection.responseCode
            val input = if (status >= 400) connection.errorStream else connection.inputStream
            val bytes = input?.use { it.readNBytes(maximumBodyBytes + 1) } ?: byteArrayOf()
            check(bytes.size <= maximumBodyBytes)
            return ViewerResponse(status, connection.getHeaderField("Set-Cookie"), bytes)
        } finally {
            connection.disconnect()
        }
    }

    private class ViewerResponse(val status: Int, val cookie: String?, val bytes: ByteArray)
}
