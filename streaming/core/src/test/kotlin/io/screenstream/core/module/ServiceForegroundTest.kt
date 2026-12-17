package io.screenstream.core.module

import android.app.Notification
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import io.screenstream.core.CoreKoinTestRule
import io.screenstream.core.StreamingModuleManager
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    shadows = [ServicePlatformShadow::class, ServiceNotificationShadow::class, ServiceAppOpsShadow::class],
)
@LooperMode(LooperMode.Mode.PAUSED)
internal class ServiceForegroundTest {
    @get:Rule(order = Int.MIN_VALUE)
    val koin = CoreKoinTestRule()

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    @Config(sdk = [24, 33, 34])
    fun initialWaitingForegroundStartsControllerWithPlatformSupportedType() {
        withHost(startImmediately = false) { host ->
            host.notifications.enabled = false
            host.deliverStart()
            assertEquals(1, host.factoryCalls)
            assertEquals(ServiceDescriptor.foregroundSlot.id, host.foregroundIdAtFactory)
            host.assertCurrentExit(assertNotNull(host.notificationAtFactory))
            assertTrue(host.controller.started)
            assertTrue(host.controller.handle.isAdmitted())
            val promotion = host.platform.promotionAttempts.single()
            assertEquals(ServiceDescriptor.foregroundSlot.id, promotion.id)
            if (Build.VERSION.SDK_INT >= 29) {
                val expected = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
                assertEquals(expected, promotion.types)
                assertEquals(expected, host.service.foregroundServiceType)
            } else assertNull(promotion.types)
            val state = assertIs<StreamingModuleManager.State.Running>(host.manager.state.value)
            assertEquals(host.controller.instanceId, state.instanceId)
            assertEquals(
                StreamingModule.Status(isStreaming = false, hasConsumer = false, captureAttempt = null, error = null),
                state.status,
            )
        }
    }

