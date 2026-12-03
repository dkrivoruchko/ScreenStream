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
 * Runtime permissions used by streaming modules. Each entry selects a request explanation; entries sharing
 * [androidPermission] share one grant, one [PermissionState] and any active request.
 *
 * @property androidPermission Android manifest permission name shared by all aliases of the same grant.
 */
@Stable
@SuppressLint("InlinedApi")
public enum class RuntimePermission(public val androidPermission: String) {
    /** POST_NOTIFICATIONS on API 33+; availability also requires app-wide enablement on every API. */
    Notifications(Manifest.permission.POST_NOTIFICATIONS),

    /** ACCESS_LOCAL_NETWORK is required when both device and target SDK are API 37+. */
    LocalNetwork(Manifest.permission.ACCESS_LOCAL_NETWORK),

    /** General RECORD_AUDIO explanation, sharing grant, state and request UI with the audio aliases. */
    RecordAudio(Manifest.permission.RECORD_AUDIO),

    /** Microphone explanation for the same RECORD_AUDIO grant, state and request. */
    Microphone(Manifest.permission.RECORD_AUDIO),

    /** Device-audio explanation for the same RECORD_AUDIO grant, state and request. */
    DeviceAudio(Manifest.permission.RECORD_AUDIO);

    /** Whether this OS and target SDK require a runtime grant for this permission. */
    public fun isRequired(context: Context): Boolean = when (this) {
        Notifications -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        LocalNetwork -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN && context.applicationInfo.targetSdkVersion >= Build.VERSION_CODES.CINNAMON_BUN
        RecordAudio, Microphone, DeviceAudio -> true
    }

    /**
     * Whether the runtime grant is held or not required and, for [Notifications], notifications are enabled
     * app-wide. Channel settings, manifest declarations, and other prerequisites are not checked. Usable from
     * Services and process work.
     */
    public fun isGranted(context: Context): Boolean =
        (!isRequired(context) || context.checkSelfPermission(androidPermission) == PackageManager.PERMISSION_GRANTED) &&
                (this != Notifications || context.getSystemService(NotificationManager::class.java).areNotificationsEnabled())

    /**
     * Whether Android currently recommends a rationale for this required, denied permission. False does not
     * distinguish a first request from permanent denial.
     */
    public fun shouldShowRationale(activity: Activity): Boolean =
        isRequiredAndDenied(activity) && ActivityCompat.shouldShowRequestPermissionRationale(activity, androidPermission)

    /**
     * Whether a request should open settings. This applies when [Notifications] are disabled app-wide
     * and the runtime grant is held or unnecessary, or when a required, denied permission in
     * [permissionsWithObservedRationale] no longer shows a rationale. The history hints at possible
     * permanent denial.
     */
    public fun suggestsSettings(activity: Activity, permissionsWithObservedRationale: Collection<String>): Boolean =
        (this == Notifications && !isGranted(activity) &&
                (!isRequired(activity) || activity.checkSelfPermission(androidPermission) == PackageManager.PERMISSION_GRANTED)) ||
                (androidPermission in permissionsWithObservedRationale && isRequiredAndDenied(activity) &&
                        !ActivityCompat.shouldShowRequestPermissionRationale(activity, androidPermission))

    private fun isRequiredAndDenied(activity: Activity): Boolean =
        isRequired(activity) && activity.checkSelfPermission(androidPermission) == PackageManager.PERMISSION_DENIED

    /**
     * Opens app notification settings for [Notifications] on API 26+, otherwise app details. The caller
     * handles launch failure, settles its request on failure or return, and then rechecks availability.
     *
     * @throws ActivityNotFoundException if Android finds no Activity for the selected settings destination.
     * @throws SecurityException if Android refuses the settings launch for security reasons.
     */
    @Throws(ActivityNotFoundException::class, SecurityException::class)
    public fun openSettings(activity: Activity) {
        activity.startActivity(
            if (this == Notifications && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
            } else {
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${activity.packageName}".toUri())
            },
        )
    }
}

/** Last-known request UI hint; check current availability before protected work. */
@Immutable
public enum class PermissionState {
    /** The last published check found availability. */
    Granted,

    /** Offer an explanation and request; Android decides whether to show another prompt. */
    Requestable,

    /** The last published check suggested settings. See [RuntimePermission.suggestsSettings]. */
    SettingsSuggested,

    /** This Android permission owns app request UI; the host may be showing its explanation, system dialog, or settings. */
    Requesting,
}

/**
 * Activity-root permission request capability, separate from screen-capture consent.
 *
 * [io.screenstream.core.compose.RuntimePermissionHost] provides this capability through
 * [io.screenstream.core.compose.LocalRuntimePermissions], keeping admitted requests across screen removal
 * and Activity recreation. Admission is not authorization; check [isGranted] before protected work and
 * decide whether the original action still applies.
 */
public interface RuntimePermissions {
    /**
     * Last-known UI hint, initialized on first observation and refreshed on Activity resume and around host
     * requests. [PermissionState.Requesting] remains until the request settles, even if [isGranted] already
     * reports availability. Entries sharing [RuntimePermission.androidPermission] share one flow.
     */
    @MainThread
    public fun state(permission: RuntimePermission): StateFlow<PermissionState>

    /** Current availability, as [RuntimePermission.isGranted]; can be true while request UI is still open. */
    public fun isGranted(permission: RuntimePermission): Boolean

    /**
     * Requests [permission] on Main. Returns false when the Activity is not resumed, or when the permission
     * is missing and another request, even for the same Android permission, occupies the slot. Returns true
     * when already granted, without UI, or when a new explanation is admitted. True is not authorization;
     * check [isGranted] before protected work. Rejected requests are not queued.
     */
    @MainThread
    public fun tryRequest(permission: RuntimePermission): Boolean
}
