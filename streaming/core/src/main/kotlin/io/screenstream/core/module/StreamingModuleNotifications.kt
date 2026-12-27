package io.screenstream.core.module

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import androidx.annotation.AnyThread
import androidx.annotation.StringRes

/**
 * The app supplies this provider to build foreground notifications and post or cancel error notifications.
 * Callers decide when to request each operation.
 *
 * At each process start, cancel error notifications left by the previous process before controllers
 * publish. Their recovery actions target instances that no longer exist.
 */
public interface StreamingModuleNotifications {
    /**
     * The provider creates each channel before use on API 26+. [id] identifies the Android channel and
     * [defaultImportance] sets its initial importance.
     */
    public enum class Channel(public val id: String, public val defaultImportance: Int) {
        Streaming("io.screenstream.notification.CHANNEL_STREAMING", NotificationManager.IMPORTANCE_DEFAULT),
        Error("io.screenstream.notification.CHANNEL_ERROR", NotificationManager.IMPORTANCE_HIGH),
    }

    /** A stable positive foreground notification ID reserved for one Android Service component. */
    public class ForegroundSlot(public val id: Int)

    /**
     * Builds foreground content with a small icon and priority `PRIORITY_LOW` or higher. On API 26+, ensure
     * [Channel.Streaming] exists and use it for the notification. Build the content even when delivery is
     * blocked. Construction failures propagate to the Service.
     */
    @AnyThread
    public fun buildForeground(action: ForegroundAction): Notification

    /**
     * Attempts to post [content] under the caller's positive [notificationId], using [Channel.Error]
     * on API 26+. If [content] is null, always attempt cancellation, even when posting is disabled.
     * Delivery is best effort.
     *
     * Reserve controller notification IDs separately from foreground slots, [NOTIFICATION_ID_MODULE_ERROR]
     * and any other IDs that can be in use at the same time.
     */
    @AnyThread
    public fun updateError(notificationId: Int, content: ErrorContent?)

    /**
     * Checks whether notifications are enabled for [channel] using the app's permission, app-wide settings
     * and channel importance where applicable. The result does not guarantee visibility or determine
     * foreground service eligibility.
     */
    @AnyThread
    public fun areNotificationsEnabled(channel: Channel): Boolean

    /**
     * Returns a resolvable intent for [channel] settings on API 26+ or app details on earlier versions.
     * Returns null if no such intent is available.
     */
    @AnyThread
    public fun channelSettingsIntent(channel: Channel): Intent?

    /**
     * Use [Exit] while waiting or preparing capture. Use [StopStream] once capture is confirmed and
     * [Exit] again if the controller restores it during cleanup. Exit targets the app. Stop targets
     * one capture attempt.
     *
     * Attach [pendingIntent] from [io.screenstream.core.manager.StreamingModuleActionReceiver] unchanged.
     */
    public sealed interface ForegroundAction {
        public val pendingIntent: PendingIntent

        public data class Exit(override val pendingIntent: PendingIntent) : ForegroundAction

        public data class StopStream(override val pendingIntent: PendingIntent) : ForegroundAction
    }

    /**
     * Error notification content. Pass null to [StreamingModuleNotifications.updateError] to cancel
     * the notification.
     */
    public sealed interface ErrorContent {
        /**
         * The controller chooses [message] and clears the notification when the error resolves or the
         * instance shuts down. Use text suitable for public display on the lock screen and during
         * screen sharing.
         *
         * If present, [recoveryAction] comes from `StreamingModuleActionReceiver.recoveryAction` and targets
         * the instance's current error episode.
         */
        public data class Text(
            public val message: String,
            public val recoveryAction: PendingIntent? = null,
        ) : ErrorContent

        /**
         * The manager selects [messageResource]. If it is null, the app supplies generic module
         * problem text.
         */
        public data class ModuleProblem(
            @get:StringRes public val messageResource: Int? = null,
        ) : ErrorContent
    }

    public companion object {
        /**
         * Notification ID reserved for the manager's module problem. Foreground slots must use
         * different IDs.
         */
        public const val NOTIFICATION_ID_MODULE_ERROR: Int = 1000
    }
}
