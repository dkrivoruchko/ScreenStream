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
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.maxTextLength
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import io.screenstream.vnc.R
import io.screenstream.vnc.settings.ConnectionSettings.Companion.DEFAULT_STREAM_NAME
import io.screenstream.vnc.settings.ConnectionSettings.Companion.MAX_STREAM_NAME_LENGTH
import io.screenstream.vnc.ui.settings.SettingEditor
import io.screenstream.vnc.ui.settings.SettingSearchGroup
import io.screenstream.vnc.ui.settings.SettingSearchInfo
import io.screenstream.vnc.ui.settings.SettingsItem
import io.screenstream.vnc.ui.settings.rememberSettingOpenerFocus

internal object StreamNameSearch {
    val info: SettingSearchInfo = SettingSearchInfo(
        group = SettingSearchGroup.Connection,
        titleRes = R.string.vnc_pref_connection_stream_name,
        summaryRes = R.string.vnc_pref_connection_stream_name_summary,
    )
}

@Composable
internal fun StreamNameSettingItem(streamName: String, setStreamName: (String) -> Unit) {
    var showEditor by retain { mutableStateOf(false) }
    val openerFocus = rememberSettingOpenerFocus(editorVisible = showEditor)
    SettingsItem(
        title = stringResource(StreamNameSearch.info.titleRes),
        summary = stringResource(StreamNameSearch.info.summaryRes),
        iconRes = R.drawable.vnc_icon_badge,
        onClick = { showEditor = true },
        modifier = Modifier.focusRequester(openerFocus.requester),
        valueContent = {
            Text(
                streamName,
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
        StreamNameEditor(streamName, setStreamName) {
            showEditor = false
            openerFocus.markDismissed()
        }
    }
}

@Composable
private fun StreamNameEditor(streamName: String, setStreamName: (String) -> Unit, onDismiss: () -> Unit) {
    val initialName = retain { streamName }
    var nameInput by retain { mutableStateOf(TextFieldValue(initialName)) }
    val focusManager = LocalFocusManager.current
    val errorText = if (nameInput.text.length > MAX_STREAM_NAME_LENGTH) {
        stringResource(R.string.vnc_pref_connection_stream_name_error, MAX_STREAM_NAME_LENGTH)
    } else null

    SettingEditor(
        title = stringResource(StreamNameSearch.info.titleRes),
        description = stringResource(StreamNameSearch.info.summaryRes),
        onDismiss = {
            val name = nameInput.text
            if (name != initialName && name.length <= MAX_STREAM_NAME_LENGTH) setStreamName(name)
            onDismiss()
        },
    ) {
        OutlinedTextField(
            value = nameInput,
            onValueChange = { next ->
                val textChanged = next.text != nameInput.text
                if (textChanged && next.text.length > MAX_STREAM_NAME_LENGTH && next.text.length >= nameInput.text.length) {
                    return@OutlinedTextField
                }
                nameInput = next
            },
            modifier = Modifier
                .fillMaxWidth()
                .semantics {
                    maxTextLength = MAX_STREAM_NAME_LENGTH
                    if (errorText != null) error(errorText)
                },
            label = { Text(stringResource(R.string.vnc_pref_connection_stream_name_label, MAX_STREAM_NAME_LENGTH)) },
            placeholder = { Text(DEFAULT_STREAM_NAME) },
            singleLine = true,
            isError = errorText != null,
            supportingText = if (errorText != null) ({ Text(errorText) }) else null,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
        )
    }
}
