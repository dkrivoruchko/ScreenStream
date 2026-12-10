package io.screenstream.vnc.ui.settings.connection

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import io.screenstream.vnc.R
import io.screenstream.vnc.settings.ConnectionSettings
import io.screenstream.vnc.ui.settings.SettingEditor
import io.screenstream.vnc.ui.settings.SettingInfo
import io.screenstream.vnc.ui.settings.SettingNumberField
import io.screenstream.vnc.ui.settings.SettingSearchGroup
import io.screenstream.vnc.ui.settings.SettingSearchInfo
import io.screenstream.vnc.ui.settings.SettingsItem
import io.screenstream.vnc.ui.settings.parseSettingInteger
import io.screenstream.vnc.ui.settings.rememberSettingNumberFormat
import io.screenstream.vnc.ui.settings.rememberSettingOpenerFocus

internal object VncPortSearch {
    val fieldLabelRes: Int = R.string.vnc_pref_connection_port_label

    val info: SettingSearchInfo = SettingSearchInfo(
        group = SettingSearchGroup.Connection,
        titleRes = R.string.vnc_pref_connection_port,
        summaryRes = R.string.vnc_pref_connection_port_summary,
        extraTermResIds = listOf(fieldLabelRes),
    )
}

@Composable
internal fun VncPortSettingItem(
    port: Int,
    canEditPort: Boolean,
    onConnectionChange: (ConnectionSettings.() -> ConnectionSettings) -> Unit,
) {
    val numberFormat = rememberSettingNumberFormat()
    var showEditor by retain { mutableStateOf(false) }
    val openerFocus = rememberSettingOpenerFocus(editorVisible = showEditor)
    SettingsItem(
        title = stringResource(VncPortSearch.info.titleRes),
        summary = stringResource(VncPortSearch.info.summaryRes),
        iconRes = R.drawable.vnc_icon_settings_ethernet,
        onClick = { showEditor = true },
        modifier = Modifier.focusRequester(openerFocus.requester),
        trailingContent = {
            Text(
                numberFormat.format(port),
                Modifier.widthIn(max = 128.dp),
                color = if (canEditPort) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        },
    )
    if (showEditor) {
        VncPortEditor(port, canEditPort, onConnectionChange) {
            showEditor = false
            openerFocus.markDismissed()
        }
    }
}

@Composable
private fun VncPortEditor(
    port: Int,
    canEditPort: Boolean,
    onConnectionChange: (ConnectionSettings.() -> ConnectionSettings) -> Unit,
    onDismiss: () -> Unit,
) {
    val currentLocale = LocalConfiguration.current.locales[0]
    val inputLocale = retain { currentLocale }
    val numberFormat = rememberSettingNumberFormat(inputLocale)
    val initialPort = retain { port }
    var portInput by retain { mutableStateOf(TextFieldValue(numberFormat.format(initialPort))) }
    val errorText = if (parseSettingInteger(portInput.text, numberFormat) !in ConnectionSettings.PORT_RANGE) {
        stringResource(R.string.vnc_pref_connection_port_error)
    } else null

    SettingEditor(
        title = stringResource(VncPortSearch.info.titleRes),
        description = stringResource(VncPortSearch.info.summaryRes),
        onDismiss = {
            val draftPort = parseSettingInteger(portInput.text, numberFormat)?.takeIf { it in ConnectionSettings.PORT_RANGE }
            if (canEditPort && draftPort != null && draftPort != initialPort) {
                onConnectionChange { copy(port = draftPort) }
            }
            onDismiss()
        },
    ) {
        Text(
            stringResource(R.string.vnc_pref_default_value, numberFormat.format(ConnectionSettings().port)),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        SettingNumberField(
            value = portInput,
            onValueChange = { portInput = it },
            label = stringResource(VncPortSearch.fieldLabelRes),
            errorText = errorText,
            inputLocale = inputLocale,
            modifier = Modifier.fillMaxWidth(),
            enabled = canEditPort,
        )
        SettingInfo(stringResource(if (canEditPort) R.string.vnc_pref_connection_port_help else R.string.vnc_pref_setup_locked))
    }
}
