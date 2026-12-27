package io.screenstream.mjpeg.ui.settings.images

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.ImageSettings
import io.screenstream.mjpeg.ui.settings.ChoiceSettingItem
import io.screenstream.mjpeg.ui.settings.SettingSearchGroup
import io.screenstream.mjpeg.ui.settings.SettingSearchInfo
import io.screenstream.capture.Mirror as CaptureMirror

internal object MirrorSearch {
    val labelResIds: Map<CaptureMirror, Int> = mapOf(
        CaptureMirror.None to R.string.mjpeg_pref_image_mirror_none,
        CaptureMirror.Horizontal to R.string.mjpeg_pref_image_mirror_horizontal,
        CaptureMirror.Vertical to R.string.mjpeg_pref_image_mirror_vertical,
    )

    val info: SettingSearchInfo = SettingSearchInfo(
        group = SettingSearchGroup.Image,
        titleRes = R.string.mjpeg_pref_image_mirror,
        summaryRes = R.string.mjpeg_pref_image_mirror_summary,
        extraTermResIds = labelResIds.values.toList(),
    )
}

@Composable
internal fun MirrorSettingItem(
    mirror: CaptureMirror,
    onImageChange: (ImageSettings.() -> ImageSettings) -> Unit,
) {
    ChoiceSettingItem(
        info = MirrorSearch.info,
        iconRes = R.drawable.mjpeg_icon_flip,
        selected = mirror,
        default = ImageSettings.DEFAULT_MIRROR,
        options = CaptureMirror.entries,
        label = { stringResource(MirrorSearch.labelResIds.getValue(it)) },
        onSelect = { selected -> onImageChange { copy(mirror = selected) } },
    )
}
