package io.screenstream.mjpeg.ui.settings.access

import androidx.compose.runtime.Composable
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.AccessSettings
import io.screenstream.mjpeg.ui.settings.SettingSearchGroup
import io.screenstream.mjpeg.ui.settings.SettingSearchInfo
import io.screenstream.mjpeg.ui.settings.SettingSwitchItem

internal object HidePinWhenCaptureStartsSearch {
    val info: SettingSearchInfo = SettingSearchInfo(
        group = SettingSearchGroup.Access,
        titleRes = R.string.mjpeg_pref_access_hide_pin_on_start,
        summaryRes = R.string.mjpeg_pref_access_hide_pin_on_start_summary,
    )
}

@Composable
internal fun HidePinWhenCaptureStartsSettingItem(
    hidePinOnCaptureStart: Boolean,
    onAccessChange: (AccessSettings.() -> AccessSettings) -> Unit,
) {
    SettingSwitchItem(
        info = HidePinWhenCaptureStartsSearch.info,
        iconRes = R.drawable.mjpeg_icon_visibility_off,
        checked = hidePinOnCaptureStart,
        onToggle = { onAccessChange { copy(hidePinOnCaptureStart = !this.hidePinOnCaptureStart) } },
    )
}
