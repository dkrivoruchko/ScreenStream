package io.screenstream.vnc.ui.settings.access

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.screenstream.vnc.R
import io.screenstream.vnc.settings.AccessSettings
import io.screenstream.vnc.ui.settings.SettingEditor
import io.screenstream.vnc.ui.settings.SettingInfo
import io.screenstream.vnc.ui.settings.SettingSearchGroup
import io.screenstream.vnc.ui.settings.SettingSearchInfo
import io.screenstream.vnc.ui.settings.SettingSwitch
import io.screenstream.vnc.ui.settings.SettingsItem
import io.screenstream.vnc.ui.settings.rememberSettingOpenerFocus

internal object PasswordProtectionSearch {
    val policyLabelRes: Int = R.string.vnc_pref_access_policy_label
    val policyHelpRes: Int = R.string.vnc_pref_access_policy_help
    val policyLabelResIds: Map<AccessSettings.PasswordPolicy, Int> = mapOf(
        AccessSettings.PasswordPolicy.NewOnModuleOpen to R.string.vnc_pref_access_policy_new_on_module_start,
        AccessSettings.PasswordPolicy.Permanent to R.string.vnc_pref_access_policy_permanent,
    )

    val info: SettingSearchInfo = SettingSearchInfo(
        group = SettingSearchGroup.Access,
        titleRes = R.string.vnc_pref_access_protection,
        summaryRes = R.string.vnc_pref_access_protection_summary,
        extraTermResIds = listOf(policyLabelRes, policyHelpRes) + policyLabelResIds.values,
    )
}

@Composable
internal fun PasswordProtectionSettingItem(
    passwordEnabled: Boolean,
    passwordPolicy: AccessSettings.PasswordPolicy,
    canEditStreamSetup: Boolean,
    onAccessChange: (AccessSettings.() -> AccessSettings) -> Unit,
) {
    var showEditor by retain { mutableStateOf(false) }
    val openerFocus = rememberSettingOpenerFocus(editorVisible = showEditor)
    SettingsItem(
        title = stringResource(PasswordProtectionSearch.info.titleRes),
        summary = stringResource(PasswordProtectionSearch.info.summaryRes),
        iconRes = R.drawable.vnc_icon_pin,
        onClick = { showEditor = true },
        modifier = Modifier.focusRequester(openerFocus.requester),
        valueContent = {
            Text(
                stringResource(PasswordProtectionSearch.policyLabelResIds.getValue(passwordPolicy)),
                color = if (canEditStreamSetup) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        trailingContent = {
            val switchInteractions = remember { MutableInteractionSource() }
            val enabledLabel = stringResource(PasswordProtectionSearch.info.titleRes)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    painterResource(R.drawable.vnc_icon_chevron),
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                VerticalDivider(Modifier.height(32.dp))
                Box(
                    modifier = Modifier
                        .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                        .toggleable(
                            value = passwordEnabled,
                            enabled = canEditStreamSetup,
                            role = Role.Switch,
                            interactionSource = switchInteractions,
                            indication = null,
                            onValueChange = { if (canEditStreamSetup) onAccessChange { copy(passwordEnabled = !this.passwordEnabled) } },
                        )
                        .semantics { contentDescription = enabledLabel },
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    SettingSwitch(
                        checked = passwordEnabled,
                        enabled = canEditStreamSetup,
                        interactionSource = switchInteractions,
                        compact = true,
                    )
                }
            }
        },
    )
    if (showEditor) {
        PasswordProtectionEditor(passwordPolicy, canEditStreamSetup, onAccessChange) {
            showEditor = false
            openerFocus.markDismissed()
        }
    }
}

@Composable
private fun PasswordProtectionEditor(
    passwordPolicy: AccessSettings.PasswordPolicy,
    canEditStreamSetup: Boolean,
    onAccessChange: (AccessSettings.() -> AccessSettings) -> Unit,
    onDismiss: () -> Unit,
) {
    val initialPasswordPolicy = retain { passwordPolicy }
    var selectedPasswordPolicy by retain { mutableStateOf(initialPasswordPolicy) }

    SettingEditor(
        title = stringResource(PasswordProtectionSearch.info.titleRes),
        description = stringResource(PasswordProtectionSearch.info.summaryRes),
        onDismiss = {
            val policy = selectedPasswordPolicy
            if (canEditStreamSetup && policy != initialPasswordPolicy && policy != passwordPolicy) {
                onAccessChange { withPasswordPolicy(policy) }
            }
            onDismiss()
        },
    ) {
        Text(
            stringResource(
                R.string.vnc_pref_access_protection_default,
                stringResource(if (AccessSettings.DEFAULT_PASSWORD_ENABLED) R.string.vnc_pref_value_on else R.string.vnc_pref_value_off),
                stringResource(PasswordProtectionSearch.policyLabelResIds.getValue(AccessSettings.DEFAULT_PASSWORD_POLICY)),
            ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        Text(stringResource(PasswordProtectionSearch.policyLabelRes), style = MaterialTheme.typography.labelLarge)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            PasswordProtectionSearch.policyLabelResIds.entries.forEachIndexed { index, (policy, labelRes) ->
                SegmentedButton(
                    selected = selectedPasswordPolicy == policy,
                    enabled = canEditStreamSetup,
                    onClick = { if (canEditStreamSetup) selectedPasswordPolicy = policy },
                    shape = SegmentedButtonDefaults.itemShape(index, PasswordProtectionSearch.policyLabelResIds.size),
                    label = { Text(stringResource(labelRes)) },
                )
            }
        }
        SettingInfo(stringResource(PasswordProtectionSearch.policyHelpRes))
        if (!canEditStreamSetup) {
            Text(
                stringResource(R.string.vnc_pref_setup_locked),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
