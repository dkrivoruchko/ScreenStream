package io.screenstream.vnc.ui.settings.automation

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import io.screenstream.vnc.R
import io.screenstream.vnc.settings.AutomationSettings
import io.screenstream.vnc.ui.settings.SettingSearchGroup
import io.screenstream.vnc.ui.settings.SettingSearchInfo
import io.screenstream.vnc.ui.settings.SettingSwitch
import io.screenstream.vnc.ui.settings.SettingsItem

internal object StopWhenScreenTurnsOffSearch {
    val info: SettingSearchInfo = SettingSearchInfo(
        group = SettingSearchGroup.Automation,
        titleRes = R.string.vnc_pref_automation_stop_on_screen_off,
        summaryRes = R.string.vnc_pref_automation_stop_on_screen_off_summary,
    )
}

@Composable
internal fun StopWhenScreenTurnsOffSettingItem(
    stopOnScreenOff: Boolean,
    onAutomationChange: (AutomationSettings.() -> AutomationSettings) -> Unit,
) {
    SettingsItem(
        title = stringResource(StopWhenScreenTurnsOffSearch.info.titleRes),
        summary = stringResource(StopWhenScreenTurnsOffSearch.info.summaryRes),
        iconRes = R.drawable.vnc_icon_screen_lock_portrait,
        onClick = { onAutomationChange { copy(stopOnScreenOff = !this.stopOnScreenOff) } },
        modifier = Modifier.semantics {
            role = Role.Switch
            toggleableState = if (stopOnScreenOff) ToggleableState.On else ToggleableState.Off
        },
        trailingContent = {
            SettingSwitch(
                checked = stopOnScreenOff,
                compact = true,
            )
        },
    )
}
