package io.screenstream.mjpeg.ui.settings

import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import io.screenstream.capture.FrameRate
import io.screenstream.capture.jpeg.JpegBackendMode
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.ui.PreviewPane
import io.screenstream.mjpeg.ui.settings.images.FrameRateSettingItem
import io.screenstream.mjpeg.ui.settings.images.JpegBackendSettingItem

@Preview(widthDp = 280, heightDp = 2300, locale = "ru", fontScale = 2f)
@Composable
private fun EncodingLargePreview() {
    PreviewPane {
        PreviewGroup(SettingSearchGroup.Image, R.drawable.mjpeg_icon_image) {
            FrameRateSettingItem(FrameRate.MaxFps(120)) {}
            HorizontalDivider()
            JpegBackendSettingItem(JpegBackendMode.FrameworkOnly, canEditStreamSetup = true) {}
        }
    }
}
