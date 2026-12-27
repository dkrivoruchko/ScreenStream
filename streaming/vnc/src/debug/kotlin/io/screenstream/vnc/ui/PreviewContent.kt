package io.screenstream.vnc.ui

import android.content.res.Configuration.UI_MODE_NIGHT_NO
import android.content.res.Configuration.UI_MODE_NIGHT_YES
import android.text.TextUtils
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.screenstream.core.module.StreamingModule.Ui.ModalHost
import io.screenstream.vnc.R
import io.screenstream.vnc.access.CertificateDetails
import io.screenstream.vnc.settings.AccessProfile
import io.screenstream.vnc.settings.AccessSettings
import io.screenstream.vnc.settings.PasswordSettings
import io.screenstream.vnc.settings.SecretValue
import io.screenstream.vnc.settings.VncSettings

@Preview(name = "360dp · 100% · English LTR · Light", widthDp = 360, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "360dp · 100% · English LTR · Dark", widthDp = 360, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "360dp · 100% · Urdu RTL · Light", widthDp = 360, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "360dp · 100% · Urdu RTL · Dark", widthDp = 360, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
internal annotation class VncPreviews

@Preview(name = "320dp · 130% · English LTR · Light", widthDp = 320, fontScale = 1.3f, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "320dp · 130% · English LTR · Dark", widthDp = 320, fontScale = 1.3f, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "320dp · 130% · Urdu RTL · Light", widthDp = 320, fontScale = 1.3f, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "320dp · 130% · Urdu RTL · Dark", widthDp = 320, fontScale = 1.3f, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
internal annotation class VncCompactPreviews

@Preview(name = "360dp · 200% · English LTR · Light", widthDp = 360, fontScale = 2f, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "360dp · 200% · English LTR · Dark", widthDp = 360, fontScale = 2f, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "360dp · 200% · Urdu RTL · Light", widthDp = 360, fontScale = 2f, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "360dp · 200% · Urdu RTL · Dark", widthDp = 360, fontScale = 2f, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
internal annotation class VncLargeTextPreviews

@Preview(name = "360dp · 200% · English LTR · Light", widthDp = 360, heightDp = 1440, fontScale = 2f, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "360dp · 200% · English LTR · Dark", widthDp = 360, heightDp = 1440, fontScale = 2f, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "360dp · 200% · Urdu RTL · Light", widthDp = 360, heightDp = 1440, fontScale = 2f, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "360dp · 200% · Urdu RTL · Dark", widthDp = 360, heightDp = 1440, fontScale = 2f, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
internal annotation class VncLargeTextPanePreviews

@Preview(name = "360dp · 100% · English LTR · Light", widthDp = 360, heightDp = 1200, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "360dp · 100% · English LTR · Dark", widthDp = 360, heightDp = 1200, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "360dp · 100% · Urdu RTL · Light", widthDp = 360, heightDp = 1200, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "360dp · 100% · Urdu RTL · Dark", widthDp = 360, heightDp = 1200, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
internal annotation class VncOverviewPreviews

@Preview(name = "320dp · 130% · English LTR · Light", widthDp = 320, heightDp = 1120, fontScale = 1.3f, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "320dp · 130% · English LTR · Dark", widthDp = 320, heightDp = 1120, fontScale = 1.3f, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "320dp · 130% · Urdu RTL · Light", widthDp = 320, heightDp = 1120, fontScale = 1.3f, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "320dp · 130% · Urdu RTL · Dark", widthDp = 320, heightDp = 1120, fontScale = 1.3f, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
internal annotation class VncTallCompactPreviews

@Preview(name = "320dp · 130% · English LTR · Light", widthDp = 320, heightDp = 1840, fontScale = 1.3f, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "320dp · 130% · English LTR · Dark", widthDp = 320, heightDp = 1840, fontScale = 1.3f, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "320dp · 130% · Urdu RTL · Light", widthDp = 320, heightDp = 1840, fontScale = 1.3f, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "320dp · 130% · Urdu RTL · Dark", widthDp = 320, heightDp = 1840, fontScale = 1.3f, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
internal annotation class VncCompactSettingsPreviews

internal val previewSettings = VncSettings.Data(
    name = "Conference room",
    access = AccessSettings(
        vncAuth = PasswordSettings(password = SecretValue("Preview1")),
        x509Plain = PasswordSettings(password = SecretValue("Preview1Preview2")),
    ),
)
internal val previewTls = previewSettings.access.copy(profile = AccessProfile.X509Plain)

// Fixed display data only. Previews never read the device's identity or saved credentials.
internal val previewCertificate = CertificateDetails(
    notBeforeMillis = 1_800_000_000_000L,
    notAfterMillis = 1_831_536_000_000L,
    fingerprint = (0..31).joinToString(":") { it.toString(16).padStart(2, '0').uppercase() },
    publicKeyPin = "sha256/ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopo=",
    pem = "-----BEGIN CERTIFICATE-----\n" + "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/\n".repeat(8) +
            "-----END CERTIFICATE-----\n",
)

@Composable
internal fun VncPreviewTheme(content: @Composable () -> Unit) {
    // The preview renderer can apply the locale without mirroring the layout.
    val locale = LocalConfiguration.current.locales[0]
    val rtl = TextUtils.getLayoutDirectionFromLocale(locale) == View.LAYOUT_DIRECTION_RTL
    val direction = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
    CompositionLocalProvider(LocalLayoutDirection provides direction) {
        MaterialTheme(
            colorScheme = if (isSystemInDarkTheme()) PreviewAppTheme.darkScheme else PreviewAppTheme.lightScheme,
            typography = PreviewAppTheme.typography,
        ) {
            Surface(color = MaterialTheme.colorScheme.background) {
                ModalHost.Provide(PreviewModalHost, content)
            }
        }
    }
}

@Composable
internal fun PreviewPane(content: @Composable ColumnScope.() -> Unit) {
    VncPreviewTheme {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            content = content,
        )
    }
}

private object PreviewModalHost : ModalHost {
    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    override fun Modal(title: String, onDismissRequest: () -> Unit, content: @Composable () -> Unit) {
        Surface(color = BottomSheetDefaults.ContainerColor, shape = BottomSheetDefaults.ExpandedShape) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 1400.dp)
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                        .padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = title,
                        modifier = Modifier
                            .weight(1f)
                            .semantics { heading() },
                        style = MaterialTheme.typography.titleLarge,
                    )
                    IconButton(onClick = onDismissRequest) {
                        Icon(painterResource(R.drawable.vnc_icon_close), contentDescription = null)
                    }
                }
                content()
            }
        }
    }

    @Composable
    override fun ContentDialog(onDismissRequest: () -> Unit, content: @Composable () -> Unit) = content()
}
