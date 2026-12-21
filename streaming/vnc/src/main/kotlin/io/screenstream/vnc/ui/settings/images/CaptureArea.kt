package io.screenstream.vnc.ui.settings.images

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.screenstream.capture.SourceRegion
import io.screenstream.vnc.R
import io.screenstream.vnc.settings.ImageSettings
import io.screenstream.vnc.ui.settings.ChoiceSettingItem
import io.screenstream.vnc.ui.settings.Setting

@get:StringRes
internal val SourceRegion.labelRes: Int
    get() = when (this) {
        SourceRegion.Full -> R.string.vnc_pref_image_region_full
        SourceRegion.LeftHalf -> R.string.vnc_pref_image_region_left
        SourceRegion.RightHalf -> R.string.vnc_pref_image_region_right
    }

@Composable
internal fun CaptureAreaSettingItem(
    region: SourceRegion,
    onImageChange: (ImageSettings.() -> ImageSettings) -> Unit,
) {
    ChoiceSettingItem(
        setting = Setting.CaptureArea,
        iconRes = R.drawable.vnc_icon_select_all,
        selected = region,
        default = ImageSettings.DEFAULT_SOURCE_REGION,
        options = SourceRegion.entries,
        label = { stringResource(it.labelRes) },
        onSelect = { selected -> onImageChange { copy(sourceRegion = selected) } },
    )
}
