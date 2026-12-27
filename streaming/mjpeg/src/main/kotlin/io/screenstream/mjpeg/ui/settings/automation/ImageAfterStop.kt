package io.screenstream.mjpeg.ui.settings.automation

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.StreamBehaviorSettings
import io.screenstream.mjpeg.ui.settings.ChoiceSettingItem
import io.screenstream.mjpeg.ui.settings.SettingSearchGroup
import io.screenstream.mjpeg.ui.settings.SettingSearchInfo

internal object ImageAfterStopSearch {
    val labelResIds: Map<StreamBehaviorSettings.PostStopImage, Int> = mapOf(
        StreamBehaviorSettings.PostStopImage.Placeholder to R.string.mjpeg_pref_automation_inactive_image_placeholder_option,
        StreamBehaviorSettings.PostStopImage.LastAvailableFrame to R.string.mjpeg_pref_automation_inactive_image_last_frame_option,
    )

    val info: SettingSearchInfo = SettingSearchInfo(
        group = SettingSearchGroup.Automation,
        titleRes = R.string.mjpeg_pref_automation_inactive_image,
        summaryRes = R.string.mjpeg_pref_automation_inactive_image_summary,
        extraTermResIds = labelResIds.values.toList(),
    )
}

@Composable
internal fun ImageAfterStopSettingItem(
    postStopImage: StreamBehaviorSettings.PostStopImage,
    onBehaviorChange: (StreamBehaviorSettings.() -> StreamBehaviorSettings) -> Unit,
) {
    ChoiceSettingItem(
        info = ImageAfterStopSearch.info,
        iconRes = R.drawable.mjpeg_icon_pause_presentation,
        selected = postStopImage,
        default = StreamBehaviorSettings.DEFAULT_POST_STOP_IMAGE,
        options = StreamBehaviorSettings.PostStopImage.entries,
        label = { stringResource(ImageAfterStopSearch.labelResIds.getValue(it)) },
        onSelect = { selected -> onBehaviorChange { copy(postStopImage = selected) } },
    )
}
