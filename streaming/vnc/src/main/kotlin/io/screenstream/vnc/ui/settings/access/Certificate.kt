package io.screenstream.vnc.ui.settings.access

import android.icu.text.DateFormat
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import io.screenstream.core.module.StreamingModule.Ui.ModalHost
import io.screenstream.vnc.R
import io.screenstream.vnc.access.CertificateDetails
import io.screenstream.vnc.ui.rememberCopyToClipboard
import io.screenstream.vnc.ui.settings.Setting
import io.screenstream.vnc.ui.settings.SettingInfo
import io.screenstream.vnc.ui.settings.SettingNote
import io.screenstream.vnc.ui.settings.SettingsItem
import io.screenstream.vnc.ui.settings.rememberSettingOpenerFocus
import java.util.Date

internal enum class CertificateTab(
    @param:StringRes val titleRes: Int,
    @param:StringRes val helpRes: Int,
    @param:StringRes val copyRes: Int,
    @param:StringRes val clipboardLabelRes: Int,
) {
    Fingerprint(
        R.string.vnc_pref_access_certificate_tab_fingerprint, R.string.vnc_pref_access_certificate_fingerprint_help,
        R.string.vnc_pref_access_certificate_copy_fingerprint, R.string.vnc_certificate_fingerprint,
    ),
    PublicKeyPin(
        R.string.vnc_pref_access_certificate_tab_pin, R.string.vnc_pref_access_certificate_pin_help,
        R.string.vnc_pref_access_certificate_copy_pin, R.string.vnc_certificate_pin,
    ),
    Pem(
        R.string.vnc_pref_access_certificate_tab_pem, R.string.vnc_pref_access_certificate_pem_help,
        R.string.vnc_pref_access_certificate_copy_pem, R.string.vnc_certificate_pem,
    ),
}

