package io.screenstream.mjpeg.ui.settings.webpage

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.maxTextLength
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.WebPageSettings
import io.screenstream.mjpeg.ui.settings.SettingEditor
import io.screenstream.mjpeg.ui.settings.SettingInfo
import io.screenstream.mjpeg.ui.settings.SettingSearchGroup
import io.screenstream.mjpeg.ui.settings.SettingSearchInfo
import io.screenstream.mjpeg.ui.settings.SettingTrailingSwitch
import io.screenstream.mjpeg.ui.settings.SettingsItem
import io.screenstream.mjpeg.ui.settings.rememberSettingOpenerFocus

internal object StreamNameSearch {
    val fieldLabelRes: Int = R.string.mjpeg_pref_web_stream_name_label
    val enabledLabelRes: Int = R.string.mjpeg_pref_web_stream_name_enabled
    val helpRes: Int = R.string.mjpeg_pref_web_stream_name_help

    val info: SettingSearchInfo = SettingSearchInfo(
        group = SettingSearchGroup.WebPage,
        titleRes = R.string.mjpeg_pref_web_stream_name,
        summaryRes = R.string.mjpeg_pref_web_stream_name_summary,
        extraTermResIds = listOf(fieldLabelRes, enabledLabelRes, helpRes),
    )
}

@Composable
internal fun StreamNameSettingItem(
    streamName: String,
    nameEnabled: Boolean,
    onWebPageChange: (WebPageSettings.() -> WebPageSettings) -> Unit,
) {
    var showEditor by retain { mutableStateOf(false) }
    val openerFocus = rememberSettingOpenerFocus(editorVisible = showEditor)
    SettingsItem(
        title = stringResource(StreamNameSearch.info.titleRes),
        summary = stringResource(StreamNameSearch.info.summaryRes),
        iconRes = R.drawable.mjpeg_icon_badge,
        onClick = { showEditor = true },
        modifier = Modifier.focusRequester(openerFocus.requester),
        valueContent = {
            Text(
                if (nameEnabled) {
                    streamName.ifEmpty { stringResource(R.string.mjpeg_pref_web_stream_name_empty) }
                } else {
                    stringResource(R.string.mjpeg_pref_value_off)
                },
                color = if (nameEnabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        trailingContent = {
            SettingTrailingSwitch(
                checked = nameEnabled,
                label = stringResource(StreamNameSearch.enabledLabelRes),
                onToggle = { onWebPageChange { copy(titleEnabled = !this.titleEnabled) } },
            )
        },
    )
    if (showEditor) {
        StreamNameEditor(streamName, onWebPageChange) {
            showEditor = false
            openerFocus.markDismissed()
        }
    }
}

@Composable
internal fun StreamNameEditor(
    streamName: String,
    onWebPageChange: (WebPageSettings.() -> WebPageSettings) -> Unit,
    onDismiss: () -> Unit,
) {
    val initialName = retain { streamName }
    var nameInput by retain { mutableStateOf(TextFieldValue(WebPageSettings.normalizeTitle(initialName))) }

    SettingEditor(
        title = stringResource(StreamNameSearch.info.titleRes),
        description = stringResource(StreamNameSearch.info.summaryRes),
        onDismiss = {
            val name = nameInput.text
            if (name != initialName) onWebPageChange { copy(title = name) }
            onDismiss()
        },
    ) {
        val focusManager = LocalFocusManager.current
        OutlinedTextField(
            value = nameInput,
            onValueChange = { next ->
                val text = WebPageSettings.normalizeTitle(next.text)
                nameInput = if (text == next.text) next else next.copy(text = text)
            },
            modifier = Modifier
                .fillMaxWidth()
                .semantics { maxTextLength = WebPageSettings.MAX_TITLE_LENGTH },
            label = { Text(stringResource(StreamNameSearch.fieldLabelRes)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
        )
        SettingInfo(stringResource(StreamNameSearch.helpRes))
    }
}
