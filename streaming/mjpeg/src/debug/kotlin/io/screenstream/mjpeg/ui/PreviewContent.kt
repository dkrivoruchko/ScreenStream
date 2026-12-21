package io.screenstream.mjpeg.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration.UI_MODE_NIGHT_NO
import android.content.res.Configuration.UI_MODE_NIGHT_YES
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import io.screenstream.core.module.StreamingModule.Ui.ModalHost
import io.screenstream.core.module.StreamingModule.Ui.Section
import io.screenstream.mjpeg.settings.MjpegSettings
import io.screenstream.mjpeg.settings.WebPageSettings
import io.screenstream.mjpeg.ui.settings.SettingSearchGroup
import io.screenstream.mjpeg.ui.settings.SettingSearchInfo
import io.screenstream.mjpeg.ui.settings.access.AccessSettingsGroup
import io.screenstream.mjpeg.ui.settings.automation.AutomationSettingsGroup
import io.screenstream.mjpeg.ui.settings.connection.ConnectionSettingsGroup
import io.screenstream.mjpeg.ui.settings.images.ImageSettingsGroup
import io.screenstream.mjpeg.ui.settings.webpage.WebPageSettingsGroup
import io.screenstream.shared.logging.Logger
import org.koin.compose.KoinApplicationPreview
import org.koin.dsl.module
import java.io.File
import kotlin.uuid.Uuid

