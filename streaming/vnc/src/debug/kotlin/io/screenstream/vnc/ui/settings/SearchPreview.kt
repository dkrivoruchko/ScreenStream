package io.screenstream.vnc.ui.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.screenstream.core.module.StreamingModule
import io.screenstream.vnc.R
import io.screenstream.vnc.access.CertificateDetails
import io.screenstream.vnc.settings.VncSettings
import io.screenstream.vnc.ui.PreviewPane
import io.screenstream.vnc.ui.VncCompactPreviews
import io.screenstream.vnc.ui.VncLargeTextPreviews
import io.screenstream.vnc.ui.VncPreviews
import io.screenstream.vnc.ui.previewCertificate
import io.screenstream.vnc.ui.previewSettings

@VncPreviews
@Composable
private fun VncSettingsPaneSearchPortPreview() {
    PreviewSettingsPane(initialQuery = stringResource(Setting.Port.titleRes))
}

@VncCompactPreviews
@Composable
private fun VncSettingsPaneSearchNoResultsPreview() {
    PreviewSettingsPane(initialQuery = "zzzz")
}

@VncLargeTextPreviews
@Composable
private fun VncSettingsPaneSearchEmptyStreamNamePreview() {
    PreviewSettingsPane(
        settings = previewSettings.copy(name = ""),
        initialQuery = stringResource(Setting.StreamName.titleRes),
    )
}

// VncContent owns its query and starts with every settings group collapsed.
@Composable
internal fun PreviewSettingsPane(
    settings: VncSettings.Data = previewSettings,
    setupEditable: Boolean = true,
    attempt: StreamingModule.CaptureAttemptId? = null,
    certificate: CertificateDetails? = previewCertificate,
    @StringRes certificateWarning: Int? = null,
    initiallyExpanded: Set<SettingGroup> = emptySet(),
    initialQuery: String = "",
) {
    PreviewPane {
        val query = rememberTextFieldState(initialText = initialQuery)
        val matches = rememberMatchingSettings(query.text.toString())
        var expandedGroups by remember { mutableStateOf(initiallyExpanded) }
        SearchSettingsField(query, Modifier.padding(vertical = 4.dp))
        if (matches?.isEmpty() == true) {
            Text(stringResource(R.string.vnc_pref_search_no_results), Modifier.padding(16.dp))
        }
        for (group in SettingGroup.entries) {
            if (matches?.none { it.group == group } == true) continue
            key(group) {
                SettingsGroup(
                    group = group,
                    settings = settings,
                    setupEditable = setupEditable,
                    attempt = attempt,
                    certificate = certificate,
                    certificateWarning = certificateWarning,
                    visibleSettings = matches,
                    expanded = group in expandedGroups,
                    onExpandedChange = { expanded ->
                        expandedGroups = if (expanded) expandedGroups + group else expandedGroups - group
                    },
                    submit = { _, _ -> },
                )
            }
        }
    }
}
