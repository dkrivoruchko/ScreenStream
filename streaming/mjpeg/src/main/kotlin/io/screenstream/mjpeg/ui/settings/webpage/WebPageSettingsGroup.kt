package io.screenstream.mjpeg.ui.settings.webpage

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.MjpegSettings
import io.screenstream.mjpeg.settings.WebPageSettings
import io.screenstream.mjpeg.ui.settings.SettingSearchGroup
import io.screenstream.mjpeg.ui.settings.SettingSearchInfo
import io.screenstream.mjpeg.ui.settings.SettingsGroupCard
import io.screenstream.mjpeg.ui.settings.rememberMjpegSettingsSave

internal val webPageSettingSearchEntries: List<SettingSearchInfo> = listOf(
    BackgroundSearch.info,
    StreamNameSearch.info,
    StreamNamePlacementSearch.info,
    ControlsPlacementSearch.info,
)

@Composable
internal fun WebPageSettingsGroup(
    webPageSettings: WebPageSettings,
    mjpegSettings: MjpegSettings,
    visibleSettings: Set<SettingSearchInfo>?,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
) {
    val save = rememberMjpegSettingsSave(
        settings = mjpegSettings,
        logTag = "WebPage.save",
        logMessage = "Could not save web page settings",
        errorMessageRes = R.string.mjpeg_pref_web_save_error,
    )

    fun updateWebPage(transform: WebPageSettings.() -> WebPageSettings) = save { copy(web = web.transform()) }

    SettingsGroupCard(
        expanded = expanded,
        onExpandedChange = onExpandedChange,
        entries = webPageSettingSearchEntries,
        visibleSettings = visibleSettings,
        group = SettingSearchGroup.WebPage,
        iconRes = R.drawable.mjpeg_icon_web,
        modifier = Modifier.fillMaxWidth(),
    ) { searchInfo ->
        when (searchInfo) {
            BackgroundSearch.info -> BackgroundSettingItem(webPageSettings.background, ::updateWebPage)
            StreamNameSearch.info -> StreamNameSettingItem(webPageSettings.title, webPageSettings.titleEnabled, ::updateWebPage)
            StreamNamePlacementSearch.info -> StreamNamePlacementSettingItem(webPageSettings.titleLayout, ::updateWebPage)
            ControlsPlacementSearch.info -> ControlsPlacementSettingItem(webPageSettings.controlsLayout, ::updateWebPage)
            else -> Unit
        }
    }
}
