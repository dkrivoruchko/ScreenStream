package io.screenstream.mjpeg.ui.settings

import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import io.screenstream.capture.Mirror
import io.screenstream.capture.OutputSize
import io.screenstream.capture.SourceRegion
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.ImageSettings
import io.screenstream.mjpeg.ui.PreviewPane
import io.screenstream.mjpeg.ui.settings.images.CaptureAreaSettingItem
import io.screenstream.mjpeg.ui.settings.images.MirrorSettingItem
import io.screenstream.mjpeg.ui.settings.images.SizeSettingItem

@Preview(widthDp = 280, heightDp = 1200, locale = "ar", fontScale = 2f)
@Preview(locale = "ur", widthDp = 360, fontScale = 1f)
@Preview(locale = "ur", widthDp = 280, heightDp = 1200, fontScale = 2f)
@Composable
private fun GeometryRtlPreview() {
    PreviewPane {
        PreviewGroup(SettingSearchGroup.Image, R.drawable.mjpeg_icon_image) {
            CaptureAreaSettingItem(SourceRegion.RightHalf) {}
            HorizontalDivider()
            SizeSettingItem(
                ImageSettings(
                    outputSelection = ImageSettings.OutputSelection.TargetSize,
                    targetSize = OutputSize.TargetSize(1920, 1080),
                ),
            ) {}
            HorizontalDivider()
            MirrorSettingItem(Mirror.Vertical) {}
        }
    }
}
