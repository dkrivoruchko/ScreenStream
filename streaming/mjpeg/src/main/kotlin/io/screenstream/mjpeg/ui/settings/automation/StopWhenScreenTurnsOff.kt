package io.screenstream.mjpeg.ui.settings.automation

import androidx.compose.runtime.Composable
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.StreamBehaviorSettings
import io.screenstream.mjpeg.ui.settings.SettingSearchGroup
import io.screenstream.mjpeg.ui.settings.SettingSearchInfo
import io.screenstream.mjpeg.ui.settings.SettingSwitchItem

internal object StopWhenScreenTurnsOffSearch {
    val info: SettingSearchInfo = SettingSearchInfo(
        group = SettingSearchGroup.Automation,
        titleRes = R.string.mjpeg_pref_automation_stop_on_screen_off,
        summaryRes = R.string.mjpeg_pref_automation_stop_on_screen_off_summary,
    )
}

@Composable
internal fun StopWhenScreenTurnsOffSettingItem(
    stopOnScreenOff: Boolean,
    onBehaviorChange: (StreamBehaviorSettings.() -> StreamBehaviorSettings) -> Unit,
) {
    SettingSwitchItem(
        info = StopWhenScreenTurnsOffSearch.info,
        iconRes = R.drawable.mjpeg_icon_screen_lock_portrait,
        checked = stopOnScreenOff,
        onToggle = { onBehaviorChange { copy(stopOnScreenOff = !this.stopOnScreenOff) } },
    )
}
