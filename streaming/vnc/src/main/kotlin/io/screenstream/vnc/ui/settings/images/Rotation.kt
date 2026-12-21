package io.screenstream.vnc.ui.settings.images

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.screenstream.capture.Rotation
import io.screenstream.vnc.R
import io.screenstream.vnc.settings.ImageSettings
import io.screenstream.vnc.ui.settings.ChoiceSettingItem
import io.screenstream.vnc.ui.settings.Setting

@Composable
internal fun RotationSettingItem(
    rotation: Rotation,
    onImageChange: (ImageSettings.() -> ImageSettings) -> Unit,
) {
    ChoiceSettingItem(
        setting = Setting.Rotate,
        iconRes = R.drawable.vnc_icon_rotate_90_degrees_cw,
        selected = rotation,
        default = ImageSettings.DEFAULT_ROTATION,
        options = Rotation.entries,
        label = { stringResource(R.string.vnc_pref_image_rotation_option, it.degrees) },
        onSelect = { selected -> onImageChange { copy(rotation = selected) } },
    )
}
