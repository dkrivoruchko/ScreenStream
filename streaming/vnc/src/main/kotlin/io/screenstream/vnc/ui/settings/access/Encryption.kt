package io.screenstream.vnc.ui.settings.access

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Icon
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import io.screenstream.vnc.R
import io.screenstream.vnc.settings.AccessSettings
import io.screenstream.vnc.ui.settings.SettingEditor
import io.screenstream.vnc.ui.settings.SettingSearchGroup
import io.screenstream.vnc.ui.settings.SettingSearchInfo
import io.screenstream.vnc.ui.settings.SettingsItem
import io.screenstream.vnc.ui.settings.rememberSettingOpenerFocus

internal object EncryptionSearch {
    val encryptionLabelResIds: Map<AccessSettings.Encryption, Int> = mapOf(
        AccessSettings.Encryption.None to R.string.vnc_security_none,
        AccessSettings.Encryption.Tls to R.string.vnc_security_tls,
    )

    val info: SettingSearchInfo = SettingSearchInfo(
        group = SettingSearchGroup.Access,
        titleRes = R.string.vnc_security,
        summaryRes = R.string.vnc_security_summary,
        extraTermResIds = encryptionLabelResIds.values.toList(),
    )
}

@Composable
internal fun EncryptionSettingItem(
    encryption: AccessSettings.Encryption,
    canEditStreamSetup: Boolean,
    onAccessChange: (AccessSettings.() -> AccessSettings) -> Unit,
) {
    var showEditor by retain { mutableStateOf(false) }
    val openerFocus = rememberSettingOpenerFocus(editorVisible = showEditor)
    SettingsItem(
        title = stringResource(EncryptionSearch.info.titleRes),
        summary = stringResource(EncryptionSearch.info.summaryRes),
        iconRes = R.drawable.vnc_icon_access,
        onClick = { showEditor = true },
        modifier = Modifier.focusRequester(openerFocus.requester),
        valueContent = {
            Text(
                stringResource(EncryptionSearch.encryptionLabelResIds.getValue(encryption)),
                color = if (canEditStreamSetup) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        trailingContent = {
            Icon(painterResource(R.drawable.vnc_icon_chevron), contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        },
    )
    if (showEditor) {
        EncryptionEditor(encryption, canEditStreamSetup, onAccessChange) {
            showEditor = false
            openerFocus.markDismissed()
        }
    }
}

@Composable
private fun EncryptionEditor(
    encryption: AccessSettings.Encryption,
    canEditStreamSetup: Boolean,
    onAccessChange: (AccessSettings.() -> AccessSettings) -> Unit,
    onDismiss: () -> Unit,
) {
    val initialEncryption = retain { encryption }
    var selectedEncryption by retain { mutableStateOf(initialEncryption) }

    SettingEditor(
        title = stringResource(EncryptionSearch.info.titleRes),
        description = stringResource(EncryptionSearch.info.summaryRes),
        onDismiss = {
            val selection = selectedEncryption
            if (canEditStreamSetup && selection != initialEncryption && selection != encryption) {
                onAccessChange { copy(encryption = selection) }
            }
            onDismiss()
        },
    ) {
        Text(
            stringResource(
                R.string.vnc_pref_default_value,
                stringResource(EncryptionSearch.encryptionLabelResIds.getValue(AccessSettings.DEFAULT_ENCRYPTION)),
            ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            EncryptionSearch.encryptionLabelResIds.entries.forEachIndexed { index, (option, labelRes) ->
                SegmentedButton(
                    selected = selectedEncryption == option,
                    enabled = canEditStreamSetup,
                    onClick = { if (canEditStreamSetup) selectedEncryption = option },
                    shape = SegmentedButtonDefaults.itemShape(index, EncryptionSearch.encryptionLabelResIds.size),
                    label = { Text(stringResource(labelRes)) },
                )
            }
        }
        if (!canEditStreamSetup) {
            Text(
                stringResource(R.string.vnc_pref_setup_locked),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
