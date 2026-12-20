package io.screenstream.mjpeg.ui.settings.automation

import androidx.compose.runtime.Composable
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.StreamBehaviorSettings
import io.screenstream.mjpeg.ui.settings.SettingSearchGroup
import io.screenstream.mjpeg.ui.settings.SettingSearchInfo
import io.screenstream.mjpeg.ui.settings.SettingSwitchItem

internal object KeepScreenAwakeSearch {
    val info: SettingSearchInfo = SettingSearchInfo(
        group = SettingSearchGroup.Automation,
        titleRes = R.string.mjpeg_pref_automation_keep_awake,
        summaryRes = R.string.mjpeg_pref_automation_keep_awake_summary,
    )
}

@Composable
internal fun KeepScreenAwakeSettingItem(
    keepScreenAwake: Boolean,
    onBehaviorChange: (StreamBehaviorSettings.() -> StreamBehaviorSettings) -> Unit,
) {
    SettingSwitchItem(
        info = KeepScreenAwakeSearch.info,
        iconRes = R.drawable.mjpeg_icon_bedtime_off,
        checked = keepScreenAwake,
        onToggle = { onBehaviorChange { copy(keepScreenAwake = !this.keepScreenAwake) } },
    )
}
