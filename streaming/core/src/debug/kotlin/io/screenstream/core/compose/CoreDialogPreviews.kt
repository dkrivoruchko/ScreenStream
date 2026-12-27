package io.screenstream.core.compose

import android.content.res.Configuration
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import io.screenstream.core.permission.RuntimePermission

private const val DARK_MODE = Configuration.UI_MODE_NIGHT_YES or Configuration.UI_MODE_TYPE_NORMAL

@Preview(name = "Screen capture", widthDp = 360, heightDp = 800)
@Preview(name = "Screen capture dark", widthDp = 360, heightDp = 800, uiMode = DARK_MODE)
@Composable
private fun ScreenCaptureEducationPreview() {
    DialogPreviewTheme {
        ScreenCaptureEducationDialog(onContinue = {}, onDismiss = {})
    }
}

@Preview(name = "Notifications", widthDp = 360, heightDp = 800)
@Composable
private fun NotificationsPreview() {
    PermissionPreview(RuntimePermission.Notifications)
}

@Preview(name = "Local network", widthDp = 360, heightDp = 800)
@Composable
private fun LocalNetworkPreview() {
    PermissionPreview(RuntimePermission.LocalNetwork)
}

@Preview(name = "Microphone", widthDp = 360, heightDp = 800)
@Composable
private fun MicrophonePreview() {
    PermissionPreview(RuntimePermission.Microphone)
}

@Preview(name = "Device audio", widthDp = 360, heightDp = 800)
@Preview(name = "Device audio AR", widthDp = 360, heightDp = 800, locale = "ar")
@Composable
private fun DeviceAudioPreview() {
    PermissionPreview(RuntimePermission.DeviceAudio)
}

@Preview(name = "Microphone and device audio", widthDp = 360, heightDp = 800)
@Composable
private fun RecordAudioPreview() {
    PermissionPreview(RuntimePermission.RecordAudio)
}

@Preview(name = "Notification settings RU", widthDp = 360, heightDp = 800, locale = "ru")
@Composable
private fun NotificationSettingsPreview() {
    PermissionPreview(RuntimePermission.Notifications, opensSettings = true)
}

@Preview(name = "Local network settings DE", widthDp = 360, heightDp = 800, locale = "de")
@Composable
private fun LocalNetworkSettingsPreview() {
    PermissionPreview(RuntimePermission.LocalNetwork, opensSettings = true)
}

@Preview(name = "Audio settings dark", widthDp = 360, heightDp = 800, uiMode = DARK_MODE)
@Composable
private fun AudioSettingsPreview() {
    PermissionPreview(RuntimePermission.RecordAudio, opensSettings = true)
}

@Preview(name = "Notifications before resume", widthDp = 360, heightDp = 800)
@Composable
private fun NotificationsBeforeResumePreview() {
    PermissionPreview(RuntimePermission.Notifications, canConfirm = false)
}

@Preview(name = "Local network DE 130%", widthDp = 360, heightDp = 800, locale = "de", fontScale = 1.3f)
@Composable
private fun Text130LocalNetworkPreview() {
    PermissionPreview(RuntimePermission.LocalNetwork)
}

@Composable
private fun PermissionPreview(permission: RuntimePermission, opensSettings: Boolean = false, canConfirm: Boolean = true) {
    DialogPreviewTheme {
        PermissionExplanationDialog(permission, opensSettings, canConfirm, onConfirm = {}, onDismiss = {})
    }
}

@Composable
private fun DialogPreviewTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background, content = content)
    }
}