@Composable
internal fun CertificateSettingItem(
    certificate: CertificateDetails?,
    @StringRes certificateWarning: Int?,
    setupEditable: Boolean,
    onRegenerate: () -> Unit,
) {
    var editing by retain { mutableStateOf(false) }
    val opener = rememberSettingOpenerFocus(editing)
    SettingsItem(
        setting = Setting.Certificate,
        iconRes = R.drawable.vnc_icon_card_membership,
        onClick = { editing = true },
        modifier = Modifier.focusRequester(opener.requester),
        valueContent = {
            if (certificateWarning != null) {
                Text(
                    stringResource(certificateWarning),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        trailingContent = {
            Icon(painterResource(R.drawable.vnc_icon_chevron), contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        },
    )
    if (editing) {
        var tab by retain { mutableStateOf(CertificateTab.Fingerprint) }
        var confirming by remember(certificate, setupEditable) { mutableStateOf(false) }
        CertificateEditor(
            certificate = certificate,
            certificateWarning = certificateWarning,
            setupEditable = setupEditable,
            tab = tab,
            onTabChange = { tab = it },
            confirming = confirming,
            onConfirmingChange = { confirming = it },
            onRegenerate = onRegenerate,
            onDismiss = {
                editing = false
                opener.markDismissed()
            },
        )
    }
}

@Composable
internal fun CertificateEditor(
    certificate: CertificateDetails?,
    @StringRes certificateWarning: Int?,
    setupEditable: Boolean,
    tab: CertificateTab,
    onTabChange: (CertificateTab) -> Unit,
    confirming: Boolean,
    onConfirmingChange: (Boolean) -> Unit,
    onRegenerate: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scroll = rememberScrollState()
    ModalHost.current.Modal(title = stringResource(Setting.Certificate.titleRes), onDismissRequest = onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(scroll),
        ) {
            if (certificate != null) CertificateTabs(tab, onTabChange)
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (certificateWarning != null) {
                    Text(
                        stringResource(certificateWarning),
                        color = MaterialTheme.colorScheme.error,
                    )
                } else if (certificate == null) {
                    SettingNote(stringResource(R.string.vnc_value_unavailable))
                }
                if (certificate != null) {
                    key(tab, certificate) { CertificateField(tab, certificate) }
                    CertificateValidity(certificate)
                    HorizontalDivider()
                }
                CertificateActions(setupEditable, confirming, onConfirmingChange, onRegenerate)
            }
        }
    }
}

@Composable
private fun CertificateTabs(selected: CertificateTab, onTabChange: (CertificateTab) -> Unit) {
    val labels = CertificateTab.entries.map { stringResource(it.titleRes) }
    val style = MaterialTheme.typography.labelLarge
    val measurer = rememberTextMeasurer()
    val widestLabel = labels.maxOf { measurer.measure(it, style, softWrap = false).size.width }
    val minTabWidth = with(LocalDensity.current) { widestLabel.toDp() } + 8.dp
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val scrollable = maxWidth / labels.size < minTabWidth
        val tabs: @Composable () -> Unit = {
            for (option in CertificateTab.entries) {
                Tab(
                    selected = selected == option,
                    onClick = { onTabChange(option) },
                    modifier = Modifier.heightIn(min = 48.dp),
                    selectedContentColor = MaterialTheme.colorScheme.primary,
                    unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                ) {
                    Text(
                        labels[option.ordinal],
                        Modifier.padding(horizontal = if (scrollable) 16.dp else 4.dp, vertical = 8.dp),
                        textAlign = TextAlign.Center,
                        style = style,
                    )
                }
            }
        }
        if (scrollable) {
            PrimaryScrollableTabRow(selected.ordinal, containerColor = Color.Transparent, edgePadding = 0.dp, tabs = tabs)
        } else {
            PrimaryTabRow(selected.ordinal, containerColor = Color.Transparent, tabs = tabs)
        }
    }
}

@Composable
private fun CertificateField(tab: CertificateTab, certificate: CertificateDetails) {
    val value = when (tab) {
        CertificateTab.Fingerprint -> certificate.fingerprint
        CertificateTab.PublicKeyPin -> certificate.publicKeyPin
        CertificateTab.Pem -> certificate.pem
    }
    Text(
        stringResource(tab.helpRes),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium,
    )
    Column {
        Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = MaterialTheme.shapes.large) {
            val style = if (tab == CertificateTab.Pem) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyLarge
            // Wrap between bytes without adding separators to the spoken or copied fingerprint.
            Text(
                text = if (tab == CertificateTab.Fingerprint) value.replace(":", ":\u200B") else value,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
                    .clearAndSetSemantics { text = AnnotatedString(value) },
                style = style.copy(textDirection = TextDirection.Ltr),
                fontFamily = FontFamily.Monospace,
            )
        }
        val copy = rememberCopyToClipboard()
        val label = stringResource(tab.clipboardLabelRes)
        TextButton(onClick = { copy(value, label) }) {
            Icon(painterResource(R.drawable.vnc_icon_copy), contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
            Text(stringResource(tab.copyRes))
        }
    }
}

@Composable
private fun CertificateValidity(certificate: CertificateDetails) {
    val locale = LocalConfiguration.current.locales[0]
    val format = remember(locale) { DateFormat.getInstanceForSkeleton("yMMMdjmz", locale) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        ValidityDate(stringResource(R.string.vnc_pref_access_certificate_valid_from), format.format(Date(certificate.notBeforeMillis)))
        ValidityDate(stringResource(R.string.vnc_pref_access_certificate_valid_until), format.format(Date(certificate.notAfterMillis)))
    }
}

@Composable
private fun ValidityDate(label: String, date: String) {
    Row(
        Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(label, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        Text(date, Modifier.weight(3f), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun CertificateActions(
    setupEditable: Boolean,
    confirming: Boolean,
    onConfirmingChange: (Boolean) -> Unit,
    onRegenerate: () -> Unit,
) {
    if (setupEditable && confirming) {
        SettingInfo(stringResource(R.string.vnc_pref_access_certificate_replace_warning), iconRes = R.drawable.vnc_icon_warning)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { onConfirmingChange(false) }) { Text(stringResource(R.string.vnc_cancel)) }
            Button(
                onClick = {
                    onConfirmingChange(false)
                    onRegenerate()
                },
                shapes = ButtonDefaults.shapes(),
            ) { Text(stringResource(R.string.vnc_pref_access_certificate_replace)) }
        }
    } else {
        FilledTonalButton(onClick = { onConfirmingChange(true) }, enabled = setupEditable, shapes = ButtonDefaults.shapes()) {
            Text(stringResource(R.string.vnc_pref_access_certificate_regenerate))
        }
    }
}
