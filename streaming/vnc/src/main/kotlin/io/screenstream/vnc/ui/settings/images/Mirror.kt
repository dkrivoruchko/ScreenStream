package io.screenstream.vnc.ui.settings.images

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.screenstream.capture.Mirror
import io.screenstream.vnc.R
import io.screenstream.vnc.settings.ImageSettings
import io.screenstream.vnc.ui.settings.ChoiceSettingItem
import io.screenstream.vnc.ui.settings.Setting

@get:StringRes
internal val Mirror.labelRes: Int
    get() = when (this) {
        Mirror.None -> R.string.vnc_pref_image_mirror_none
        Mirror.Horizontal -> R.string.vnc_pref_image_mirror_horizontal
        Mirror.Vertical -> R.string.vnc_pref_image_mirror_vertical
    }

@Composable
internal fun MirrorSettingItem(
    mirror: Mirror,
    onImageChange: (ImageSettings.() -> ImageSettings) -> Unit,
) {
    ChoiceSettingItem(
        setting = Setting.MirrorImage,
        iconRes = R.drawable.vnc_icon_flip,
        selected = mirror,
        default = ImageSettings.DEFAULT_MIRROR,
        options = Mirror.entries,
        label = { stringResource(it.labelRes) },
        onSelect = { selected -> onImageChange { copy(mirror = selected) } },
    )
}
