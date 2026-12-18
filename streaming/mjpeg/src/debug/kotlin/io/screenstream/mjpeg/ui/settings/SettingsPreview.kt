package io.screenstream.mjpeg.ui.settings

import android.content.res.Configuration
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.AccessSettings
import io.screenstream.mjpeg.settings.SecretValue
import io.screenstream.mjpeg.ui.MjpegPreviewTheme
import io.screenstream.mjpeg.ui.PreviewPane
import io.screenstream.mjpeg.ui.settings.access.HidePinWhenCaptureStartsSettingItem
import io.screenstream.mjpeg.ui.settings.access.LimitPinAttemptsSettingItem
import io.screenstream.mjpeg.ui.settings.access.PinProtectionSettingItem
import io.screenstream.mjpeg.ui.settings.access.PinSettingItem
import io.screenstream.mjpeg.ui.settings.connection.HttpPortSearch
import io.screenstream.mjpeg.ui.settings.connection.HttpPortSettingItem

@Preview(name = "Empty search · DE", widthDp = 320, locale = "de", fontScale = 1.3f)
@Composable
private fun SearchEmptyPreview() {
    PreviewPane {
        SearchSettingsField(rememberTextFieldState(), Modifier.padding(vertical = 4.dp))
        PreviewGroup(SettingSearchGroup.Image, R.drawable.mjpeg_icon_image, expanded = false) {}
    }
}

@Preview(name = "HTTP search result · RU", widthDp = 360, locale = "ru")
@Composable
private fun SearchHttpPreview() {
    PreviewPane {
        SearchSettingsField(rememberTextFieldState(initialText = "HTTP"), Modifier.padding(vertical = 4.dp))
        PreviewGroup(SettingSearchGroup.Connection, R.drawable.mjpeg_icon_settings_ethernet, searching = true) {
            HttpPortSettingItem(httpPort = 8080, canEditStreamSetup = true) {}
        }
    }
}

@Preview(name = "No search results · AR", widthDp = 280, fontScale = 2f, locale = "ar")
@Composable
private fun SearchNoResultsPreview() {
    PreviewPane {
        val query = rememberTextFieldState(initialText = "zzzz")
        SearchSettingsField(query, Modifier.padding(vertical = 4.dp))
        if (rememberMatchingSettings(query.text.toString())?.isEmpty() == true) {
            Text(stringResource(R.string.mjpeg_pref_search_no_results), Modifier.padding(16.dp))
        }
    }
}

@Preview(
    name = "Port field error · DE",
    widthDp = 320,
    locale = "de",
    fontScale = 1.3f,
    uiMode = Configuration.UI_MODE_NIGHT_YES or Configuration.UI_MODE_TYPE_NORMAL,
)
@Composable
private fun PortErrorPreview() {
    MjpegPreviewTheme {
        Box(Modifier.padding(16.dp)) {
            SettingNumberField(
                value = TextFieldValue("80"),
                onValueChange = {},
                label = stringResource(HttpPortSearch.fieldLabelRes),
                errorText = stringResource(R.string.mjpeg_pref_connection_http_port_error),
                inputLocale = LocalConfiguration.current.locales[0],
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Preview(name = "Default access · RU", widthDp = 360, locale = "ru")
@Composable
private fun AccessDefaultPreview() {
    AccessRows(AccessSettings(), canEditStreamSetup = true)
}

@Preview(
    name = "Locked setup · AR",
    widthDp = 320,
    locale = "ar",
    fontScale = 1.15f,
    uiMode = Configuration.UI_MODE_NIGHT_YES or Configuration.UI_MODE_TYPE_NORMAL,
)
@Preview(name = "Narrow locked access · AR 280 dp 200%", widthDp = 280, heightDp = 1450, locale = "ar", fontScale = 2f)
@Composable
private fun AccessLockedPreview() {
    val access = AccessSettings(
        pinEnabled = true,
        pinPolicy = AccessSettings.PinPolicy.Permanent,
        pin = SecretValue("012345"),
        blockMinutes = 60,
    )
    AccessRows(access, canEditStreamSetup = false)
}

@Composable
private fun AccessRows(access: AccessSettings, canEditStreamSetup: Boolean) {
    PreviewPane {
        PreviewGroup(SettingSearchGroup.Access, R.drawable.mjpeg_icon_access) {
            PinProtectionSettingItem(access.pinEnabled, access.pinPolicy, canEditStreamSetup) {}
            HorizontalDivider()
            PinSettingItem(access.pin, access.pinPolicy, canEditStreamSetup, hidePinOnCapture = false) {}
            HorizontalDivider()
            LimitPinAttemptsSettingItem(access.limitWrongPins, access.blockMinutes, canEditStreamSetup) {}
            HorizontalDivider()
            HidePinWhenCaptureStartsSettingItem(access.hidePinOnCaptureStart) {}
        }
    }
}

// Compose the actual rows directly because the settings groups also resolve the app's save dependencies.
@Composable
internal fun PreviewGroup(
    group: SettingSearchGroup,
    @DrawableRes iconRes: Int,
    expanded: Boolean = true,
    searching: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    SettingsGroupCard(
        expanded = expanded,
        onExpandedChange = {},
        searching = searching,
        group = group,
        iconRes = iconRes,
        modifier = Modifier.fillMaxWidth(),
        content = content,
    )
}
