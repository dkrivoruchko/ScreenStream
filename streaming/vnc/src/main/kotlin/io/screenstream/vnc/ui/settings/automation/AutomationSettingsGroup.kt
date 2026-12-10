package io.screenstream.vnc.ui.settings.automation

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import io.screenstream.vnc.R
import io.screenstream.vnc.settings.AutomationSettings
import io.screenstream.vnc.ui.settings.SettingSearchGroup
import io.screenstream.vnc.ui.settings.SettingSearchInfo
import io.screenstream.vnc.ui.settings.SettingsGroupCard

internal val automationSettingSearchEntries: List<SettingSearchInfo> = listOf(
    StopAfterAddressLossSearch.info,
    KeepScreenAwakeSearch.info,
    StopWhenScreenTurnsOffSearch.info,
)

@Composable
internal fun AutomationSettingsGroup(
    automationSettings: AutomationSettings,
    onAutomationChange: (AutomationSettings.() -> AutomationSettings) -> Unit,
    visibleSettings: Set<SettingSearchInfo>?,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
) {
    SettingsGroupCard(
        expanded = expanded,
        onExpandedChange = onExpandedChange,
        searching = visibleSettings != null,
        group = SettingSearchGroup.Automation,
        iconRes = R.drawable.vnc_icon_automation,
        modifier = Modifier.fillMaxWidth(),
    ) {
        automationSettingSearchEntries
            .filter { visibleSettings == null || it in visibleSettings }
            .forEachIndexed { index, searchInfo ->
                key(searchInfo) {
                    if (index > 0) HorizontalDivider()
                    when (searchInfo) {
                        StopAfterAddressLossSearch.info -> StopAfterAddressLossSettingItem(automationSettings.stopAfterNetworkLossSeconds, onAutomationChange)
                        KeepScreenAwakeSearch.info -> KeepScreenAwakeSettingItem(automationSettings.keepScreenAwake, onAutomationChange)
                        StopWhenScreenTurnsOffSearch.info -> StopWhenScreenTurnsOffSettingItem(automationSettings.stopOnScreenOff, onAutomationChange)
                        else -> Unit
                    }
                }
            }
    }
}
