package io.screenstream.core.compose

import android.content.pm.PackageManager
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import io.screenstream.core.R
import io.screenstream.core.permission.PermissionState
import io.screenstream.core.permission.RuntimePermission
import io.screenstream.core.permission.RuntimePermissions
import io.screenstream.shared.logging.Logger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.koin.compose.koinInject
import org.koin.core.parameter.parametersOf

private enum class PermissionPhase { Explanation, SystemDialog, Settings }

/**
 * Provides [RuntimePermissions] through [LocalRuntimePermissions] and handles one request at a time.
 * Mount once at the Activity root, outside module screens, with the Activity's lifecycle and an
 * Activity Result registry that restores pending results.
 *
 * A fresh host offers to request notifications if they are unavailable. Restoring the active request
 * or idle state preserves the user's previous choice.
 *
 * [initialRationaleHistory] seeds saved history by Android permission name. Later argument changes do
 * not replace it. On resume with no active request, the host rechecks known permissions in the history
 * and removes their names when it confirms a runtime grant.
 *
 * After updating local history, the host calls the latest [onRationaleHistoryUpdate] with the Android
 * permission name and its membership in the history. The host reports `true` before a system request
 * or on a denial result if [RuntimePermission.shouldShowRationale] returns `true`. A confirmed runtime
 * grant sets membership to `false`. Updates may repeat. The host ignores synchronous exceptions from
 * the callback.
 *
 * @throws IllegalStateException if [LocalActivity] provides no activity.
 */
@Composable
public fun RuntimePermissionHost(
    initialRationaleHistory: Set<String>,
    onRationaleHistoryUpdate: (permissionName: String, inHistory: Boolean) -> Unit,
    content: @Composable () -> Unit,
) {
    val activity = checkNotNull(LocalActivity.current)
    val log: Logger = koinInject(parametersHolder = remember(activity) { parametersOf(activity) })
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val currentOnRationaleHistoryUpdate by rememberUpdatedState(onRationaleHistoryUpdate)
    var activePermission by rememberSaveable {
        mutableStateOf(if (RuntimePermission.Notifications.isGranted(activity)) null else RuntimePermission.Notifications)
    }
    var requestPhase by rememberSaveable { mutableStateOf(PermissionPhase.Explanation) }
    var rationaleHistory by key("permission-rationale-history") {
        rememberSaveable { mutableStateOf(initialRationaleHistory.toList()) }
    }
    val distinctPermissions = remember { RuntimePermission.entries.distinctBy(RuntimePermission::androidPermission) }
    val mutableStateFlows = remember(activity) { mutableMapOf<String, MutableStateFlow<PermissionState>>() }
    val stateFlows = remember(mutableStateFlows) { mutableMapOf<String, StateFlow<PermissionState>>() }

    fun readPermissionState(permission: RuntimePermission): PermissionState = when {
        activePermission?.androidPermission == permission.androidPermission -> PermissionState.Requesting
        permission.isGranted(activity) -> PermissionState.Granted
        permission.suggestsSettings(activity, rationaleHistory) -> PermissionState.SettingsSuggested
        else -> PermissionState.Requestable
    }

    fun refreshPermissionStates() {
        for (permission in distinctPermissions) {
            mutableStateFlows[permission.androidPermission]?.value = readPermissionState(permission)
        }
    }

    fun reportRationaleHistoryUpdate(permission: RuntimePermission, inHistory: Boolean) {
        try {
            currentOnRationaleHistoryUpdate(permission.androidPermission, inHistory)
        } catch (_: Exception) {
            // Local history is already up to date. Persistence belongs to the callback.
        }
    }

    fun clearRationaleHistoryOnRuntimeGrant(permission: RuntimePermission) {
        if (!permission.isRequired(activity) || activity.checkSelfPermission(permission.androidPermission) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        rationaleHistory = rationaleHistory - permission.androidPermission
        reportRationaleHistoryUpdate(permission, inHistory = false)
    }

    fun finishRequest() {
        activePermission = null
        refreshPermissionStates()
    }

    val runtimePermissions = remember(activity, lifecycle, stateFlows) {
        object : RuntimePermissions {
            override fun state(permission: RuntimePermission): StateFlow<PermissionState> = stateFlows.getOrPut(permission.androidPermission) {
                val stateFlow = MutableStateFlow(readPermissionState(permission))
                mutableStateFlows[permission.androidPermission] = stateFlow
                stateFlow.asStateFlow()
            }

            override fun isGranted(permission: RuntimePermission): Boolean = permission.isGranted(activity)

            override fun tryRequest(permission: RuntimePermission): Boolean {
                when {
                    !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) -> return false
                    permission.isGranted(activity) -> clearRationaleHistoryOnRuntimeGrant(permission)
                    activePermission != null -> return false
                    else -> {
                        activePermission = permission
                        requestPhase = PermissionPhase.Explanation
                    }
                }
                refreshPermissionStates()
                return true
            }
        }
    }

    fun recordRationaleRecommendation(permission: RuntimePermission) {
        if (!permission.shouldShowRationale(activity)) return
        if (permission.androidPermission !in rationaleHistory) {
            rationaleHistory += permission.androidPermission
        }
        reportRationaleHistoryUpdate(permission, inHistory = true)
    }

    // Register unconditionally so a recreated activity can receive a pending result.
    val permissionContract = remember { ActivityResultContracts.RequestMultiplePermissions() }
    val permissionLauncher = rememberLauncherForActivityResult(permissionContract) { grantResults ->
        val permission = activePermission ?: return@rememberLauncherForActivityResult
        if (requestPhase != PermissionPhase.SystemDialog) return@rememberLauncherForActivityResult
        when (grantResults[permission.androidPermission]) {
            true -> clearRationaleHistoryOnRuntimeGrant(permission)
            false -> recordRationaleRecommendation(permission)
            // An absent result ends the request without updating rationale history.
            null -> Unit
        }
        finishRequest()
    }

    fun confirmPermissionRequest(permission: RuntimePermission, opensSettings: Boolean) {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || activePermission != permission || requestPhase != PermissionPhase.Explanation) {
            return
        }
        clearRationaleHistoryOnRuntimeGrant(permission)
        if (permission.isGranted(activity)) {
            finishRequest()
            return
        }
        // Set the phase before launch so an inline permission result can settle this request.
        requestPhase = if (opensSettings) PermissionPhase.Settings else PermissionPhase.SystemDialog
        try {
            if (opensSettings) {
                permission.openSettings(activity)
            } else {
                recordRationaleRecommendation(permission)
                permissionLauncher.launch(arrayOf(permission.androidPermission))
            }
        } catch (failure: RuntimeException) {
            log.e("confirmPermissionRequest", "Could not open permission UI for $permission", failure)
            finishRequest()
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        val permission = activePermission
        if (permission == null) {
            for (knownPermission in distinctPermissions) {
                if (knownPermission.androidPermission in rationaleHistory) {
                    clearRationaleHistoryOnRuntimeGrant(knownPermission)
                }
            }
        }
        // Returning from settings ends the request. A system permission prompt still needs its result.
        if (permission != null && requestPhase != PermissionPhase.SystemDialog &&
            (requestPhase == PermissionPhase.Settings || permission.isGranted(activity))
        ) {
            clearRationaleHistoryOnRuntimeGrant(permission)
            finishRequest()
        } else refreshPermissionStates()
    }

    CompositionLocalProvider(LocalRuntimePermissions provides runtimePermissions) {
        content()

        val permission = activePermission
        if (permission != null && requestPhase == PermissionPhase.Explanation) {
            val opensSettings = permission.suggestsSettings(activity, rationaleHistory)
            val onDismiss = {
                if (activePermission == permission && requestPhase == PermissionPhase.Explanation) finishRequest()
            }

            val lifecycleState by lifecycle.currentStateAsState()
            PermissionExplanationDialog(
                permission = permission,
                opensSettings = opensSettings,
                canConfirm = lifecycleState.isAtLeast(Lifecycle.State.RESUMED),
                onConfirm = { confirmPermissionRequest(permission, opensSettings) },
                onDismiss = onDismiss,
            )
        }
    }
}

