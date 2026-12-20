package io.screenstream.mjpeg.ui.settings.automation

import androidx.compose.runtime.Composable
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.StreamBehaviorSettings
import io.screenstream.mjpeg.ui.settings.SettingSearchGroup
import io.screenstream.mjpeg.ui.settings.SettingSearchInfo
import io.screenstream.mjpeg.ui.settings.SettingSwitchItem

internal object NotifySlowViewersSearch {
    val info: SettingSearchInfo = SettingSearchInfo(
        group = SettingSearchGroup.Automation,
        titleRes = R.string.mjpeg_pref_automation_skipped_frames_warning,
        summaryRes = R.string.mjpeg_pref_automation_skipped_frames_warning_summary,
    )
}

@Composable
internal fun NotifySlowViewersSettingItem(
    notifySlowViewers: Boolean,
    onBehaviorChange: (StreamBehaviorSettings.() -> StreamBehaviorSettings) -> Unit,
) {
    SettingSwitchItem(
        info = NotifySlowViewersSearch.info,
        iconRes = R.drawable.mjpeg_icon_wifi_notification,
        checked = notifySlowViewers,
        onToggle = { onBehaviorChange { copy(notifySlowViewers = !this.notifySlowViewers) } },
    )
}
