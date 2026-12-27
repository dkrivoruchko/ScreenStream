package io.screenstream.mjpeg.ui.settings.access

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
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.AccessSettings
import io.screenstream.mjpeg.ui.settings.SettingEditor
import io.screenstream.mjpeg.ui.settings.SettingInfo
import io.screenstream.mjpeg.ui.settings.SettingNote
import io.screenstream.mjpeg.ui.settings.SettingSearchGroup
import io.screenstream.mjpeg.ui.settings.SettingSearchInfo
import io.screenstream.mjpeg.ui.settings.SettingTrailingSwitch
import io.screenstream.mjpeg.ui.settings.SettingsItem
import io.screenstream.mjpeg.ui.settings.parseSettingInteger
import io.screenstream.mjpeg.ui.settings.rememberEditorNumberFormat
import io.screenstream.mjpeg.ui.settings.rememberSettingOpenerFocus

internal object LimitPinAttemptsSearch {
    val durationLabelRes: Int = R.string.mjpeg_pref_access_pin_attempt_limit_label
    val helpRes: Int = R.string.mjpeg_pref_access_pin_attempt_limit_help

    val info: SettingSearchInfo = SettingSearchInfo(
        group = SettingSearchGroup.Access,
        titleRes = R.string.mjpeg_pref_access_pin_attempt_limit,
        summaryRes = R.string.mjpeg_pref_access_pin_attempt_limit_summary,
        extraTermResIds = listOf(durationLabelRes, helpRes),
    )
}

@Composable
internal fun LimitPinAttemptsSettingItem(
    limitWrongPins: Boolean,
    blockMinutes: Int,
    canEditStreamSetup: Boolean,
    onAccessChange: (AccessSettings.() -> AccessSettings) -> Unit,
) {
    var showEditor by retain { mutableStateOf(false) }
    val openerFocus = rememberSettingOpenerFocus(editorVisible = showEditor)
    val title = stringResource(LimitPinAttemptsSearch.info.titleRes)
    val summary = stringResource(LimitPinAttemptsSearch.info.summaryRes)
    SettingsItem(
        title = title,
        summary = summary,
        iconRes = R.drawable.mjpeg_icon_block,
        onClick = { showEditor = true },
        modifier = Modifier.focusRequester(openerFocus.requester),
        valueContent = {
            Text(
                stringResource(R.string.mjpeg_pref_access_pin_attempt_limit_value, blockMinutes),
                color = if (canEditStreamSetup) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        trailingContent = {
            SettingTrailingSwitch(
                checked = limitWrongPins,
                label = title,
                enabled = canEditStreamSetup,
                onToggle = { onAccessChange { copy(limitWrongPins = !this.limitWrongPins) } },
            )
        },
    )
    if (showEditor) {
        LimitPinAttemptsEditor(blockMinutes, canEditStreamSetup, onAccessChange) {
            showEditor = false
            openerFocus.markDismissed()
        }
    }
}

@Composable
internal fun LimitPinAttemptsEditor(
    blockMinutes: Int,
    canEditStreamSetup: Boolean,
    onAccessChange: (AccessSettings.() -> AccessSettings) -> Unit,
    onDismiss: () -> Unit,
) {
    val numberFormat = rememberEditorNumberFormat()
    val initialBlockMinutes = retain { blockMinutes }
    var durationInput by retain { mutableStateOf(TextFieldValue(numberFormat.format(initialBlockMinutes))) }

    fun validBlockMinutes(): Int? = parseSettingInteger(durationInput.text, numberFormat)?.takeIf { it in 1..60 }

    val errorText = if (validBlockMinutes() == null) {
        stringResource(R.string.mjpeg_pref_access_pin_attempt_limit_error)
    } else null

    SettingEditor(
        title = stringResource(LimitPinAttemptsSearch.info.titleRes),
        description = stringResource(LimitPinAttemptsSearch.info.summaryRes),
        onDismiss = {
            val minutes = validBlockMinutes()
            if (canEditStreamSetup && minutes != null && minutes != initialBlockMinutes && minutes != blockMinutes) {
                onAccessChange { copy(blockMinutes = minutes) }
            }
            onDismiss()
        },
    ) {
        SettingNote(
            stringResource(
                R.string.mjpeg_pref_access_pin_attempt_limit_default,
                stringResource(if (AccessSettings.DEFAULT_LIMIT_WRONG_PINS) R.string.mjpeg_pref_value_on else R.string.mjpeg_pref_value_off),
                numberFormat.format(AccessSettings.DEFAULT_BLOCK_MINUTES),
            ),
        )
        val focusManager = LocalFocusManager.current
        OutlinedTextField(
            value = durationInput,
            onValueChange = { next ->
                if (!canEditStreamSetup) return@OutlinedTextField
                if (next.text != durationInput.text && next.text.any { !it.isDigit() }) return@OutlinedTextField

                durationInput = next
            },
            modifier = Modifier
                .fillMaxWidth()
                .semantics { if (errorText != null) error(errorText) },
            enabled = canEditStreamSetup,
            label = { Text(stringResource(LimitPinAttemptsSearch.durationLabelRes)) },
            singleLine = true,
            isError = errorText != null,
            supportingText = if (errorText != null) {
                { Text(errorText) }
            } else null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
        )
        SettingInfo(stringResource(LimitPinAttemptsSearch.helpRes))
    }
}
