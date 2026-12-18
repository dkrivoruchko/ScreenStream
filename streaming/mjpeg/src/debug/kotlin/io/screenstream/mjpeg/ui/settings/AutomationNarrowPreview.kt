package io.screenstream.mjpeg.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.ui.PreviewPane
import io.screenstream.mjpeg.ui.settings.automation.StopAfterAddressLossSettingItem

@Preview(name = "Address loss · DE", widthDp = 280, heightDp = 1800, fontScale = 2f, locale = "de")
@Preview(name = "Address loss · AR", widthDp = 280, fontScale = 2f, locale = "ar")
@Composable
private fun AutomationNarrowPreview() {
    PreviewPane {
        PreviewGroup(SettingSearchGroup.Automation, R.drawable.mjpeg_icon_automation) {
            StopAfterAddressLossSettingItem(1800) {}
        }
    }
}
