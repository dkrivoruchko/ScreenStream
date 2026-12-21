package io.screenstream.vnc.ui.main

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import io.screenstream.core.module.StreamingModule
import io.screenstream.vnc.R
import io.screenstream.vnc.access.CertificateDetails
import io.screenstream.vnc.settings.AccessProfile
import io.screenstream.vnc.settings.AccessSettings
import io.screenstream.vnc.ui.rememberCopyToClipboard
import io.screenstream.vnc.ui.settings.access.labelRes

@Composable
internal fun StreamAccess(
    access: AccessSettings,
    attempt: StreamingModule.CaptureAttemptId?,
    @StringRes certificateWarning: Int?,
    certificate: CertificateDetails?,
    showAccessHint: Boolean,
) {
    val hide = access.hidePasswordOnCaptureStart
    // Recreate the button too, so a Hide press in progress cannot reveal a new credential.
    key(access.profile, access.active.password, hide, attempt.takeIf { hide }) {
        var revealed by remember { mutableStateOf(false) }
        StreamAccessContent(
            access = access,
            certificateWarning = certificateWarning,
            certificate = certificate,
            showAccessHint = showAccessHint,
            revealed = revealed,
            onToggleVisibility = { revealed = !revealed },
        )
    }
}

@Composable
internal fun StreamAccessContent(
    access: AccessSettings,
    @StringRes certificateWarning: Int?,
    certificate: CertificateDetails?,
    showAccessHint: Boolean,
    revealed: Boolean,
    onToggleVisibility: () -> Unit,
) {
    val useTls = access.profile == AccessProfile.X509Plain
    val password = access.active.password
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(start = 16.dp, top = 8.dp, end = 8.dp, bottom = 8.dp),
    ) {
        Text(
            text = stringResource(access.profile.labelRes),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (useTls) {
            CredentialRow(
                label = stringResource(R.string.vnc_stream_username_label),
                value = AccessSettings.USERNAME,
                modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
            ) {
                AccessCopyButton(
                    value = AccessSettings.USERNAME,
                    label = stringResource(R.string.vnc_username),
                )
            }
        }
        if (password == null) {
            Text(stringResource(R.string.vnc_stream_password_unavailable), color = MaterialTheme.colorScheme.error)
        } else {
            val action = stringResource(if (revealed) R.string.vnc_password_hide_description else R.string.vnc_password_show_description)
            CredentialRow(
                label = stringResource(R.string.vnc_stream_password_label),
                value = if (revealed) password.value else stringResource(R.string.vnc_password_mask),
                description = if (revealed) password.value.toList().joinToString(" ") else stringResource(R.string.vnc_stream_password_hidden),
            ) {
                TextButton(
                    onClick = onToggleVisibility,
                    modifier = Modifier.semantics { contentDescription = action },
                ) {
                    Text(stringResource(if (revealed) R.string.vnc_password_hide_label else R.string.vnc_password_show_label))
                }
                AccessCopyButton(
                    value = password.value,
                    label = stringResource(R.string.vnc_password),
                    sensitive = true,
                    description = stringResource(R.string.vnc_stream_password_copy_description),
                )
            }
        }
        if (useTls) {
            if (certificateWarning != null) {
                Text(
                    stringResource(certificateWarning),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
                return@Column
            }
            if (certificate != null) {
                CertificateFingerprint(certificate.fingerprint)
            } else {
                Text(stringResource(R.string.vnc_server_pending), style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (showAccessHint && password != null) {
            Text(
                text = stringResource(if (useTls) R.string.vnc_stream_access_hint_tls else R.string.vnc_stream_access_hint),
                modifier = if (useTls) Modifier.padding(top = 8.dp) else Modifier,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun CredentialRow(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    description: String = value,
    actions: @Composable () -> Unit,
) {
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = value,
                modifier = Modifier.clearAndSetSemantics { contentDescription = description },
                color = MaterialTheme.colorScheme.primary,
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.titleMedium.copy(textDirection = TextDirection.Ltr),
            )
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            actions()
        }
    }
}

@Composable
private fun CertificateFingerprint(fingerprint: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = stringResource(R.string.vnc_stream_fingerprint_label),
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyLarge,
        )
        AccessCopyButton(
            value = fingerprint,
            label = stringResource(R.string.vnc_certificate_fingerprint),
        )
    }
    Text(
        // Allow line breaks between bytes without changing the copied or spoken fingerprint.
        text = fingerprint.replace(":", ":\u200B"),
        modifier = Modifier.clearAndSetSemantics { contentDescription = fingerprint },
        fontFamily = FontFamily.Monospace,
        style = MaterialTheme.typography.labelSmall.copy(textDirection = TextDirection.Ltr),
    )
}

@Composable
private fun AccessCopyButton(
    value: String,
    label: String,
    sensitive: Boolean = false,
    description: String = stringResource(R.string.vnc_copy_description, label),
) {
    val copy = rememberCopyToClipboard(sensitive)
    TextButton(
        onClick = { copy(value, label) },
        modifier = Modifier.semantics { contentDescription = description },
    ) {
        Text(stringResource(R.string.vnc_copy_label))
    }
}