    @Test
    fun bindingIsUnsupportedAndStartCommandsAreNotSticky(): Unit = runBlocking {
        withHost(startImmediately = false) { host ->
            assertNull(host.service.onBind(host.startIntent))
            val before = host.foregroundEffectCounts()
            val attempt = StreamingModule.CaptureAttemptId(StreamingModule.InstanceId(ServiceDescriptor.id))
            assertFalse(host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false))
            host.service.updateCaptureNotification(attempt, showStopAction = true)
            host.service.leaveCaptureForeground(attempt)
            host.appOps.emit(null)
            host.drainMain()
            assertEquals(before, host.foregroundEffectCounts())
            assertFalse(host.controllerCreated)
            assertTrue(host.platform.promotionAttempts.isEmpty())

            assertEquals(Service.START_NOT_STICKY, host.service.onStartCommand(host.startIntent, 0, 1))
            host.scheduler.runCurrent()
            assertTrue(host.controller.started)
            assertEquals(Service.START_NOT_STICKY, host.service.onStartCommand(null, 0, 2))
            assertEquals(Service.START_NOT_STICKY, host.service.onStartCommand(Intent("unknown"), 0, 3))
            assertEquals(1, host.factoryCalls)
            assertEquals(1, host.platform.promotionAttempts.size)
            assertFalse(host.platform.isStoppedBySelf)
        }
    }

    @Test
    fun unownedNullCommandStopsItsStart() = checkUnownedCommand(null)

    @Test
    fun unownedUnknownCommandStopsItsStart() = checkUnownedCommand(Intent("unknown"))

    private fun checkUnownedCommand(intent: Intent?) {
        withHost(startImmediately = false) { host ->
            assertEquals(Service.START_NOT_STICKY, host.service.onStartCommand(intent, 0, 7))
            assertEquals(7, host.platform.stopSelfResultId)
            assertTrue(host.platform.isStoppedBySelf)
            assertEquals(0, host.factoryCalls)
            assertTrue(host.platform.promotionAttempts.isEmpty())
        }
    }

    @Test
    @Config(sdk = [33])
    fun initialWaitingDoesNotRequireTypeConfirmationBeforeApi34() {
        withHost(startImmediately = false) { host ->
            host.platform.reportedType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            host.deliverStart()
            assertEquals(0, host.platform.promotionAttempts.single().types)
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, host.service.foregroundServiceType)
            assertTrue(host.controller.started)
            assertIs<StreamingModuleManager.State.Running>(host.manager.state.value)
        }
    }

    @Test
    fun exitDuringInitialConstructionPreventsPromotionAndFactory() {
        withHost(startImmediately = false) { host ->
            var exitAccepted = false
            host.notifications.onNextForegroundBuild = { exitAccepted = host.manager.exit() }
            host.deliverStart()
            assertTrue(exitAccepted)
            assertEquals(0, host.factoryCalls)
            assertTrue(host.platform.promotionAttempts.isEmpty())
            assertEquals(1, host.platform.stopSelfResultId)
            host.awaitClosed()
        }
    }

    @Test
    fun waitingExitActionStartsClosingAndRequestsModuleShutdown() {
        withHost { host ->
            val exit = host.assertCurrentExit(assertNotNull(host.notificationAtFactory))
            exit.pendingIntent.send()
            host.drainMain()
            assertFalse(host.controller.handle.isAdmitted())
            assertTrue(host.controller.shutdownRequested.isCompleted)
            assertEquals(StreamingModuleManager.State.Closing, host.manager.state.value)
        }
    }

    @Test
    @Config(sdk = [24, 29, 34])
    fun captureSwitchesFromExitToStopAndReleaseRestoresWaiting(): Unit = runBlocking {
        withHost { host ->
            val attempt = host.attempt()
            assertIs<StreamingModuleNotifications.ForegroundAction.Exit>(host.notifications.buildAttempts.single())
            assertEquals(ServiceDescriptor.foregroundSlot.id, host.platform.lastForegroundNotificationId)
            if (Build.VERSION.SDK_INT >= 29) {
                assertEquals(if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0, host.service.foregroundServiceType)
            }
            // Foreground content is required even when delivery is blocked.
            host.notifications.enabled = false
            val waitingBuilds = host.notifications.builtTitles.size
            assertTrue(host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false))
            assertEquals(waitingBuilds + 1, host.notifications.builtTitles.size)
            assertEquals(ServiceDescriptor.foregroundSlot.id, host.platform.lastForegroundNotificationId)
            assertTrue(host.platform.isLastForegroundNotificationAttached)
            host.assertCurrentExit(host.platform.promotionAttempts.last().notification)
            if (Build.VERSION.SDK_INT >= 29) assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, host.service.foregroundServiceType)

            host.service.updateCaptureNotification(attempt, showStopAction = true)
            val action = assertIs<StreamingModuleNotifications.ForegroundAction.StopStream>(host.lastPostedAction())
            assertSame(host.notifications.buildAttempts.last(), action)
            action.pendingIntent.send()
            host.drainMain()
            assertEquals(listOf(attempt to true), host.controller.stopRequests)
            val captureBuilds = host.notifications.builtTitles.size
            host.service.leaveCaptureForeground(attempt)
            assertEquals(captureBuilds + 1, host.notifications.builtTitles.size)
            host.assertCurrentExit(host.platform.promotionAttempts.last().notification)
            assertFalse(host.platform.isForegroundStopped)
            if (Build.VERSION.SDK_INT >= 29) {
                assertEquals(if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0, host.service.foregroundServiceType)
            }
            assertTrue(host.platform.isLastForegroundNotificationAttached)
            val waiting = when {
                Build.VERSION.SDK_INT >= 34 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                Build.VERSION.SDK_INT >= 29 -> 0
                else -> null
            }
            val capture = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else null
            assertEquals(listOf(waiting, capture, waiting), host.platform.promotionAttempts.map { it.types })
            assertTrue(host.platform.promotionAttempts.all { it.id == ServiceDescriptor.foregroundSlot.id })
        }
    }

    @Test
    @Config(sdk = [29, 30])
    fun microphoneTypeIsAddedOnlyWhenRequiredAndSupported(): Unit = runBlocking {
        withHost { host ->
            val withMicrophone = host.attempt()
            assertTrue(host.service.enterCaptureForeground(withMicrophone, requiresMicrophoneType = true))
            val expected = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                    if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
            assertEquals(expected, host.platform.promotionAttempts.last().types)
            assertEquals(expected, host.service.foregroundServiceType)
            host.service.leaveCaptureForeground(withMicrophone)
            assertTrue(host.service.enterCaptureForeground(host.attempt(), requiresMicrophoneType = false))
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, host.service.foregroundServiceType)
        }
    }

    @Test
    fun contentChangesKeepExactMaskAndSlotWithoutPromotingAndRepeatedPresentationIsInert(): Unit = runBlocking {
        withHost { host ->
            val attempt = host.attempt()
            host.service.enterCaptureForeground(attempt, requiresMicrophoneType = true)
            val promotions = host.platform.promotionAttempts.size
            val posts = host.posts.attempts.size
            val builds = host.notifications.builtTitles.size
            host.service.updateCaptureNotification(attempt, showStopAction = false)
            assertEquals(builds, host.notifications.builtTitles.size)
            assertEquals(posts, host.posts.attempts.size)
            host.service.updateCaptureNotification(attempt, showStopAction = true)
            assertEquals(host.notifications.builtTitles.last(), host.posts.attempts.last().title)
            host.service.updateCaptureNotification(attempt, showStopAction = true)
            assertEquals(builds + 1, host.notifications.builtTitles.size)
            assertEquals(posts + 1, host.posts.attempts.size)
            host.service.updateCaptureNotification(attempt, showStopAction = false)
            assertIs<StreamingModuleNotifications.ForegroundAction.Exit>(host.notifications.buildAttempts.last())
            assertEquals(host.notifications.builtTitles.last(), host.posts.attempts.last().title)
            host.service.updateCaptureNotification(attempt, showStopAction = false)
            assertEquals(builds + 2, host.notifications.builtTitles.size)
            assertEquals(posts + 2, host.posts.attempts.size)
            assertEquals(host.posts.attempts.drop(posts), host.posts.successful.takeLast(2))
            assertTrue(host.posts.attempts.drop(posts).all { it.id == ServiceDescriptor.foregroundSlot.id })
            assertEquals(promotions, host.platform.promotionAttempts.size)
            assertEquals(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                host.service.foregroundServiceType
            )
            host.service.leaveCaptureForeground(attempt)
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, host.service.foregroundServiceType)
            assertTrue(host.platform.isLastForegroundNotificationAttached)
        }
    }

    private fun ServiceTestHost.assertCurrentExit(notification: Notification): StreamingModuleNotifications.ForegroundAction.Exit {
        val title = assertNotNull(notification.extras.getCharSequence(Notification.EXTRA_TITLE)).toString()
        assertEquals(notifications.builtTitles.last(), title)
        return assertIs<StreamingModuleNotifications.ForegroundAction.Exit>(notifications.actionsByTitle[title])
    }

    private inline fun <T> withHost(startImmediately: Boolean = true, block: (ServiceTestHost) -> T): T =
        ServiceTestHost(temporaryFolder.newFolder()).withService(startImmediately, block)
}
