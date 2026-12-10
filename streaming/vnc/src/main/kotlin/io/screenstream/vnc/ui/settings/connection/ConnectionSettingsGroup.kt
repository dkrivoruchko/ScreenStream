package io.screenstream.vnc.ui.settings.connection

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import io.screenstream.vnc.R
import io.screenstream.vnc.settings.ConnectionSettings
import io.screenstream.vnc.settings.VncSettings
import io.screenstream.vnc.ui.settings.SettingSearchGroup
import io.screenstream.vnc.ui.settings.SettingSearchInfo
import io.screenstream.vnc.ui.settings.SettingsGroupCard
import io.screenstream.vnc.ui.settings.rememberVncSettingsSave

internal val connectionSettingSearchEntries: List<SettingSearchInfo> = listOf(
    NetworkFilterSearch.info,
    VncPortSearch.info,
    StreamNameSearch.info,
)

@Composable
internal fun ConnectionSettingsGroup(
    connectionSettings: ConnectionSettings,
    settings: VncSettings,
    canSave: () -> Boolean,
    editPolicy: VncSettings.EditPolicy,
    visibleSettings: Set<SettingSearchInfo>?,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
) {
    val currentEditPolicy by rememberUpdatedState(editPolicy)
    val save = rememberVncSettingsSave(settings, canSave, R.string.vnc_connection_settings_save_failed)
    val saveStreamName = rememberVncSettingsSave(settings, canSave, R.string.vnc_stream_name_save_failed)

    fun editConnection(edit: ConnectionSettings.() -> ConnectionSettings) = save {
        val proposed = copy(connection = connection.edit())
        if (currentEditPolicy.allows(this, proposed)) proposed else this
    }

    SettingsGroupCard(
        expanded = expanded,
        onExpandedChange = onExpandedChange,
        searching = visibleSettings != null,
        group = SettingSearchGroup.Connection,
        iconRes = R.drawable.vnc_icon_settings_ethernet,
        modifier = Modifier.fillMaxWidth(),
    ) {
        connectionSettingSearchEntries
            .filter { visibleSettings == null || it in visibleSettings }
            .forEachIndexed { index, searchInfo ->
                key(searchInfo) {
                    if (index > 0) HorizontalDivider()
                    when (searchInfo) {
                        NetworkFilterSearch.info -> NetworkFilterSettingItem(connectionSettings.filter, ::editConnection)
                        VncPortSearch.info -> VncPortSettingItem(connectionSettings.port, editPolicy.canEditStreamSetup, ::editConnection)

                        StreamNameSearch.info -> StreamNameSettingItem(
                            streamName = connectionSettings.streamName,
                        ) { rawName ->
                            ConnectionSettings.normalizeStreamName(rawName)?.let { name ->
                                saveStreamName { copy(connection = connection.copy(streamName = name)) }
                            }
                        }

                        else -> Unit
                    }
                }
            }
    }
}
