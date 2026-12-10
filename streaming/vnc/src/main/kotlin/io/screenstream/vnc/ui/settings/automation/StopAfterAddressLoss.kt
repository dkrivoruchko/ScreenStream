package io.screenstream.vnc.ui.settings.automation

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
import io.screenstream.vnc.settings.AutomationSettings
import io.screenstream.vnc.ui.settings.SettingEditor
import io.screenstream.vnc.ui.settings.SettingInfo
import io.screenstream.vnc.ui.settings.SettingNumberField
import io.screenstream.vnc.ui.settings.SettingSearchGroup
import io.screenstream.vnc.ui.settings.SettingSearchInfo
import io.screenstream.vnc.ui.settings.SettingsItem
import io.screenstream.vnc.ui.settings.parseSettingInteger
import io.screenstream.vnc.ui.settings.rememberSettingNumberFormat
import io.screenstream.vnc.ui.settings.rememberSettingOpenerFocus

internal object StopAfterAddressLossSearch {
    val fieldLabelRes: Int = R.string.vnc_pref_automation_address_loss_timeout_label

    val info: SettingSearchInfo = SettingSearchInfo(
        group = SettingSearchGroup.Automation,
        titleRes = R.string.vnc_pref_automation_address_loss_timeout,
        summaryRes = R.string.vnc_pref_automation_address_loss_timeout_summary,
        extraTermResIds = listOf(fieldLabelRes),
    )
}

@Composable
internal fun StopAfterAddressLossSettingItem(
    timeoutSeconds: Int,
    onAutomationChange: (AutomationSettings.() -> AutomationSettings) -> Unit,
) {
    var showEditor by retain { mutableStateOf(false) }
    val openerFocus = rememberSettingOpenerFocus(editorVisible = showEditor)
    SettingsItem(
        title = stringResource(StopAfterAddressLossSearch.info.titleRes),
        summary = stringResource(StopAfterAddressLossSearch.info.summaryRes),
        iconRes = R.drawable.vnc_icon_timer,
        onClick = { showEditor = true },
        modifier = Modifier.focusRequester(openerFocus.requester),
        trailingContent = {
            Text(
                stringResource(R.string.vnc_pref_automation_address_loss_timeout_value, timeoutSeconds),
                Modifier.widthIn(max = 128.dp),
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.bodyMedium,
            )
        },
    )
    if (showEditor) {
        StopAfterAddressLossEditor(timeoutSeconds, onAutomationChange) {
            showEditor = false
            openerFocus.markDismissed()
        }
    }
}

@Composable
private fun StopAfterAddressLossEditor(
    timeoutSeconds: Int,
    onAutomationChange: (AutomationSettings.() -> AutomationSettings) -> Unit,
    onDismiss: () -> Unit,
) {
    val currentLocale = LocalConfiguration.current.locales[0]
    val inputLocale = retain { currentLocale }
    val numberFormat = rememberSettingNumberFormat(inputLocale)
    val initialTimeoutSeconds = retain { timeoutSeconds }
    var timeoutInput by retain { mutableStateOf(TextFieldValue(numberFormat.format(initialTimeoutSeconds))) }
    val errorText = if (parseSettingInteger(timeoutInput.text, numberFormat) !in AutomationSettings.STOP_AFTER_NETWORK_LOSS_SECONDS_RANGE) {
        stringResource(R.string.vnc_pref_automation_address_loss_timeout_error)
    } else null

    SettingEditor(
        title = stringResource(StopAfterAddressLossSearch.info.titleRes),
        description = stringResource(StopAfterAddressLossSearch.info.summaryRes),
        onDismiss = {
            val seconds = parseSettingInteger(timeoutInput.text, numberFormat)?.takeIf { it in AutomationSettings.STOP_AFTER_NETWORK_LOSS_SECONDS_RANGE }
            if (seconds != null && seconds != initialTimeoutSeconds) {
                onAutomationChange { copy(stopAfterNetworkLossSeconds = seconds) }
            }
            onDismiss()
        },
    ) {
        Text(
            stringResource(
                R.string.vnc_pref_automation_address_loss_timeout_default,
                numberFormat.format(AutomationSettings.DEFAULT_STOP_AFTER_NETWORK_LOSS_SECONDS),
            ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        SettingNumberField(
            value = timeoutInput,
            onValueChange = { timeoutInput = it },
            inputLocale = inputLocale,
            label = stringResource(StopAfterAddressLossSearch.fieldLabelRes),
            modifier = Modifier.fillMaxWidth(),
            errorText = errorText,
        )
        SettingInfo(stringResource(R.string.vnc_pref_automation_address_loss_timeout_help))
    }
}
