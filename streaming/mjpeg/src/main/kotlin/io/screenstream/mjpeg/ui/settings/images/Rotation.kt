package io.screenstream.mjpeg.ui.settings.images

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.ImageSettings
import io.screenstream.mjpeg.ui.settings.ChoiceSettingItem
import io.screenstream.mjpeg.ui.settings.SettingSearchGroup
import io.screenstream.mjpeg.ui.settings.SettingSearchInfo
import io.screenstream.capture.Rotation as CaptureRotation

internal object RotationSearch {
    val info: SettingSearchInfo = SettingSearchInfo(
        group = SettingSearchGroup.Image,
        titleRes = R.string.mjpeg_pref_image_rotation,
        summaryRes = R.string.mjpeg_pref_image_rotation_summary,
        extraTermResIds = listOf(R.string.mjpeg_pref_image_rotation_search_terms),
    )
}

@Composable
internal fun RotationSettingItem(
    rotation: CaptureRotation,
    onImageChange: (ImageSettings.() -> ImageSettings) -> Unit,
) {
    ChoiceSettingItem(
        info = RotationSearch.info,
        iconRes = R.drawable.mjpeg_icon_rotate_90_degrees_cw,
        selected = rotation,
        default = ImageSettings.DEFAULT_ROTATION,
        options = CaptureRotation.entries,
        label = { stringResource(R.string.mjpeg_pref_image_rotation_option, it.degrees) },
        onSelect = { selected -> onImageChange { copy(rotation = selected) } },
    )
}