@Preview(name = "360dp · 100% · English LTR · Light", widthDp = 360, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "360dp · 100% · English LTR · Dark", widthDp = 360, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "360dp · 100% · Urdu RTL · Light", widthDp = 360, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "360dp · 100% · Urdu RTL · Dark", widthDp = 360, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
internal annotation class MjpegPreviews

@Preview(name = "320dp · 130% · English LTR · Light", widthDp = 320, fontScale = 1.3f, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "320dp · 130% · English LTR · Dark", widthDp = 320, fontScale = 1.3f, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "320dp · 130% · Urdu RTL · Light", widthDp = 320, fontScale = 1.3f, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "320dp · 130% · Urdu RTL · Dark", widthDp = 320, fontScale = 1.3f, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
internal annotation class MjpegCompactPreviews

@Preview(name = "360dp · 200% · English LTR · Light", widthDp = 360, fontScale = 2f, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "360dp · 200% · English LTR · Dark", widthDp = 360, fontScale = 2f, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "360dp · 200% · Urdu RTL · Light", widthDp = 360, fontScale = 2f, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "360dp · 200% · Urdu RTL · Dark", widthDp = 360, fontScale = 2f, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
internal annotation class MjpegLargeTextPreviews

// Without a height the renderer can stop at the device viewport, clipping the last rows.
@Preview(name = "320dp · 130% · English LTR · Light", widthDp = 320, heightDp = 920, fontScale = 1.3f, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "320dp · 130% · English LTR · Dark", widthDp = 320, heightDp = 920, fontScale = 1.3f, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "320dp · 130% · Urdu RTL · Light", widthDp = 320, heightDp = 1000, fontScale = 1.3f, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "320dp · 130% · Urdu RTL · Dark", widthDp = 320, heightDp = 1000, fontScale = 1.3f, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
internal annotation class MjpegTallCompactPreviews

@Preview(name = "360dp · 100% · English LTR · Light", widthDp = 360, heightDp = 1000, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "360dp · 100% · English LTR · Dark", widthDp = 360, heightDp = 1000, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "360dp · 100% · Urdu RTL · Light", widthDp = 360, heightDp = 1000, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "360dp · 100% · Urdu RTL · Dark", widthDp = 360, heightDp = 1000, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
internal annotation class MjpegConnectionSettingsPreviews

@Preview(name = "360dp · 100% · English LTR · Light", widthDp = 360, heightDp = 1040, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "360dp · 100% · English LTR · Dark", widthDp = 360, heightDp = 1040, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "360dp · 100% · Urdu RTL · Light", widthDp = 360, heightDp = 1040, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "360dp · 100% · Urdu RTL · Dark", widthDp = 360, heightDp = 1040, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
internal annotation class MjpegImageSettingsPreviews

@Preview(name = "320dp · 130% · English LTR · Light", widthDp = 320, heightDp = 1480, fontScale = 1.3f, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "320dp · 130% · English LTR · Dark", widthDp = 320, heightDp = 1480, fontScale = 1.3f, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "320dp · 130% · Urdu RTL · Light", widthDp = 320, heightDp = 1520, fontScale = 1.3f, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "320dp · 130% · Urdu RTL · Dark", widthDp = 320, heightDp = 1520, fontScale = 1.3f, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
internal annotation class MjpegCompactSettingsPreviews

@Preview(name = "320dp · 130% · English LTR · Light", widthDp = 320, heightDp = 1740, fontScale = 1.3f, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "320dp · 130% · English LTR · Dark", widthDp = 320, heightDp = 1740, fontScale = 1.3f, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "320dp · 130% · Urdu RTL · Light", widthDp = 320, heightDp = 1740, fontScale = 1.3f, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "320dp · 130% · Urdu RTL · Dark", widthDp = 320, heightDp = 1740, fontScale = 1.3f, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
internal annotation class MjpegTallCompactSettingsPreviews

@Composable
internal fun MjpegPreviewTheme(modalHost: ModalHost = PreviewBodyHost, content: @Composable () -> Unit) {
    val colors = if (isSystemInDarkTheme()) PreviewAppTheme.darkScheme else PreviewAppTheme.lightScheme
    MaterialTheme(colorScheme = colors, typography = PreviewAppTheme.typography) {
        Surface(color = colors.background, contentColor = colors.onBackground) {
            ModalHost.Provide(modalHost, content)
        }
    }
}

@Composable
internal fun PreviewSettings(
    settingsContext: Context? = null,
    content: @Composable (MjpegSettings) -> Unit,
) {
    val context = LocalContext.current
    val settings = remember(context, settingsContext) {
        // Settings groups need a save target. Keep both current and legacy preferences isolated.
        MjpegSettings(settingsContext ?: object : ContextWrapper(context) {
            private val directory = File(context.filesDir, "mjpeg-preview-${Uuid.random()}")
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = directory
        })
    }
    KoinApplicationPreview(application = { modules(previewLoggerModule) }) {
        content(settings)
    }
}

private val previewLoggerModule = module {
    single<Logger> { PreviewLogger }
}

private object PreviewLogger : Logger {
    override fun log(level: Logger.Level, tag: String, msg: String, cause: Throwable?) = Unit
}

// Supply settings directly so a fresh preview can render the groups before the first store emission.
internal fun previewSettingsSections(
    settings: MjpegSettings,
    editPolicy: MjpegSettings.EditPolicy,
    hidePinOnCapture: Boolean,
    data: MjpegSettings.Data = MjpegSettings.Data(web = WebPageSettings()),
    matches: Set<SettingSearchInfo>? = null,
    expandedGroups: Set<SettingSearchGroup> = emptySet(),
    onExpandedChange: (SettingSearchGroup, Boolean) -> Unit = { _, _ -> },
): List<Section> = SettingSearchGroup.entries.mapNotNull { group ->
    if (matches?.none { it.group == group } == true) return@mapNotNull null
    Section("settings-${group.name.lowercase()}", Section.Role.Settings) {
        val expanded = group in expandedGroups
        val toggle: (Boolean) -> Unit = { onExpandedChange(group, it) }
        when (group) {
            SettingSearchGroup.Image -> ImageSettingsGroup(data.image, settings, editPolicy, matches, expanded, toggle)
            SettingSearchGroup.Automation -> AutomationSettingsGroup(data.behavior, settings, matches, expanded, toggle)
            SettingSearchGroup.Connection -> ConnectionSettingsGroup(data.network, settings, editPolicy, matches, expanded, toggle)
            SettingSearchGroup.WebPage -> WebPageSettingsGroup(data.web, settings, matches, expanded, toggle)
            SettingSearchGroup.Access -> AccessSettingsGroup(data.access, settings, editPolicy, hidePinOnCapture, matches, expanded, toggle) {}
        }
    }
}

@Composable
internal fun PreviewPane(content: @Composable ColumnScope.() -> Unit) {
    MjpegPreviewTheme {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            content = content,
        )
    }
}

private object PreviewBodyHost : ModalHost {
    @Composable
    override fun Modal(title: String, onDismissRequest: () -> Unit, content: @Composable () -> Unit) {
        // An interactive pane can open a scrolling editor without a fixed preview height.
        Box(Modifier.heightIn(max = 1100.dp), propagateMinConstraints = true) { content() }
    }

    @Composable
    override fun ContentDialog(onDismissRequest: () -> Unit, content: @Composable () -> Unit) {
        content()
    }
}
