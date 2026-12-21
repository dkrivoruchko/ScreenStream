package io.screenstream.mjpeg.ui.settings.access

import androidx.compose.runtime.Composable
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.AccessSettings
import io.screenstream.mjpeg.ui.settings.SettingSearchGroup
import io.screenstream.mjpeg.ui.settings.SettingSearchInfo
import io.screenstream.mjpeg.ui.settings.SettingSwitchItem

internal object PinProtectionSearch {
    val info: SettingSearchInfo = SettingSearchInfo(
        group = SettingSearchGroup.Access,
        titleRes = R.string.mjpeg_pref_access_protection,
        summaryRes = R.string.mjpeg_pref_access_protection_summary,
    )
}

@Composable
internal fun PinProtectionSettingItem(
    pinEnabled: Boolean,
    canEditStreamSetup: Boolean,
    onAccessChange: (AccessSettings.() -> AccessSettings) -> Unit,
) {
    SettingSwitchItem(
        info = PinProtectionSearch.info,
        iconRes = R.drawable.mjpeg_icon_pin,
        checked = pinEnabled,
        enabled = canEditStreamSetup,
        onToggle = { onAccessChange { copy(pinEnabled = !this.pinEnabled) } },
    )
}
