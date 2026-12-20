package io.screenstream.mjpeg.ui.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import io.screenstream.capture.ColorMode
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.ui.PreviewPane
import io.screenstream.mjpeg.ui.settings.images.GrayscaleSearch
import io.screenstream.mjpeg.ui.settings.images.GrayscaleSettingItem

@Preview(name = "Arabic search · tashkeel", widthDp = 320, locale = "ar", fontScale = 1.3f)
@Composable
private fun ArabicSearchPreview() {
    PreviewPane {
        val query = rememberTextFieldState(initialText = "تدرج رَمَادِي")
        SearchSettingsField(query, Modifier.padding(vertical = 4.dp))
        if (rememberMatchingSettings(query.text.toString())?.contains(GrayscaleSearch.info) == true) {
            PreviewGroup(SettingSearchGroup.Image, R.drawable.mjpeg_icon_image, searching = true) {
                GrayscaleSettingItem(ColorMode.Grayscale) {}
            }
        }
    }
}
