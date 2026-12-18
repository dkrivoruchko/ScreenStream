package io.screenstream.mjpeg.ui.settings

import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.AccessSettings
import io.screenstream.mjpeg.settings.SecretValue
import io.screenstream.mjpeg.ui.PreviewPane
import io.screenstream.mjpeg.ui.settings.access.PinProtectionSettingItem
import io.screenstream.mjpeg.ui.settings.access.PinSettingItem

@Preview(name = "Access fragment · RU 280 200%", widthDp = 280, heightDp = 1800, locale = "ru", fontScale = 2f)
@Composable
private fun AccessLargeTextPreview() {
    val policy = AccessSettings.PinPolicy.NewOnModuleStart
    PreviewPane {
        PreviewGroup(SettingSearchGroup.Access, R.drawable.mjpeg_icon_access) {
            PinProtectionSettingItem(pinEnabled = true, pinPolicy = policy, canEditStreamSetup = true) {}
            HorizontalDivider()
            PinSettingItem(SecretValue("012345"), policy, canEditStreamSetup = true, hidePinOnCapture = false) {}
        }
    }
}
