package io.screenstream.vnc.ui.settings.images

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import io.screenstream.vnc.R
import io.screenstream.vnc.settings.ImageSettings
import io.screenstream.vnc.ui.settings.SettingSearchGroup
import io.screenstream.vnc.ui.settings.SettingSearchInfo
import io.screenstream.vnc.ui.settings.SettingsGroupCard

internal val imageSettingSearchEntries: List<SettingSearchInfo> = listOf(
    CaptureAreaSearch.info,
    CropSearch.info,
    SizeSearch.info,
    RotationSearch.info,
    MirrorSearch.info,
    GrayscaleSearch.info,
    FrameRateSearch.info,
)

@Composable
internal fun ImageSettingsGroup(
    imageSettings: ImageSettings,
    onImageChange: (ImageSettings.() -> ImageSettings) -> Unit,
    visibleSettings: Set<SettingSearchInfo>?,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
) {
    SettingsGroupCard(
        expanded = expanded,
        onExpandedChange = onExpandedChange,
        searching = visibleSettings != null,
        group = SettingSearchGroup.Image,
        iconRes = R.drawable.vnc_icon_image,
        modifier = Modifier.fillMaxWidth(),
    ) {
        imageSettingSearchEntries
            .filter { visibleSettings == null || it in visibleSettings }
            .forEachIndexed { index, searchInfo ->
                key(searchInfo) {
                    if (index > 0) HorizontalDivider()
                    when (searchInfo) {
                        CaptureAreaSearch.info -> CaptureAreaSettingItem(imageSettings.sourceRegion, onImageChange)
                        CropSearch.info -> CropSettingItem(imageSettings.cropEnabled, imageSettings.cropInsets, onImageChange)
                        SizeSearch.info -> SizeSettingItem(imageSettings, onImageChange)
                        RotationSearch.info -> RotationSettingItem(imageSettings.rotation, onImageChange)
                        MirrorSearch.info -> MirrorSettingItem(imageSettings.mirror, onImageChange)
                        GrayscaleSearch.info -> GrayscaleSettingItem(imageSettings.colorMode, onImageChange)
                        FrameRateSearch.info -> FrameRateSettingItem(imageSettings.frameRate, onImageChange)
                        else -> Unit
                    }
                }
            }
    }
}
