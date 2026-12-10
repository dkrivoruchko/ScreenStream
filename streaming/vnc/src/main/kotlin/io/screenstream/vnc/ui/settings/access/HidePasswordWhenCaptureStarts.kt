package io.screenstream.vnc.ui.settings.access

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import io.screenstream.vnc.R
import io.screenstream.vnc.ui.settings.SettingSearchGroup
import io.screenstream.vnc.ui.settings.SettingSearchInfo
import io.screenstream.vnc.ui.settings.SettingSwitch
import io.screenstream.vnc.ui.settings.SettingsItem

internal object HidePasswordWhenCaptureStartsSearch {
    val info: SettingSearchInfo = SettingSearchInfo(
        group = SettingSearchGroup.Access,
        titleRes = R.string.vnc_pref_access_hide_password_on_start,
        summaryRes = R.string.vnc_pref_access_hide_password_on_start_summary,
    )
}

@Composable
internal fun HidePasswordWhenCaptureStartsSettingItem(
    hidePasswordOnCaptureStart: Boolean,
    onToggle: () -> Unit,
) {
    SettingsItem(
        title = stringResource(HidePasswordWhenCaptureStartsSearch.info.titleRes),
        summary = stringResource(HidePasswordWhenCaptureStartsSearch.info.summaryRes),
        iconRes = R.drawable.vnc_icon_password,
        onClick = onToggle,
        modifier = Modifier.semantics {
            role = Role.Switch
            toggleableState = if (hidePasswordOnCaptureStart) ToggleableState.On else ToggleableState.Off
        },
        trailingContent = {
            SettingSwitch(
                checked = hidePasswordOnCaptureStart,
                compact = true,
            )
        },
    )
}
