package io.screenstream.core.module

import android.app.Service
import android.content.pm.ServiceInfo
import android.os.Build
import io.screenstream.core.CoreKoinTestRule
import io.screenstream.core.StreamingModuleManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    shadows = [ServicePlatformShadow::class, ServiceNotificationShadow::class, ServiceAppOpsShadow::class],
)
@LooperMode(LooperMode.Mode.PAUSED)
internal class ServiceForegroundFailureTest {
    @get:Rule(order = Int.MIN_VALUE)
    val koin = CoreKoinTestRule()

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun initialExitBuildFailureStopsOnlyTheDeliveredStart() = checkRejectedStart {
        it.notifications.buildFailure = IllegalStateException("Initial Exit")
    }

    @Test
    fun initialPlatformFailureStopsOnlyTheDeliveredStart() = checkRejectedStart {
        it.platform.setThrowInStartForeground(IllegalStateException("Initial foreground"))
    }

    @Test
    fun unconfirmedSpecialUseStopsBeforeControllerCreation() = checkRejectedStart {
        it.platform.ignoreTypedForegroundPromotion = true
    }

    private fun checkRejectedStart(arrange: (ServiceTestHost) -> Unit) {
        withHost(startImmediately = false) { host ->
            arrange(host)
            assertEquals(Service.START_NOT_STICKY, host.service.onStartCommand(host.startIntent, 0, 23))
            host.scheduler.runCurrent()
            assertIs<StreamingModuleNotifications.ForegroundAction.Exit>(host.notifications.buildAttempts.single())
            if (host.notifications.buildFailure == null) {
                assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, host.platform.promotionAttempts.single().types)
                if (host.platform.ignoreTypedForegroundPromotion) assertEquals(0, host.service.foregroundServiceType)
            } else assertTrue(host.platform.promotionAttempts.isEmpty())
            assertEquals(0, host.factoryCalls)
            assertFalse(host.controllerCreated)
            assertTrue(host.platform.isStoppedBySelf)
            assertEquals(23, host.platform.stopSelfResultId)
            val failed = assertIs<StreamingModuleManager.State.Failed>(host.manager.state.value)
            assertEquals(ServiceDescriptor.id, failed.instanceId.moduleId)
            assertNull(failed.messageResource)
        }
    }

    @Test
    fun captureWithExtraTypeFailsEvenWhenProjectionBitIsSet(): Unit = runBlocking {
        withHost { host ->
            val attempt = host.attempt()
            host.platform.reportedType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            assertFailsWith<IllegalStateException> { host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false) }
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, host.platform.promotionAttempts.last().types)
            assertTerminalFailure(host, attempt)
        }
    }

    @Test
    fun captureMissingRequiredMicrophoneTypeFailsEvenWhenProjectionIsConfirmed(): Unit = runBlocking {
        withHost { host ->
            val attempt = host.attempt()
            val promotions = host.platform.promotionAttempts.size
            host.platform.reportedType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            assertFailsWith<IllegalStateException> { host.service.enterCaptureForeground(attempt, requiresMicrophoneType = true) }
            assertEquals(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                host.platform.promotionAttempts.drop(promotions).single().types,
            )
            assertTerminalFailure(host, attempt)
        }
    }

    @Test
    fun captureTypeQueryFailureRetainsPlatformCause(): Unit = runBlocking {
        withHost { host ->
            val attempt = host.attempt()
            val failure = IllegalStateException("Query foreground types")
            host.platform.typeQueryFailure = failure
            assertSame(failure, assertFailsWith<IllegalStateException> {
                host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false)
            })
            assertTerminalFailure(host, attempt)
        }
    }

    @Test
    fun capturePromotionFailureRetainsPlatformCause(): Unit = runBlocking {
        withHost { host ->
            val failure = IllegalStateException("Capture promotion")
            host.platform.setThrowInStartForeground(failure)
            val attempt = host.attempt()
            assertSame(failure, assertFailsWith<IllegalStateException> { host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false) })
            assertTerminalFailure(host, attempt)
        }
    }

    @Test
    fun waitingRestorationFailureRetainsPlatformCause(): Unit = runBlocking {
        withHost { host ->
            val attempt = host.attempt()
            assertTrue(host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false))
            val failure = IllegalStateException("Waiting restoration")
            host.platform.setThrowInStartForeground(failure)
            assertCause(failure, assertFailsWith<IllegalStateException> { host.service.leaveCaptureForeground(attempt) })
            assertTerminalFailure(host, attempt)
        }
    }

    private suspend fun assertTerminalFailure(host: ServiceTestHost, attempt: StreamingModule.CaptureAttemptId) {
        assertTrue(host.controller.shutdownRequested.isCompleted)
        assertFalse(host.controller.handle.isAdmitted())
        host.scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Failed(host.controller.instanceId), host.manager.state.value)
        val before = host.foregroundEffectCounts()
        assertFalse(host.service.enterCaptureForeground(host.attempt(), requiresMicrophoneType = false))
        host.service.updateCaptureNotification(attempt, showStopAction = true)
        host.service.leaveCaptureForeground(attempt)
        assertEquals(before, host.foregroundEffectCounts())
    }

    @Test
    fun waitingExitFailureBlocksReentryBeforeOriginalServiceStops(): Unit = runBlocking {
        withHost { host ->
            val original = host.controller
            val attempt = host.attempt()
            assertTrue(host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false))
            host.service.updateCaptureNotification(attempt, showStopAction = true)
            val promotions = host.platform.promotionAttempts.size
            val posts = host.posts.attempts.size
            val builds = host.notifications.buildAttempts.size
            val failure = IllegalStateException("Waiting Exit construction")
            val reentrantReleases = mutableListOf<Job>()
            val mediaCleanupSettled = CompletableDeferred<Unit>()
            val receipt = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                original.shutdownRequested.await()
                mediaCleanupSettled.await()
                host.service.stopAndAwaitDestruction()
            }
            try {
                assertFalse(original.shutdownRequested.isCompleted)
                assertTrue(host.platform.events.isEmpty())
                assertFalse(receipt.isCompleted)
                original.onShutdown = {
                    reentrantReleases.add(async(Dispatchers.Main.immediate, start = CoroutineStart.UNDISPATCHED) {
                        host.service.leaveCaptureForeground(attempt)
                        assertFalse(host.service.enterCaptureForeground(host.attempt(), requiresMicrophoneType = false))
                    })
                }
                host.notifications.buildFailure = failure

                assertCause(failure, assertFailsWith<IllegalStateException> { host.service.leaveCaptureForeground(attempt) })
                assertTrue(reentrantReleases.isNotEmpty())
                assertTrue(reentrantReleases.all { it.isCompleted && !it.isCancelled })
                original.onShutdown = {}
                assertTrue(original.shutdownRequested.isCompleted)
                assertFalse(original.handle.isAdmitted())
                assertTrue(host.platform.events.isEmpty())
                assertFalse(receipt.isCompleted)
                assertEquals(promotions, host.platform.promotionAttempts.size)
                assertEquals(posts, host.posts.attempts.size)
                assertEquals(builds + 1, host.notifications.buildAttempts.size)
                assertIs<StreamingModuleNotifications.ForegroundAction.Exit>(host.notifications.buildAttempts.last())
                host.service.leaveCaptureForeground(attempt)
                assertEquals(builds + 1, host.notifications.buildAttempts.size)
                host.appOps.emit(null)
                host.drainMain()
                assertTrue(host.notifications.channelChecks.isEmpty())
                assertEquals(posts, host.posts.attempts.size)
                host.scheduler.runCurrent()
                assertEquals(StreamingModuleManager.State.Failed(original.instanceId), host.manager.state.value)

                mediaCleanupSettled.complete(Unit)
                assertEquals(listOf("stop"), host.platform.events)
                assertFalse(receipt.isCompleted)
                var completedDuringDestruction: Boolean? = null
                original.onDestroyed = { completedDuringDestruction = receipt.isCompleted }
                host.destroy()

                assertEquals(false, completedDuringDestruction)
                assertTrue(withTimeout(5.seconds) { receipt.await() })
                assertTrue(original.destructionHookEntered.isCompleted)
                assertFalse(host.platform.isLastForegroundNotificationAttached)
                assertFalse(original.cleanup.isCompleted)
            } finally {
                original.onShutdown = {}
                receipt.cancel()
                host.drainMain()
                host.destroy()
            }
        }
    }

    @Test
    @Config(sdk = [29, 34])
    fun ignoredCapturePromotionFailsInstanceAndClosesForegroundAdmission(): Unit = runBlocking {
        withHost { host ->
            @Suppress("DEPRECATION")
            val waitingType = if (Build.VERSION.SDK_INT >= 34) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE
            }
            assertEquals(waitingType, host.service.foregroundServiceType)
            val promotions = host.platform.promotionAttempts.size
            val posts = host.posts.attempts.size
            val attempt = host.attempt()
            host.platform.ignoreTypedForegroundPromotion = true

            assertFailsWith<IllegalStateException> { host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false) }
            val rejected = host.platform.promotionAttempts.drop(promotions).single()
            assertEquals(ServiceDescriptor.foregroundSlot.id, rejected.id)
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, rejected.types)
            assertEquals(waitingType, host.service.foregroundServiceType)
            assertTerminalFailure(host, attempt)
            assertEquals(posts, host.posts.attempts.size)
            assertEquals(promotions + 1, host.platform.promotionAttempts.size)
        }
    }

    @Test
    @Config(sdk = [29, 34])
    fun ignoredWaitingRestorationFailsInstanceAndPreventsAnotherPromotion(): Unit = runBlocking {
        withHost { host ->
            val attempt = host.attempt()
            assertTrue(host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false))
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, host.service.foregroundServiceType)
            val promotions = host.platform.promotionAttempts.size
            val posts = host.posts.attempts.size
            host.platform.ignoreTypedForegroundPromotion = true

            assertFailsWith<IllegalStateException> { host.service.leaveCaptureForeground(attempt) }
            val rejected = host.platform.promotionAttempts.drop(promotions).single()

            @Suppress("DEPRECATION")
            val waitingType = if (Build.VERSION.SDK_INT >= 34) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE
            }
            assertEquals(ServiceDescriptor.foregroundSlot.id, rejected.id)
            assertEquals(waitingType, rejected.types)
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, host.service.foregroundServiceType)
            assertTerminalFailure(host, attempt)
            assertEquals(posts, host.posts.attempts.size)
            assertEquals(promotions + 1, host.platform.promotionAttempts.size)
        }
    }

    @Test
    fun captureEntryBuildFailurePropagatesAndCallerRollbackAllowsAnotherAttempt(): Unit = runBlocking {
        withHost { host ->
            val attempt = host.attempt()
            val nextAttempt = host.attempt()
            val promotions = host.platform.promotionAttempts.size
            val posts = host.posts.attempts.size
            val failure = IllegalStateException("Capture foreground content construction")
            host.notifications.buildFailure = failure
            try {
                val thrown = assertFailsWith<IllegalStateException> {
                    host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false)
                }
                assertSame(failure, thrown)
                host.notifications.buildFailure = null
                val buildsAfterFailedEntry = host.notifications.buildAttempts.size
                assertFailsWith<IllegalStateException> {
                    host.service.enterCaptureForeground(nextAttempt, requiresMicrophoneType = false)
                }
                assertEquals(buildsAfterFailedEntry, host.notifications.buildAttempts.size)
                assertEquals(promotions, host.platform.promotionAttempts.size)
                assertEquals(posts, host.posts.attempts.size)
                assertTrue(host.controller.handle.isAdmitted())
                assertFalse(host.controller.shutdownRequested.isCompleted)
            } finally {
                host.notifications.buildFailure = null
                host.service.leaveCaptureForeground(attempt)
            }

            assertTrue(host.service.enterCaptureForeground(nextAttempt, requiresMicrophoneType = false))
            host.service.leaveCaptureForeground(nextAttempt)
        }
    }

    @Test
    fun contentBuildFailureDoesNotCloseAdmissionAndSamePresentationCanBeRetried(): Unit = runBlocking {
        withHost { host ->
            val attempt = host.attempt()
            host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false)
            val posts = host.posts.attempts.size
            val failure = IllegalStateException("Content construction")
            host.notifications.buildFailure = failure
            assertCause(failure, assertFailsWith<IllegalStateException> { host.service.updateCaptureNotification(attempt, showStopAction = true) })
            assertEquals(posts, host.posts.attempts.size)
            assertTrue(host.controller.handle.isAdmitted())
            assertFalse(host.controller.shutdownRequested.isCompleted)
            val previous = host.notifications.builtTitles.last()
            host.appOps.emit(null)
            host.drainMain()
            assertEquals(posts + 1, host.posts.attempts.size)
            assertEquals(previous, host.posts.successful.last().title)
            host.notifications.buildFailure = null
            host.service.updateCaptureNotification(attempt, showStopAction = true)
            assertEquals(posts + 2, host.posts.attempts.size)
            assertIs<StreamingModuleNotifications.ForegroundAction.StopStream>(host.notifications.buildAttempts.last())
        }
    }

    @Test
    fun contentPostingFailureClosesAdmissionReportsFailureAndPreservesPlatformCause(): Unit = runBlocking {
        withHost { host ->
            val attempt = host.attempt()
            host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false)
            val failure = IllegalStateException("Content posting")
            val delivered = host.posts.successful.size
            host.posts.postFailure = failure
            assertCause(failure, assertFailsWith<IllegalStateException> { host.service.updateCaptureNotification(attempt, showStopAction = true) })
            assertEquals(delivered, host.posts.successful.size)
            host.posts.postFailure = null
            assertTerminalFailure(host, attempt)
        }
    }

    private inline fun <T> withHost(startImmediately: Boolean = true, block: (ServiceTestHost) -> T): T =
        ServiceTestHost(temporaryFolder.newFolder()).withService(startImmediately, block)
}
