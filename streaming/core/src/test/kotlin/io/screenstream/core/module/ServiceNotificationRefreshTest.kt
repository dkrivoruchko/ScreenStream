package io.screenstream.core.module

import android.os.Build
import android.os.Looper
import io.screenstream.core.CoreKoinTestRule
import io.screenstream.core.StreamingModuleManager
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    shadows = [ServicePlatformShadow::class, ServiceNotificationShadow::class, ServiceAppOpsShadow::class],
)
@LooperMode(LooperMode.Mode.PAUSED)
internal class ServiceNotificationRefreshTest {
    @get:Rule(order = Int.MIN_VALUE)
    val koin = CoreKoinTestRule()

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    @Config(sdk = [32, 33])
    fun notificationPermissionWatchIsRegisteredAndRemovedOnlyFromApi33() {
        withHost { host ->
            if (Build.VERSION.SDK_INT >= 33) {
                val watch = host.appOps.watches.single()
                assertEquals("android:post_notification", watch.op)
                assertEquals(host.service.packageName, watch.packageName)
                host.destroy()
                assertEquals(listOf(watch.listener), host.appOps.removals)
            } else {
                assertTrue(host.appOps.watches.isEmpty())
                host.destroy()
                assertTrue(host.appOps.removals.isEmpty())
            }
        }
    }

