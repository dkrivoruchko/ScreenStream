package io.screenstream.vnc.ui.settings.connection

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.maxTextLength
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import io.screenstream.vnc.R
import io.screenstream.vnc.settings.VncSettings
import io.screenstream.vnc.ui.settings.Setting
import io.screenstream.vnc.ui.settings.SettingEditor
import io.screenstream.vnc.ui.settings.SettingInfo
import io.screenstream.vnc.ui.settings.SettingsItem
import io.screenstream.vnc.ui.settings.rememberSettingOpenerFocus

@Composable
internal fun StreamNameSettingItem(name: String, onChange: (String) -> Unit) {
    var showEditor by retain { mutableStateOf(false) }
    val openerFocus = rememberSettingOpenerFocus(editorVisible = showEditor)
    SettingsItem(
        setting = Setting.StreamName,
        iconRes = R.drawable.vnc_icon_badge,
        onClick = { showEditor = true },
        modifier = Modifier.focusRequester(openerFocus.requester),
        valueContent = {
            Text(
                name.ifEmpty { stringResource(R.string.vnc_pref_connection_stream_name_empty) },
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        trailingContent = {
            Icon(painterResource(R.drawable.vnc_icon_chevron), contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        },
    )
    if (showEditor) {
        StreamNameEditor(name, onChange) {
            showEditor = false
            openerFocus.markDismissed()
        }
    }
}

@Composable
internal fun StreamNameEditor(
    name: String,
    onChange: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val initialName = retain { name }
    var nameInput by retain { mutableStateOf(TextFieldValue(initialName)) }

    SettingEditor(
        title = stringResource(Setting.StreamName.titleRes),
        description = stringResource(Setting.StreamName.summaryRes),
        onDismiss = {
            if (nameInput.text != initialName) onChange(nameInput.text)
            onDismiss()
        },
    ) {
        val focusManager = LocalFocusManager.current
        OutlinedTextField(
            value = nameInput,
            onValueChange = { next ->
                val text = VncSettings.Data.normalizeName(next.text)
                nameInput = if (text == next.text) next else next.copy(text = text)
            },
            modifier = Modifier
                .fillMaxWidth()
                .semantics { maxTextLength = VncSettings.Data.MAX_NAME_LENGTH },
            label = { Text(stringResource(R.string.vnc_pref_connection_stream_name_label)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
        )
        SettingInfo(stringResource(R.string.vnc_pref_connection_stream_name_help))
    }
}
