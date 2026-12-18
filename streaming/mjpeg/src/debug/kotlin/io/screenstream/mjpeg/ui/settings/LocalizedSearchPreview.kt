package io.screenstream.mjpeg.ui.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.ImageSettings
import io.screenstream.mjpeg.ui.PreviewPane
import io.screenstream.mjpeg.ui.settings.images.FrameRateSearch
import io.screenstream.mjpeg.ui.settings.images.FrameRateSettingItem

@Preview(name = "Frame rate search · FR", widthDp = 360, locale = "fr")
@Composable
private fun LocalizedSearchPreview() {
    PreviewPane {
        val query = rememberTextFieldState(initialText = "fre\u0301quence d'images")
        SearchSettingsField(query, Modifier.padding(vertical = 4.dp))
        if (rememberMatchingSettings(query.text.toString())?.contains(FrameRateSearch.info) == true) {
            PreviewGroup(SettingSearchGroup.Image, R.drawable.mjpeg_icon_image, searching = true) {
                FrameRateSettingItem(ImageSettings.DEFAULT_FRAME_RATE) {}
            }
        }
    }
}