    @Test
    fun permissionCallbacksFilterPackageAndChannelAndRepostCurrentContentWithoutRebuilding(): Unit = runBlocking {
        withHost { host ->
            fun repost(changedPackage: String?, title: String): StreamingModuleNotifications.ForegroundAction {
                val attempts = host.posts.attempts.size
                val delivered = host.posts.successful.size
                val builds = host.notifications.buildAttempts.size
                val expected = ServiceNotificationShadow.Post(ServiceDescriptor.foregroundSlot.id, title)
                host.appOps.emit(changedPackage)
                assertEquals(attempts, host.posts.attempts.size) // Listener only enqueues Main work.
                host.drainMain()
                assertEquals(listOf(expected), host.posts.attempts.drop(attempts))
                assertEquals(listOf(expected), host.posts.successful.drop(delivered))
                assertEquals(builds, host.notifications.buildAttempts.size)
                return host.lastPostedAction()
            }

            val initialPosts = host.posts.attempts.size
            val waiting = host.notifications.builtTitles.single()
            host.appOps.emit("another.package")
            host.drainMain()
            assertEquals(initialPosts, host.posts.attempts.size)
            assertTrue(host.notifications.channelChecks.isEmpty())
            assertIs<StreamingModuleNotifications.ForegroundAction.Exit>(repost(host.service.packageName, waiting))

            val attempt = host.attempt()
            assertTrue(host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false))
            host.service.updateCaptureNotification(attempt, showStopAction = true)
            val builds = host.notifications.builtTitles.size
            assertIs<StreamingModuleNotifications.ForegroundAction.StopStream>(repost(null, host.notifications.builtTitles.last()))
            assertEquals(builds, host.notifications.builtTitles.size)

            host.service.updateCaptureNotification(attempt, showStopAction = false)
            assertIs<StreamingModuleNotifications.ForegroundAction.Exit>(repost(null, host.notifications.builtTitles.last()))
            assertEquals(builds + 1, host.notifications.builtTitles.size)

            host.service.updateCaptureNotification(attempt, showStopAction = true)
            assertIs<StreamingModuleNotifications.ForegroundAction.StopStream>(host.lastPostedAction())
            host.service.leaveCaptureForeground(attempt)
            assertIs<StreamingModuleNotifications.ForegroundAction.Exit>(repost(null, host.notifications.builtTitles.last()))
            assertEquals(builds + 3, host.notifications.builtTitles.size)

            val posts = host.posts.attempts.size
            host.notifications.enabled = false
            host.appOps.emit(host.service.packageName)
            host.drainMain()
            assertEquals(posts, host.posts.attempts.size)
            assertEquals(List(5) { StreamingModuleNotifications.Channel.Streaming }, host.notifications.channelChecks)
        }
    }

    @Test
    fun permissionRefreshSkipsClosedAdmission() {
        withHost { host ->
            val posts = host.posts.attempts.size
            host.service.closeForegroundAdmission()
            host.appOps.emit(host.service.packageName)
            host.drainMain()
            assertEquals(posts, host.posts.attempts.size)
            assertTrue(host.notifications.channelChecks.isEmpty())
        }
    }

    @Test
    fun permissionRefreshSkipsStaleInstance() {
        withHost { host ->
            val posts = host.posts.attempts.size
            host.manager.exit()
            assertFalse(host.controller.handle.isAdmitted())
            host.appOps.emit(host.service.packageName)
            host.drainMain()
            assertEquals(posts, host.posts.attempts.size)
            assertTrue(host.notifications.channelChecks.isEmpty())
        }
    }

    @Test
    fun permissionRefreshSkipsPostWhenProviderClosesForegroundAdmission() {
        withHost { host ->
            val posts = host.posts.attempts.size
            host.notifications.onNextStreamingChannelCheck = { host.service.closeForegroundAdmission() }

            host.appOps.emit(null)
            host.drainMain()

            assertEquals(listOf(StreamingModuleNotifications.Channel.Streaming), host.notifications.channelChecks)
            assertEquals(posts, host.posts.attempts.size)
            assertTrue(host.controller.handle.isAdmitted())
        }
    }

    @Test
    fun permissionRefreshSkipsPostWhenProviderExitsCurrentInstance() {
        withHost { host ->
            val original = host.controller
            val posts = host.posts.attempts.size
            host.notifications.onNextStreamingChannelCheck = { assertTrue(host.manager.exit()) }

            host.appOps.emit(null)
            host.drainMain()

            assertEquals(listOf(StreamingModuleNotifications.Channel.Streaming), host.notifications.channelChecks)
            assertFalse(original.handle.isAdmitted())
            assertEquals(posts, host.posts.attempts.size)
        }
    }

    @Test
    fun permissionRefreshPostsLatestContentWhenProviderPublishesStopInline(): Unit = runBlocking {
        withHost { host ->
            val attempt = host.attempt()
            assertTrue(host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false))
            val posts = host.posts.attempts.size
            val builds = host.notifications.builtTitles.size
            host.notifications.onNextStreamingChannelCheck = {
                val update = async(start = CoroutineStart.UNDISPATCHED) {
                    host.service.updateCaptureNotification(attempt, showStopAction = true)
                }
                assertTrue(update.isCompleted)
                assertFalse(update.isCancelled)
            }

            host.appOps.emit(null)
            host.drainMain()

            assertEquals(listOf(StreamingModuleNotifications.Channel.Streaming), host.notifications.channelChecks)
            assertEquals(builds + 1, host.notifications.builtTitles.size)
            assertIs<StreamingModuleNotifications.ForegroundAction.StopStream>(host.notifications.buildAttempts.last())
            val stopPost = ServiceNotificationShadow.Post(ServiceDescriptor.foregroundSlot.id, host.notifications.builtTitles.last())
            assertEquals(listOf(stopPost, stopPost), host.posts.attempts.drop(posts))
        }
    }

    @Test
    fun destructionRemovesQueuedRefreshAndLateCallbackCannotRepost() {
        withHost { host ->
            host.drainMain()
            val looper = shadowOf(Looper.getMainLooper())
            val posts = host.posts.attempts.size
            var queueIdleInCallback = false
            // ServiceController.destroy() drains Main after the destruction callback returns.
            host.controller.onDestroyed = { queueIdleInCallback = looper.isIdle }
            assertTrue(looper.isIdle)
            host.appOps.emit(host.service.packageName)
            assertFalse(looper.isIdle)
            host.destroy()
            assertTrue(queueIdleInCallback)
            host.appOps.emit(null) // Supplied late delivery of the original callback.
            host.drainMain()
            assertEquals(posts, host.posts.attempts.size)
            assertTrue(host.notifications.channelChecks.isEmpty())
            assertTrue(host.controller.destructionHookEntered.isCompleted)
        }
    }

    @Test
    fun registrationFailureIsBestEffortAndDoesNotBlockForegroundOrControllerStartup() {
        ServiceAppOpsShadow.watchFailure = IllegalStateException("Watch registration")
        try {
            withHost { host ->
                assertEquals(1, host.appOps.watches.size)
                assertTrue(host.controller.started)
                assertTrue(host.controller.handle.isAdmitted())
                assertFalse(host.controller.shutdownRequested.isCompleted)
                assertEquals(1, host.platform.promotionAttempts.size)
            }
        } finally {
            ServiceAppOpsShadow.watchFailure = null
        }
    }

    @Test
    fun fixtureCleansUpListenerAndManagerAfterServiceCreationFails() {
        val failure = AssertionError("Service creation failed during watch registration")
        val host = ServiceTestHost(temporaryFolder.newFolder())
        ServiceAppOpsShadow.watchFailure = failure
        try {
            assertCause(failure, assertFails {
                host.withService { error("Service startup unexpectedly succeeded") }
            })

            val watch = host.appOps.watches.single()
            assertSame(watch.listener, host.appOps.removals.single())
            assertEquals(StreamingModuleManager.State.Closed, host.manager.state.value)
            assertTrue(host.destroyed)
            assertEquals(0, host.factoryCalls)
        } finally {
            ServiceAppOpsShadow.watchFailure = null
        }
    }

    @Test
    fun unregistrationFailureStillRemovesQueuedRefreshNotifiesControllerAndCompletesReceipt(): Unit = runBlocking {
        withHost { host ->
            host.drainMain()
            val receipt = async(start = CoroutineStart.UNDISPATCHED) { host.service.stopAndAwaitDestruction() }
            val before = host.foregroundEffectCounts()
            host.appOps.unwatchFailure = IllegalStateException("Watch removal")
            val looper = shadowOf(Looper.getMainLooper())
            var queueIdleInCallback = false
            host.controller.onDestroyed = { queueIdleInCallback = looper.isIdle }
            assertTrue(looper.isIdle)
            host.appOps.emit(host.service.packageName)
            assertFalse(looper.isIdle)
            host.destroy()
            assertTrue(queueIdleInCallback)
            assertTrue(host.controller.destructionHookEntered.isCompleted)
            assertTrue(withTimeout(5.seconds) { receipt.await() })
            assertSame(host.appOps.watches.single().listener, host.appOps.removals.single())
            host.appOps.emit(null)
            host.drainMain()
            assertEquals(before, host.foregroundEffectCounts())
        }
    }

    @Test
    fun refreshProviderAndPostingFailuresRemainBestEffortAndLaterRefreshCanSucceed() {
        withHost { host ->
            val posts = host.posts.attempts.size
            host.notifications.availabilityFailure = IllegalStateException("Channel lookup")
            host.appOps.emit(null)
            host.drainMain()
            assertEquals(listOf(StreamingModuleNotifications.Channel.Streaming), host.notifications.channelChecks)
            assertEquals(posts, host.posts.attempts.size)
            assertTrue(host.controller.handle.isAdmitted())
            assertFalse(host.controller.shutdownRequested.isCompleted)
            host.notifications.availabilityFailure = null
            val successful = host.posts.successful.size
            host.posts.postFailure = IllegalStateException("Refresh posting")
            host.appOps.emit(null)
            host.drainMain()
            assertEquals(posts + 1, host.posts.attempts.size)
            assertTrue(host.controller.handle.isAdmitted())
            assertFalse(host.controller.shutdownRequested.isCompleted)
            assertEquals(successful, host.posts.successful.size)
            host.posts.postFailure = null
            val checks = host.notifications.channelChecks.size
            host.notifications.onNextStreamingChannelCheck = { throw IOException("Channel lookup") }
            host.appOps.emit(null)
            host.drainMain()
            assertEquals(listOf(StreamingModuleNotifications.Channel.Streaming), host.notifications.channelChecks.drop(checks))
            assertEquals(posts + 1, host.posts.attempts.size)
            assertTrue(host.controller.handle.isAdmitted())
            assertFalse(host.controller.shutdownRequested.isCompleted)
            host.appOps.emit(null)
            host.drainMain()
            assertEquals(posts + 2, host.posts.attempts.size)
            assertEquals(successful + 1, host.posts.successful.size)
            assertEquals(host.notifications.builtTitles.single(), host.posts.successful.last().title)
        }
    }

    private inline fun <T> withHost(startImmediately: Boolean = true, block: (ServiceTestHost) -> T): T =
        ServiceTestHost(temporaryFolder.newFolder()).withService(startImmediately, block)
}
