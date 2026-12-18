package io.screenstream.mjpeg.ui.settings.access

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.AccessSettings
import io.screenstream.mjpeg.ui.settings.SettingEditor
import io.screenstream.mjpeg.ui.settings.SettingInfo
import io.screenstream.mjpeg.ui.settings.SettingNote
import io.screenstream.mjpeg.ui.settings.SettingSearchGroup
import io.screenstream.mjpeg.ui.settings.SettingSearchInfo
import io.screenstream.mjpeg.ui.settings.SettingTrailingSwitch
import io.screenstream.mjpeg.ui.settings.SettingsItem
import io.screenstream.mjpeg.ui.settings.rememberSettingOpenerFocus

internal object PinProtectionSearch {
    val policyLabelRes: Int = R.string.mjpeg_pref_access_policy_label
    val policyHelpRes: Int = R.string.mjpeg_pref_access_policy_help
    val policyLabelResIds: Map<AccessSettings.PinPolicy, Int> = mapOf(
        AccessSettings.PinPolicy.NewOnModuleStart to R.string.mjpeg_pref_access_policy_new_on_module_start,
        AccessSettings.PinPolicy.Permanent to R.string.mjpeg_pref_access_policy_permanent,
    )

    val info: SettingSearchInfo = SettingSearchInfo(
        group = SettingSearchGroup.Access,
        titleRes = R.string.mjpeg_pref_access_protection,
        summaryRes = R.string.mjpeg_pref_access_protection_summary,
        extraTermResIds = listOf(policyLabelRes, policyHelpRes) + policyLabelResIds.values,
    )
}

@Composable
internal fun PinProtectionSettingItem(
    pinEnabled: Boolean,
    pinPolicy: AccessSettings.PinPolicy,
    canEditStreamSetup: Boolean,
    onAccessChange: (AccessSettings.() -> AccessSettings) -> Unit,
) {
    var showEditor by retain { mutableStateOf(false) }
    val openerFocus = rememberSettingOpenerFocus(editorVisible = showEditor)
    val title = stringResource(PinProtectionSearch.info.titleRes)
    val summary = stringResource(PinProtectionSearch.info.summaryRes)
    SettingsItem(
        title = title,
        summary = summary,
        iconRes = R.drawable.mjpeg_icon_pin,
        onClick = { showEditor = true },
        modifier = Modifier.focusRequester(openerFocus.requester),
        valueContent = {
            Text(
                stringResource(PinProtectionSearch.policyLabelResIds.getValue(pinPolicy)),
                color = if (canEditStreamSetup) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        trailingContent = {
            SettingTrailingSwitch(
                checked = pinEnabled,
                label = title,
                enabled = canEditStreamSetup,
                onToggle = { onAccessChange { copy(pinEnabled = !this.pinEnabled) } },
            )
        },
    )
    if (!showEditor) return

    val initialPinPolicy = retain { pinPolicy }
    var selectedPinPolicy by retain { mutableStateOf(initialPinPolicy) }

    SettingEditor(
        title = title,
        description = summary,
        onDismiss = {
            if (canEditStreamSetup && selectedPinPolicy != initialPinPolicy && selectedPinPolicy != pinPolicy) {
                val policy = selectedPinPolicy
                onAccessChange { copy(pinPolicy = policy) }
            }
            showEditor = false
            openerFocus.markDismissed()
        },
    ) {
        SettingNote(
            stringResource(
                R.string.mjpeg_pref_access_protection_default,
                stringResource(if (AccessSettings.DEFAULT_PIN_ENABLED) R.string.mjpeg_pref_value_on else R.string.mjpeg_pref_value_off),
                stringResource(PinProtectionSearch.policyLabelResIds.getValue(AccessSettings.DEFAULT_PIN_POLICY)),
            ),
        )
        Text(stringResource(PinProtectionSearch.policyLabelRes), style = MaterialTheme.typography.labelLarge)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            PinProtectionSearch.policyLabelResIds.entries.forEachIndexed { index, (policy, labelRes) ->
                SegmentedButton(
                    selected = selectedPinPolicy == policy,
                    enabled = canEditStreamSetup,
                    onClick = { if (canEditStreamSetup) selectedPinPolicy = policy },
                    shape = SegmentedButtonDefaults.itemShape(index, PinProtectionSearch.policyLabelResIds.size),
                    label = { Text(stringResource(labelRes)) },
                )
            }
        }
        SettingInfo(stringResource(PinProtectionSearch.policyHelpRes))
        if (!canEditStreamSetup) {
            SettingNote(stringResource(R.string.mjpeg_pref_setup_locked))
        }
    }
}
