package io.screenstream.mjpeg.ui.settings.images

import androidx.compose.runtime.Composable
import io.screenstream.capture.ColorMode
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.ImageSettings
import io.screenstream.mjpeg.ui.settings.SettingSearchGroup
import io.screenstream.mjpeg.ui.settings.SettingSearchInfo
import io.screenstream.mjpeg.ui.settings.SettingSwitchItem

internal object GrayscaleSearch {
    val info: SettingSearchInfo = SettingSearchInfo(
        group = SettingSearchGroup.Image,
        titleRes = R.string.mjpeg_pref_image_grayscale,
        summaryRes = R.string.mjpeg_pref_image_grayscale_summary,
    )
}

@Composable
internal fun GrayscaleSettingItem(colorMode: ColorMode, onImageChange: (ImageSettings.() -> ImageSettings) -> Unit) {
    SettingSwitchItem(
        info = GrayscaleSearch.info,
        iconRes = R.drawable.mjpeg_icon_filter_b_and_w,
        checked = colorMode == ColorMode.Grayscale,
        onToggle = { onImageChange { copy(colorMode = if (this.colorMode == ColorMode.Grayscale) ColorMode.Color else ColorMode.Grayscale) } },
    )
}
