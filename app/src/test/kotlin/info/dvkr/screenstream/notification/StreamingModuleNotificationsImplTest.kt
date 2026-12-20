package info.dvkr.screenstream.notification

import android.app.NotificationManager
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
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

@RunWith(RobolectricTestRunner::class)
@Config(application = ScreenStreamTestApplication::class, sdk = [35])
internal class StreamingModuleNotificationsImplTest {
    @Test
    fun buildForegroundKeepsExitAndPerAttemptStopActionsWhenNotificationsAreDisabled() {
        val appContext = RuntimeEnvironment.getApplication()
        val notificationManager = appContext.getSystemService(NotificationManager::class.java)
        shadowOf(notificationManager).setNotificationsEnabled(false)
        val notifications = StreamingModuleNotificationsImpl(appContext)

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
