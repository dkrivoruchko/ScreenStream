package io.screenstream.vnc.ui.settings.access

import android.widget.Toast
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDirection
import io.screenstream.vnc.R
import io.screenstream.vnc.settings.AccessSettings
import io.screenstream.vnc.ui.settings.Setting
import io.screenstream.vnc.ui.settings.SettingEditor
import io.screenstream.vnc.ui.settings.SettingInfo
import io.screenstream.vnc.ui.settings.SettingNote
import io.screenstream.vnc.ui.settings.SettingTrailingSwitch
import io.screenstream.vnc.ui.settings.SettingsItem
import io.screenstream.vnc.ui.settings.rememberEditorNumberFormat
import io.screenstream.vnc.ui.settings.rememberSettingOpenerFocus

@Composable
internal fun LoginLimitSettingItem(
    limitFailedLogins: Boolean,
    blockMinutes: Int,
    setupEditable: Boolean,
    lockedByStream: Boolean,
    onAccessChange: (AccessSettings.() -> AccessSettings) -> Unit,
) {
    var showEditor by retain { mutableStateOf(false) }
    val openerFocus = rememberSettingOpenerFocus(editorVisible = showEditor)
    SettingsItem(
        setting = Setting.LoginLimit,
        iconRes = R.drawable.vnc_icon_block,
        onClick = { showEditor = true },
        modifier = Modifier.focusRequester(openerFocus.requester),
        valueContent = {
            Text(
                stringResource(R.string.vnc_pref_access_login_limit_value, blockMinutes),
                color = if (setupEditable) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.ContentOrLtr),
            )
        },
        trailingContent = {
            SettingTrailingSwitch(
                checked = limitFailedLogins,
                label = stringResource(Setting.LoginLimit.titleRes),
                enabled = setupEditable,
                onToggle = { onAccessChange { copy(limitFailedLogins = !this.limitFailedLogins) } },
            )
        },
    )
    if (showEditor) {
        LoginLimitEditor(blockMinutes, setupEditable, lockedByStream, onAccessChange) {
            showEditor = false
            openerFocus.markDismissed()
        }
    }
}

@Composable
internal fun LoginLimitEditor(
    blockMinutes: Int,
    setupEditable: Boolean,
    lockedByStream: Boolean,
    onAccessChange: (AccessSettings.() -> AccessSettings) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val numberFormat = rememberEditorNumberFormat()
    val initialBlockMinutes = retain { blockMinutes }
    var durationInput by retain { mutableStateOf(TextFieldValue(numberFormat.format(initialBlockMinutes))) }

    fun validBlockMinutes(): Int? = numberFormat.parseInteger(durationInput.text)?.takeIf { it in AccessSettings.BLOCK_MINUTES_RANGE }

    val errorText = if (validBlockMinutes() == null) {
        stringResource(R.string.vnc_pref_access_login_limit_error)
    } else null

    SettingEditor(
        title = stringResource(Setting.LoginLimit.titleRes),
        description = stringResource(Setting.LoginLimit.summaryRes),
        onDismiss = {
            val minutes = validBlockMinutes()
            if (minutes != null && minutes != initialBlockMinutes && minutes != blockMinutes) {
                when {
                    setupEditable -> onAccessChange { copy(blockMinutes = minutes) }
                    !lockedByStream -> Toast.makeText(context, R.string.vnc_pref_access_save_error, Toast.LENGTH_SHORT).show()
                }
            }
            onDismiss()
        },
    ) {
        SettingNote(
            stringResource(
                R.string.vnc_pref_access_login_limit_default,
                stringResource(if (AccessSettings().limitFailedLogins) R.string.vnc_pref_value_on else R.string.vnc_pref_value_off),
                numberFormat.format(AccessSettings.DEFAULT_BLOCK_MINUTES),
            ),
        )
        val focusManager = LocalFocusManager.current
        OutlinedTextField(
            value = durationInput,
            onValueChange = { next ->
                if (!setupEditable) return@OutlinedTextField
                if (next.text != durationInput.text && next.text.any { !it.isDigit() }) return@OutlinedTextField

                durationInput = next
            },
            modifier = Modifier
                .fillMaxWidth()
                .semantics { if (errorText != null) error(errorText) },
            enabled = setupEditable,
            label = { Text(stringResource(R.string.vnc_pref_access_login_limit_label)) },
            singleLine = true,
            isError = errorText != null,
            supportingText = if (errorText != null) {
                { Text(errorText) }
            } else null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
        )
        SettingInfo(stringResource(R.string.vnc_pref_access_login_limit_help))
    }
}
