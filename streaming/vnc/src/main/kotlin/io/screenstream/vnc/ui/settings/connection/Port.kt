package io.screenstream.vnc.ui.settings.connection

import android.widget.Toast
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.TextFieldValue
import io.screenstream.vnc.R
import io.screenstream.vnc.settings.NetworkSettings
import io.screenstream.vnc.ui.settings.Setting
import io.screenstream.vnc.ui.settings.SettingEditor
import io.screenstream.vnc.ui.settings.SettingInfo
import io.screenstream.vnc.ui.settings.SettingNote
import io.screenstream.vnc.ui.settings.SettingNumberField
import io.screenstream.vnc.ui.settings.SettingsValueItem
import io.screenstream.vnc.ui.settings.rememberEditorNumberFormat
import io.screenstream.vnc.ui.settings.rememberSettingNumberFormat
import io.screenstream.vnc.ui.settings.rememberSettingOpenerFocus

@Composable
internal fun PortSettingItem(
    port: Int,
    setupEditable: Boolean,
    lockedByStream: Boolean,
    onPortChange: (Int) -> Unit,
) {
    val numberFormat = rememberSettingNumberFormat()
    var showEditor by retain { mutableStateOf(false) }
    val openerFocus = rememberSettingOpenerFocus(editorVisible = showEditor)
    val focusManager = LocalFocusManager.current
    val inputModeManager = LocalInputModeManager.current
    SettingsValueItem(
        setting = Setting.Port,
        iconRes = R.drawable.vnc_icon_settings_ethernet,
        onClick = {
            // A focused search field can reopen the keyboard when the editor closes.
            if (inputModeManager.inputMode == InputMode.Touch) focusManager.clearFocus()
            showEditor = true
        },
        modifier = Modifier.focusRequester(openerFocus.requester),
        valueContent = {
            Text(
                numberFormat.format(port),
                color = if (setupEditable) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        },
    )
    if (showEditor) {
        PortEditor(port, setupEditable, onPortChange, lockedByStream = lockedByStream) {
            showEditor = false
            openerFocus.markDismissed()
        }
    }
}

@Composable
internal fun PortEditor(
    port: Int,
    setupEditable: Boolean,
    onPortChange: (Int) -> Unit,
    initialInput: String? = null,
    lockedByStream: Boolean = false,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val numberFormat = rememberEditorNumberFormat()
    val initialPort = retain { port }
    var portInput by retain { mutableStateOf(TextFieldValue(initialInput ?: numberFormat.format(initialPort))) }

    fun validPort(): Int? = numberFormat.parseInteger(portInput.text)?.takeIf { it in NetworkSettings.PORT_RANGE }

    val errorText = if (validPort() == null) {
        stringResource(R.string.vnc_pref_connection_tcp_port_error)
    } else null

    SettingEditor(
        title = stringResource(Setting.Port.titleRes),
        description = stringResource(Setting.Port.summaryRes),
        onDismiss = {
            val newPort = validPort()
            if (newPort != null && newPort != initialPort) {
                when {
                    setupEditable -> onPortChange(newPort)
                    !lockedByStream && newPort != port ->
                        Toast.makeText(context, R.string.vnc_pref_connection_save_error, Toast.LENGTH_SHORT).show()
                }
            }
            onDismiss()
        },
    ) {
        SettingNote(stringResource(R.string.vnc_pref_default_value, numberFormat.format(NetworkSettings.DEFAULT_PORT)))
        SettingNumberField(
            value = portInput,
            onValueChange = { portInput = it },
            label = stringResource(R.string.vnc_pref_connection_tcp_port_label),
            errorText = errorText,
            numberFormat = numberFormat,
            modifier = Modifier.fillMaxWidth(),
            enabled = setupEditable,
        )
        if (setupEditable || lockedByStream) {
            SettingInfo(stringResource(R.string.vnc_pref_connection_tcp_port_help))
        }
    }
}
