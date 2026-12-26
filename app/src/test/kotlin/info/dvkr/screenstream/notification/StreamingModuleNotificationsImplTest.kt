package info.dvkr.screenstream.notification

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import info.dvkr.screenstream.R
import info.dvkr.screenstream.ScreenStreamTestApplication
import io.screenstream.core.manager.StreamingModuleActionReceiver
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModule.CaptureAttemptId
import io.screenstream.core.module.StreamingModule.InstanceId
import io.screenstream.core.module.StreamingModuleNotifications.Channel
import io.screenstream.core.module.StreamingModuleNotifications.ForegroundAction
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPausedLooper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(application = ScreenStreamTestApplication::class, sdk = [35])
internal class StreamingModuleNotificationsImplTest {
    private val appContext = RuntimeEnvironment.getApplication()
    private val notificationManager = appContext.getSystemService(NotificationManager::class.java)

    @Test
    @Config(sdk = [26, 35], qualifiers = "en")
    fun channelsAreReadyBeforeRegistrationAndFollowLocaleChangesAcrossRegistration() {
        notificationManager.createNotificationChannel(NotificationChannel(Channel.Error.id, "Old", NotificationManager.IMPORTANCE_NONE))
        val oldNotification = Notification.Builder(appContext, Channel.Error.id)
            .setSmallIcon(R.drawable.ic_notification_small_24dp)
            .build()
        listOf(1000, 310, 210).forEach { notificationManager.notify(it, oldNotification) }
        assertEquals(3, notificationManager.activeNotifications.size)

        val notifications = startNotifications {
            assertTrue(notificationManager.activeNotifications.isEmpty())
            assertChannelNames()
            assertEquals(0, localeReceiverCount())
            val originalName = appContext.getString(R.string.app_notification_channel_streaming)
            RuntimeEnvironment.setQualifiers("+fr")
            assertNotEquals(originalName, appContext.getString(R.string.app_notification_channel_streaming))
            assertEquals(originalName, channel(Channel.Streaming).name)
        }
        assertChannelNames()
        assertEquals(1, localeReceiverCount())

        RuntimeEnvironment.setQualifiers("+de")
        appContext.sendBroadcast(Intent(Intent.ACTION_LOCALE_CHANGED))
        shadowOf(Looper.getMainLooper()).idle()
        assertChannelNames()
        repeat(2) { notifications.syncNotificationChannels(appContext) }
        assertEquals(1, localeReceiverCount())
        assertEquals(NotificationManager.IMPORTANCE_NONE, channel(Channel.Error).importance)
    }

    @Test
    fun registrationFailureLeavesTheChannelsUsable() {
        startNotifications(failRegistration = true) { RuntimeEnvironment.setQualifiers("+fr") }

        assertEquals(0, localeReceiverCount())
        assertChannelNames()
    }

    @Test
    @Config(sdk = [25])
    fun beforeNotificationChannelsNoLocaleReceiverIsRegistered() {
        StreamingModuleNotificationsImpl(appContext)

        assertEquals(0, localeReceiverCount())
    }

    private fun startNotifications(
        failRegistration: Boolean = false,
        whileRegistering: () -> Unit = {},
    ): StreamingModuleNotificationsImpl {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val main = Looper.getMainLooper()
        val context = object : ContextWrapper(appContext) {
            var registrationThread: Thread? = null

            override fun getApplicationContext(): Context = this

            override fun registerReceiver(
                receiver: BroadcastReceiver?,
                filter: IntentFilter,
                broadcastPermission: String?,
                scheduler: Handler?,
                flags: Int,
            ): Intent? {
                registrationThread = Thread.currentThread()
                entered.countDown()
                if (registrationThread != main.thread) assertTrue(release.await(5, TimeUnit.SECONDS))
                if (failRegistration) throw SecurityException("Registration denied")
                return super.registerReceiver(receiver, filter, broadcastPermission, scheduler, flags)
            }
        }
        val looper = shadowOf(main) as ShadowPausedLooper
        val notifications = StreamingModuleNotificationsImpl(context)
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertNotEquals(main.thread, context.registrationThread)
            whileRegistering()
            looper.idle()
        } finally {
            release.countDown()
            // Wait for the IO coroutine to post the locale check back to Main.
            looper.poll(5_000)
            looper.idle()
        }
        return notifications
    }

    private fun localeReceiverCount(): Int =
        shadowOf(appContext).registeredReceivers.count { it.intentFilter.hasAction(Intent.ACTION_LOCALE_CHANGED) }

    private fun channel(channel: Channel): NotificationChannel = assertNotNull(notificationManager.getNotificationChannel(channel.id))

    private fun assertChannelNames() {
        assertEquals(appContext.getString(R.string.app_notification_channel_streaming), channel(Channel.Streaming).name)
        assertEquals(appContext.getString(R.string.app_notification_channel_error), channel(Channel.Error).name)
    }

    @Test
    fun buildForegroundKeepsExitAndPerAttemptStopActionsWhenNotificationsAreDisabled() {
        shadowOf(notificationManager).setNotificationsEnabled(false)
        val notifications = startNotifications()

        val exitIntent = StreamingModuleActionReceiver.exitAction(appContext)
        val waitingNotification = notifications.buildForeground(ForegroundAction.Exit(exitIntent))
        val exitAction = waitingNotification.actions.single()
        assertEquals(exitIntent, exitAction.actionIntent)
        assertEquals(appContext.getString(R.string.app_action_exit), exitAction.title.toString())

        val instanceId = InstanceId(StreamingModule.Id("mjpeg"))
        repeat(2) {
            val stopIntent = StreamingModuleActionReceiver.stopAction(appContext, CaptureAttemptId(instanceId))
            val streamingNotification = notifications.buildForeground(ForegroundAction.StopStream(stopIntent))
            val stopAction = streamingNotification.actions.single()
            assertEquals(stopIntent, stopAction.actionIntent)
            assertEquals(appContext.getString(R.string.app_notification_stop), stopAction.title.toString())
            assertEquals(Channel.Streaming.id, streamingNotification.channelId)
            assertNotNull(notificationManager.getNotificationChannel(streamingNotification.channelId))
        }
    }
}
