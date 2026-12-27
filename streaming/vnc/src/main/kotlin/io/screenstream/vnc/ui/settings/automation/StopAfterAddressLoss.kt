package io.screenstream.vnc.ui.settings.automation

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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.TextFieldValue
import io.screenstream.vnc.R
import io.screenstream.vnc.settings.StreamBehaviorSettings
import io.screenstream.vnc.ui.settings.Setting
import io.screenstream.vnc.ui.settings.SettingEditor
import io.screenstream.vnc.ui.settings.SettingInfo
import io.screenstream.vnc.ui.settings.SettingNote
import io.screenstream.vnc.ui.settings.SettingNumberField
import io.screenstream.vnc.ui.settings.SettingsValueItem
import io.screenstream.vnc.ui.settings.rememberEditorNumberFormat
import io.screenstream.vnc.ui.settings.rememberSettingOpenerFocus

@Composable
internal fun StopAfterAddressLossSettingItem(
    timeoutSeconds: Int,
    onBehaviorChange: (StreamBehaviorSettings.() -> StreamBehaviorSettings) -> Unit,
) {
    var showEditor by retain { mutableStateOf(false) }
    val openerFocus = rememberSettingOpenerFocus(editorVisible = showEditor)
    SettingsValueItem(
        setting = Setting.AddressLossTimeout,
        iconRes = R.drawable.vnc_icon_timer,
        onClick = { showEditor = true },
        modifier = Modifier.focusRequester(openerFocus.requester),
        valueContent = {
            Text(
                stringResource(R.string.vnc_pref_automation_address_loss_timeout_value, timeoutSeconds),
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

    fun validTimeoutSeconds(): Int? = numberFormat.parseInteger(timeoutInput.text)
        ?.takeIf { it in StreamBehaviorSettings.ADDRESS_LOSS_TIMEOUT_SECONDS_RANGE }

    val errorText = if (validTimeoutSeconds() == null) {
        stringResource(R.string.vnc_pref_automation_address_loss_timeout_error)
    } else null

    SettingEditor(
        title = stringResource(Setting.AddressLossTimeout.titleRes),
        description = stringResource(Setting.AddressLossTimeout.summaryRes),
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
                R.string.vnc_pref_automation_address_loss_timeout_default,
                numberFormat.format(StreamBehaviorSettings.DEFAULT_ADDRESS_LOSS_TIMEOUT_SECONDS),
            ),
        )
        SettingNumberField(
            value = timeoutInput,
            onValueChange = { timeoutInput = it },
            numberFormat = numberFormat,
            label = stringResource(R.string.vnc_pref_automation_address_loss_timeout_label),
            modifier = Modifier.fillMaxWidth(),
            errorText = errorText,
        )
        SettingInfo(stringResource(R.string.vnc_pref_automation_address_loss_timeout_help))
    }
}
