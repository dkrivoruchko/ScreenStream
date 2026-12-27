package io.screenstream.mjpeg.ui.settings.access

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.AccessSettings
import io.screenstream.mjpeg.settings.MjpegSettings
import io.screenstream.mjpeg.ui.settings.SettingSearchGroup
import io.screenstream.mjpeg.ui.settings.SettingSearchInfo
import io.screenstream.mjpeg.ui.settings.SettingsGroupCard
import io.screenstream.mjpeg.ui.settings.rememberMjpegSettingsSave

internal val accessSettingSearchEntries: List<SettingSearchInfo> = listOf(
    PinProtectionSearch.info,
    PinSearch.info,
    LimitPinAttemptsSearch.info,
    HidePinWhenCaptureStartsSearch.info,
)

@Composable
private fun rememberAccessSave(
    mjpegSettings: MjpegSettings,
    editPolicy: MjpegSettings.EditPolicy,
    onSavingChange: (Boolean) -> Unit = {},
): (AccessSettings.() -> AccessSettings) -> Unit {
    val save = rememberMjpegSettingsSave(
        settings = mjpegSettings,
        logTag = "Access.save",
        logMessage = "Could not save access settings",
        errorMessageRes = R.string.mjpeg_pref_access_save_error,
        editPolicy = editPolicy,
        onSavingChange = onSavingChange,
    )
    return { transform -> save { copy(access = access.transform()) } }
}

@Composable
internal fun AccessSettingsGroup(
    accessSettings: AccessSettings,
    mjpegSettings: MjpegSettings,
    editPolicy: MjpegSettings.EditPolicy,
    hidePinOnCapture: Boolean,
    visibleSettings: Set<SettingSearchInfo>?,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onAccessSavingChange: (Boolean) -> Unit,
) {
    val updatePin = rememberAccessSave(mjpegSettings, editPolicy, onAccessSavingChange)
    val updateAccess = rememberAccessSave(mjpegSettings, editPolicy)

    SettingsGroupCard(
        expanded = expanded,
        onExpandedChange = onExpandedChange,
        entries = accessSettingSearchEntries,
        visibleSettings = visibleSettings,
        group = SettingSearchGroup.Access,
        iconRes = R.drawable.mjpeg_icon_access,
        modifier = Modifier.fillMaxWidth(),
    ) { searchInfo ->
        when (searchInfo) {
            PinProtectionSearch.info -> PinProtectionSettingItem(
                accessSettings.pinEnabled,
                editPolicy.canEditStreamSetup,
                updatePin,
            )

            PinSearch.info -> PinSettingItem(
                accessSettings.pin,
                accessSettings.pinPolicy,
                pinEnabled = accessSettings.pinEnabled,
                canEditStreamSetup = editPolicy.canEditStreamSetup,
                hidePinOnCapture = hidePinOnCapture,
                onAccessChange = updatePin,
            )

            LimitPinAttemptsSearch.info -> LimitPinAttemptsSettingItem(
                accessSettings.limitWrongPins,
                accessSettings.blockMinutes,
                editPolicy.canEditStreamSetup,
                updateAccess,
            )

            HidePinWhenCaptureStartsSearch.info -> HidePinWhenCaptureStartsSettingItem(
                accessSettings.hidePinOnCaptureStart,
                updateAccess,
            )

            else -> Unit
        }
    }
}