@Composable
internal fun PermissionExplanationDialog(
    permission: RuntimePermission,
    opensSettings: Boolean,
    canConfirm: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val titleResId = when (permission) {
        RuntimePermission.Notifications -> R.string.core_permission_notifications_title
        RuntimePermission.LocalNetwork -> if (opensSettings) R.string.core_permission_local_network_off_title else R.string.core_permission_local_network_title
        RuntimePermission.Microphone -> R.string.core_permission_microphone_title
        RuntimePermission.DeviceAudio -> R.string.core_permission_device_audio_title
        RuntimePermission.RecordAudio -> R.string.core_permission_audio_title
    }
    val messageResId = when (permission) {
        RuntimePermission.Notifications -> R.string.core_permission_notifications_message
        RuntimePermission.LocalNetwork -> if (opensSettings) R.string.core_permission_local_network_settings_message else R.string.core_permission_local_network_message
        RuntimePermission.Microphone -> if (opensSettings) R.string.core_permission_audio_settings_message else R.string.core_permission_microphone_message
        RuntimePermission.DeviceAudio -> if (opensSettings) R.string.core_permission_audio_settings_message else R.string.core_permission_device_audio_message
        RuntimePermission.RecordAudio -> if (opensSettings) R.string.core_permission_audio_settings_message else R.string.core_permission_audio_message
    }
    val iconResId = when (permission) {
        RuntimePermission.Notifications -> R.drawable.core_icon_notifications
        RuntimePermission.LocalNetwork -> R.drawable.core_icon_lan
        RuntimePermission.Microphone -> R.drawable.core_icon_mic
        RuntimePermission.DeviceAudio, RuntimePermission.RecordAudio -> R.drawable.core_icon_volume_up
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(titleResId)) },
        text = {
            key(permission, opensSettings) {
                Text(stringResource(messageResId), modifier = Modifier.verticalScroll(rememberScrollState()))
            }
        },
        icon = { Icon(painter = painterResource(iconResId), contentDescription = null) },
        confirmButton = {
            TextButton(
                enabled = canConfirm,
                onClick = onConfirm,
            ) {
                Text(stringResource(if (opensSettings) R.string.core_permission_open_settings else R.string.core_continue))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.core_permission_not_now)) }
        },
    )
}
