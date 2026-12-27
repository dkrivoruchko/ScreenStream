package io.screenstream.mjpeg.ui.settings.automation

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
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.TextFieldValue
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.StreamBehaviorSettings
import io.screenstream.mjpeg.ui.settings.SettingEditor
import io.screenstream.mjpeg.ui.settings.SettingInfo
import io.screenstream.mjpeg.ui.settings.SettingNote
import io.screenstream.mjpeg.ui.settings.SettingNumberField
import io.screenstream.mjpeg.ui.settings.SettingSearchGroup
import io.screenstream.mjpeg.ui.settings.SettingSearchInfo
import io.screenstream.mjpeg.ui.settings.SettingsValueItem
import io.screenstream.mjpeg.ui.settings.parseSettingInteger
import io.screenstream.mjpeg.ui.settings.rememberEditorNumberFormat
import io.screenstream.mjpeg.ui.settings.rememberSettingOpenerFocus

internal object StopAfterAddressLossSearch {
    val fieldLabelRes: Int = R.string.mjpeg_pref_automation_address_loss_timeout_label
    val helpRes: Int = R.string.mjpeg_pref_automation_address_loss_timeout_help

    val info: SettingSearchInfo = SettingSearchInfo(
        group = SettingSearchGroup.Automation,
        titleRes = R.string.mjpeg_pref_automation_address_loss_timeout,
        summaryRes = R.string.mjpeg_pref_automation_address_loss_timeout_summary,
        extraTermResIds = listOf(fieldLabelRes, helpRes),
    )
}

@Composable
internal fun StopAfterAddressLossSettingItem(
    timeoutSeconds: Int,
    onBehaviorChange: (StreamBehaviorSettings.() -> StreamBehaviorSettings) -> Unit,
) {
    var showEditor by retain { mutableStateOf(false) }
    val openerFocus = rememberSettingOpenerFocus(editorVisible = showEditor)
    val focusManager = LocalFocusManager.current
    val inputModeManager = LocalInputModeManager.current
    SettingsValueItem(
        title = stringResource(StopAfterAddressLossSearch.info.titleRes),
        summary = stringResource(StopAfterAddressLossSearch.info.summaryRes),
        iconRes = R.drawable.mjpeg_icon_timer,
        onClick = {
            // A focused search field can reopen the keyboard when the editor closes.
            if (inputModeManager.inputMode == InputMode.Touch) focusManager.clearFocus()
            showEditor = true
        },
        modifier = Modifier.focusRequester(openerFocus.requester),
        valueContent = {
            Text(
                stringResource(R.string.mjpeg_pref_automation_address_loss_timeout_value, timeoutSeconds),
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.bodyMedium,
            )
        },
    )
    if (showEditor) {
        StopAfterAddressLossEditor(timeoutSeconds, onBehaviorChange) {
            showEditor = false
            openerFocus.markDismissed()
        }
    }
}

@Composable
internal fun StopAfterAddressLossEditor(
    timeoutSeconds: Int,
    onBehaviorChange: (StreamBehaviorSettings.() -> StreamBehaviorSettings) -> Unit,
    onDismiss: () -> Unit,
) {
    val numberFormat = rememberEditorNumberFormat()
    val initialTimeoutSeconds = retain { timeoutSeconds }
    var timeoutInput by retain { mutableStateOf(TextFieldValue(numberFormat.format(initialTimeoutSeconds))) }

    fun validTimeoutSeconds(): Int? = parseSettingInteger(timeoutInput.text, numberFormat)
        ?.takeIf { it in StreamBehaviorSettings.ADDRESS_LOSS_TIMEOUT_SECONDS_RANGE }

    val errorText = if (validTimeoutSeconds() == null) {
        stringResource(R.string.mjpeg_pref_automation_address_loss_timeout_error)
    } else null

    SettingEditor(
        title = stringResource(StopAfterAddressLossSearch.info.titleRes),
        description = stringResource(StopAfterAddressLossSearch.info.summaryRes),
        onDismiss = {
            val seconds = validTimeoutSeconds()
            if (seconds != null && seconds != initialTimeoutSeconds) {
                onBehaviorChange { copy(addressLossTimeoutSeconds = seconds) }
            }
            onDismiss()
        },
    ) {
        SettingNote(
            stringResource(
                R.string.mjpeg_pref_automation_address_loss_timeout_default,
                numberFormat.format(StreamBehaviorSettings.DEFAULT_ADDRESS_LOSS_TIMEOUT_SECONDS),
            ),
        )
        SettingNumberField(
            value = timeoutInput,
            onValueChange = { timeoutInput = it },
            numberFormat = numberFormat,
            label = stringResource(StopAfterAddressLossSearch.fieldLabelRes),
            modifier = Modifier.fillMaxWidth(),
            errorText = errorText,
        )
        SettingInfo(stringResource(StopAfterAddressLossSearch.helpRes))
    }
}
