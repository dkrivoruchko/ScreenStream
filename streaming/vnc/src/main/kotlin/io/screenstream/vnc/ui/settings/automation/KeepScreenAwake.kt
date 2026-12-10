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

internal object KeepScreenAwakeSearch {
    val info: SettingSearchInfo = SettingSearchInfo(
        group = SettingSearchGroup.Automation,
        titleRes = R.string.vnc_pref_automation_keep_awake,
        summaryRes = R.string.vnc_pref_automation_keep_awake_summary,
    )
}

@Composable
internal fun KeepScreenAwakeSettingItem(
    keepScreenAwake: Boolean,
    onAutomationChange: (AutomationSettings.() -> AutomationSettings) -> Unit,
) {
    SettingsItem(
        title = stringResource(KeepScreenAwakeSearch.info.titleRes),
        summary = stringResource(KeepScreenAwakeSearch.info.summaryRes),
        iconRes = R.drawable.vnc_icon_bedtime_off,
        onClick = { onAutomationChange { copy(keepScreenAwake = !this.keepScreenAwake) } },
        modifier = Modifier.semantics {
            role = Role.Switch
            toggleableState = if (keepScreenAwake) ToggleableState.On else ToggleableState.Off
        },
        trailingContent = {
            SettingSwitch(
                checked = keepScreenAwake,
                compact = true,
            )
        },
    )
}
