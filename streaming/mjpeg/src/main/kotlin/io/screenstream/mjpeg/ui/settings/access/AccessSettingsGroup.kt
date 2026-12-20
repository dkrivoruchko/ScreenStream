package io.screenstream.mjpeg.ui.settings.access

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberUpdatedState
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
internal fun AccessSettingsGroup(
    accessSettings: AccessSettings,
    mjpegSettings: MjpegSettings,
    editPolicy: MjpegSettings.EditPolicy,
    hidePinOnCapture: Boolean,
    visibleSettings: Set<SettingSearchInfo>?,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
) {
    val currentEditPolicy by rememberUpdatedState(editPolicy)
    val save = rememberMjpegSettingsSave(
        settings = mjpegSettings,
        logTag = "Access.save",
        logMessage = "Could not save access settings",
        errorMessageRes = R.string.mjpeg_pref_access_save_error,
    )

    fun updateAccess(transform: AccessSettings.() -> AccessSettings) = save {
        val proposed = copy(access = access.transform())
        currentEditPolicy.resolveUiEdit(this, proposed)
    }

    SettingsGroupCard(
        expanded = expanded,
        onExpandedChange = onExpandedChange,
        searching = visibleSettings != null,
        group = SettingSearchGroup.Access,
        iconRes = R.drawable.mjpeg_icon_access,
        modifier = Modifier.fillMaxWidth(),
    ) {
        accessSettingSearchEntries
            .filter { visibleSettings == null || it in visibleSettings }
            .forEachIndexed { index, searchInfo ->
                key(searchInfo) {
                    if (index > 0) HorizontalDivider()
                    when (searchInfo) {
                        PinProtectionSearch.info -> PinProtectionSettingItem(
                            accessSettings.pinEnabled,
                            accessSettings.pinPolicy,
                            editPolicy.canEditStreamSetup,
                            ::updateAccess,
                        )

                        PinSearch.info -> PinSettingItem(
                            accessSettings.pin,
                            accessSettings.pinPolicy,
                            canEditStreamSetup = editPolicy.canEditStreamSetup,
                            hidePinOnCapture = hidePinOnCapture,
                            onAccessChange = ::updateAccess,
                        )

                        LimitPinAttemptsSearch.info -> LimitPinAttemptsSettingItem(
                            accessSettings.limitWrongPins,
                            accessSettings.blockMinutes,
                            editPolicy.canEditStreamSetup,
                            ::updateAccess,
                        )

                        HidePinWhenCaptureStartsSearch.info -> HidePinWhenCaptureStartsSettingItem(
                            accessSettings.hidePinOnCaptureStart,
                            ::updateAccess,
                        )

                        else -> Unit
                    }
                }
            }
    }
}
