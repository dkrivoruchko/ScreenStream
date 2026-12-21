package io.screenstream.mjpeg.ui.settings.images

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.screenstream.capture.SourceRegion
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.ImageSettings
import io.screenstream.mjpeg.ui.settings.ChoiceSettingItem
import io.screenstream.mjpeg.ui.settings.SettingSearchGroup
import io.screenstream.mjpeg.ui.settings.SettingSearchInfo

internal object CaptureAreaSearch {
    val labelResIds: Map<SourceRegion, Int> = mapOf(
        SourceRegion.Full to R.string.mjpeg_pref_image_region_full,
        SourceRegion.LeftHalf to R.string.mjpeg_pref_image_region_left,
        SourceRegion.RightHalf to R.string.mjpeg_pref_image_region_right,
    )

    val info: SettingSearchInfo = SettingSearchInfo(
        group = SettingSearchGroup.Image,
        titleRes = R.string.mjpeg_pref_image_region,
        summaryRes = R.string.mjpeg_pref_image_region_summary,
        extraTermResIds = labelResIds.values.toList(),
    )
}

@Composable
internal fun CaptureAreaSettingItem(
    region: SourceRegion,
    onImageChange: (ImageSettings.() -> ImageSettings) -> Unit,
) {
    ChoiceSettingItem(
        info = CaptureAreaSearch.info,
        iconRes = R.drawable.mjpeg_icon_select_all,
        selected = region,
        default = ImageSettings.DEFAULT_SOURCE_REGION,
        options = SourceRegion.entries,
        label = { stringResource(CaptureAreaSearch.labelResIds.getValue(it)) },
        onSelect = { selected -> onImageChange { copy(sourceRegion = selected) } },
    )
}
