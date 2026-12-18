package io.screenstream.mjpeg.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.ui.PreviewPane
import io.screenstream.mjpeg.ui.settings.automation.StopWhenScreenTurnsOffSettingItem

@Preview(locale = "af", widthDp = 320, fontScale = 1.3f)
@Preview(locale = "am", widthDp = 320, fontScale = 1.3f)
@Preview(locale = "bn", widthDp = 320, fontScale = 1.3f)
@Preview(locale = "de", widthDp = 320, fontScale = 1.3f)
@Preview(locale = "es", widthDp = 320, fontScale = 1.3f)
@Preview(locale = "eu", widthDp = 320, fontScale = 1.3f)
@Preview(locale = "fr", widthDp = 320, fontScale = 1.3f)
@Preview(locale = "hi", widthDp = 320, fontScale = 1.3f)
@Preview(locale = "in", widthDp = 320, fontScale = 1.3f)
@Preview(locale = "it", widthDp = 320, fontScale = 1.3f)
@Preview(locale = "ja", widthDp = 320, fontScale = 1.3f)
@Preview(locale = "jv", widthDp = 320, fontScale = 1.3f)
@Preview(locale = "ka", widthDp = 320, fontScale = 1.3f)
@Preview(locale = "nl", widthDp = 320, fontScale = 1.3f)
@Preview(locale = "pl", widthDp = 320, fontScale = 1.3f)
@Preview(locale = "pt", widthDp = 320, fontScale = 1.3f)
@Preview(locale = "ru", widthDp = 320, fontScale = 1.3f)
@Preview(locale = "tr", widthDp = 320, fontScale = 1.3f)
@Preview(locale = "uk", widthDp = 320, fontScale = 1.3f)
@Preview(locale = "ur", widthDp = 320, fontScale = 1.3f)
@Preview(locale = "uz", widthDp = 320, fontScale = 1.3f)
@Preview(locale = "zh-rTW", widthDp = 320, fontScale = 1.3f)
@Preview(locale = "zh", widthDp = 320, fontScale = 1.3f)
@Preview(locale = "en", widthDp = 320, fontScale = 1.3f)
@Composable
private fun SleepLocalizationPreview() {
    PreviewPane {
        PreviewGroup(SettingSearchGroup.Automation, R.drawable.mjpeg_icon_automation) {
            StopWhenScreenTurnsOffSettingItem(stopOnScreenOff = false) {}
        }
    }
}
