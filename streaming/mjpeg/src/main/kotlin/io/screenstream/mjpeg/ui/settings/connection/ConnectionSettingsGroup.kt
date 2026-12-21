package io.screenstream.mjpeg.ui.settings.connection

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.MjpegSettings
import io.screenstream.mjpeg.settings.NetworkSettings
import io.screenstream.mjpeg.ui.settings.SettingSearchGroup
import io.screenstream.mjpeg.ui.settings.SettingSearchInfo
import io.screenstream.mjpeg.ui.settings.SettingsGroupCard
import io.screenstream.mjpeg.ui.settings.rememberMjpegSettingsSave

internal val connectionSettingSearchEntries: List<SettingSearchInfo> = listOf(
    NetworkFilterSearch.info,
    HttpPortSearch.info,
)

@Composable
internal fun ConnectionSettingsGroup(
    networkSettings: NetworkSettings,
    mjpegSettings: MjpegSettings,
    editPolicy: MjpegSettings.EditPolicy,
    visibleSettings: Set<SettingSearchInfo>?,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
) {
    val save = rememberMjpegSettingsSave(
        settings = mjpegSettings,
        logTag = "Connection.save",
        logMessage = "Could not save connection settings",
        errorMessageRes = R.string.mjpeg_pref_connection_save_error,
        editPolicy = editPolicy,
    )

    fun updateNetwork(transform: NetworkSettings.() -> NetworkSettings) = save { copy(network = network.transform()) }

    SettingsGroupCard(
        expanded = expanded,
        onExpandedChange = onExpandedChange,
        entries = connectionSettingSearchEntries,
        visibleSettings = visibleSettings,
        group = SettingSearchGroup.Connection,
        iconRes = R.drawable.mjpeg_icon_lan,
        modifier = Modifier.fillMaxWidth(),
    ) { searchInfo ->
        when (searchInfo) {
            NetworkFilterSearch.info -> NetworkFilterSettingItem(networkSettings.filter, ::updateNetwork)
            HttpPortSearch.info -> HttpPortSettingItem(networkSettings.httpPort, editPolicy.canEditStreamSetup, ::updateNetwork)
            else -> Unit
        }
    }
}
