package io.screenstream.core.permission

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.annotation.MainThread
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.core.app.ActivityCompat
import androidx.core.net.toUri
import kotlinx.coroutines.flow.StateFlow

/**
 * Runtime permissions used by streaming modules. Each entry selects an explanation. Entries with the
 * same [androidPermission] share a grant and, within a host, a [PermissionState] flow and
 * any active request.
 *
 * @property androidPermission Android manifest permission name used for permission checks and requests.
 */
@Stable
@SuppressLint("InlinedApi")
public enum class RuntimePermission(public val androidPermission: String) {
    /**
     * Requires `POST_NOTIFICATIONS` on API 33+. [RuntimePermission.isGranted] also checks app-wide
     * notification settings on every API level.
     */
    Notifications(Manifest.permission.POST_NOTIFICATIONS),

    /** Core requires `ACCESS_LOCAL_NETWORK` when both the device and target SDK are at API level 37 or higher. */
    LocalNetwork(Manifest.permission.ACCESS_LOCAL_NETWORK),

    /** Explains why microphone and device audio need `RECORD_AUDIO`. */
    RecordAudio(Manifest.permission.RECORD_AUDIO),

    /** Explains why microphone input needs `RECORD_AUDIO`. */
    Microphone(Manifest.permission.RECORD_AUDIO),

    /** Explains why capturing device playback needs `RECORD_AUDIO`. */
    DeviceAudio(Manifest.permission.RECORD_AUDIO);

    /** Whether this OS and target SDK require a runtime grant for this permission. */
    public fun isRequired(context: Context): Boolean = when (this) {
        Notifications -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        LocalNetwork -> (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) &&
                (context.applicationInfo.targetSdkVersion >= Build.VERSION_CODES.CINNAMON_BUN)

        RecordAudio, Microphone, DeviceAudio -> true
    }

    /**
     * Returns `true` if the runtime grant is held or unnecessary and, for [Notifications], the app has
     * notifications enabled. Services and other code outside the UI can call this directly. It does not
     * inspect individual channels, manifest declarations or other prerequisites.
     */
    public fun isGranted(context: Context): Boolean =
        isRuntimeGrantHeldOrNotRequired(context) &&
                (this != Notifications || context.getSystemService(NotificationManager::class.java).areNotificationsEnabled())

    /**
     * Returns `true` when the permission is required and denied and Android recommends showing a
     * rationale. A `false` result alone cannot distinguish a first request from permanent denial.
     */
    public fun shouldShowRationale(activity: Activity): Boolean =
        isRequiredAndDenied(activity) && ActivityCompat.shouldShowRequestPermissionRationale(activity, androidPermission)

    /**
     * Suggests opening settings when [Notifications] are disabled app-wide despite a held or unnecessary
     * runtime grant.
     *
     * For a required, denied permission, settings are also suggested if [androidPermission] is in
     * [permissionsWithObservedRationale] and Android no longer recommends a rationale. This can indicate
     * permanent denial. Include names for which Android recommended a rationale and remove them on a
     * confirmed runtime grant.
     */
    public fun suggestsSettings(activity: Activity, permissionsWithObservedRationale: Collection<String>): Boolean =
        (this == Notifications && !isGranted(activity) && isRuntimeGrantHeldOrNotRequired(activity)) ||
                (androidPermission in permissionsWithObservedRationale && isRequiredAndDenied(activity) &&
                        !ActivityCompat.shouldShowRequestPermissionRationale(activity, androidPermission))

    private fun isRuntimeGrantHeldOrNotRequired(context: Context): Boolean =
        !isRequired(context) || context.checkSelfPermission(androidPermission) == PackageManager.PERMISSION_GRANTED

    private fun isRequiredAndDenied(activity: Activity): Boolean =
        isRequired(activity) && activity.checkSelfPermission(androidPermission) == PackageManager.PERMISSION_DENIED

    /**
     * Opens app notification settings for [Notifications] on API 26+ and app details otherwise. Handle
     * launch failures. When launch fails or the user returns from settings, finish the request and
     * recheck [isGranted].
     *
     * @throws ActivityNotFoundException if Android finds no Activity for the selected settings destination.
     * @throws SecurityException if Android refuses the settings launch for security reasons.
     */
    @Throws(ActivityNotFoundException::class, SecurityException::class)
    public fun openSettings(activity: Activity) {
        val intent = if (this == Notifications && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${activity.packageName}".toUri())
        }
        activity.startActivity(intent)
    }
}

/** Last known state for the request UI. Check [RuntimePermissions.isGranted] before protected work. */
@Immutable
public enum class PermissionState {
    /** The last check reported that the permission was available. */
    Granted,

    /** The UI can offer a request. The host may be busy and Android decides whether to show a prompt. */
    Requestable,

    /** The last published check suggested settings. See [RuntimePermission.suggestsSettings]. */
    SettingsSuggested,

    /** The host is handling this Android permission's request through an explanation, system prompt or settings. */
    Requesting,
}

/**
 * Requests runtime permissions at the Activity root. Screen capture consent is handled separately.
 *
 * [RuntimePermissionHost][io.screenstream.core.compose.RuntimePermissionHost] provides this interface
 * through [LocalRuntimePermissions][io.screenstream.core.compose.LocalRuntimePermissions]. A request
 * can outlive its initiating screen. The host restores an active request from saved state when the
 * Activity is recreated. A pending system prompt also needs its result callback.
 *
 * Before proceeding, check [isGranted] and whether the original action still applies.
 */
public interface RuntimePermissions {
    /**
     * Returns the last known UI state for [permission] as a flow. Within the host, entries with the same
     * [RuntimePermission.androidPermission] share a flow initialized on the first call for that name. The
     * host refreshes it on Activity resume and around permission requests. [PermissionState.Requesting]
     * persists until the request ends, even if [isGranted] already returns `true`.
     */
    @MainThread
    public fun state(permission: RuntimePermission): StateFlow<PermissionState>

    /**
     * Checks current availability with [RuntimePermission.isGranted]. This can return `true` while request
     * UI is still open.
     */
    public fun isGranted(permission: RuntimePermission): Boolean

    /**
     * Requests [permission] on the main thread. Returns `false` unless the Activity is resumed.
     *
     * While resumed, the host returns `true` without opening new UI if [isGranted] already returns `true`,
     * even during another request. If the permission is missing, the host accepts the request and returns
     * `true` when idle. If the permission is missing and another request is active, the host returns
     * `false`, even for the same Android permission. Rejected requests are never queued.
     *
     * Check [isGranted] before protected work. An accepted request can still be denied.
     */
    @MainThread
    public fun tryRequest(permission: RuntimePermission): Boolean
}
