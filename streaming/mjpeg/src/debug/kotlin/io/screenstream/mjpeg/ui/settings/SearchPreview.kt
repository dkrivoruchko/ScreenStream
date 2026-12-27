package io.screenstream.mjpeg.ui.settings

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
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.MjpegSettings
import io.screenstream.mjpeg.settings.WebPageSettings
import io.screenstream.mjpeg.ui.MjpegCompactPreviews
import io.screenstream.mjpeg.ui.MjpegLargeTextPreviews
import io.screenstream.mjpeg.ui.MjpegPreviews
import io.screenstream.mjpeg.ui.PreviewPane
import io.screenstream.mjpeg.ui.PreviewSettings
import io.screenstream.mjpeg.ui.previewSettingsSections
import io.screenstream.mjpeg.ui.settings.connection.HttpPortSearch
import io.screenstream.mjpeg.ui.settings.webpage.StreamNameSearch

@MjpegPreviews
@Composable
private fun SearchHttpPortPreview() {
    PreviewSettingsPane(initialQuery = stringResource(HttpPortSearch.info.titleRes))
}

@MjpegCompactPreviews
@Composable
private fun SearchNoResultsPreview() {
    PreviewSettingsPane(initialQuery = "zzzz")
}

@MjpegLargeTextPreviews
@Composable
private fun SearchEmptyStreamNamePreview() {
    PreviewSettingsPane(
        initialQuery = stringResource(StreamNameSearch.info.titleRes),
        data = MjpegSettings.Data(web = WebPageSettings(title = "", titleEnabled = true)),
    )
}

@Composable
internal fun PreviewSettingsPane(
    data: MjpegSettings.Data = MjpegSettings.Data(web = WebPageSettings()),
    editPolicy: MjpegSettings.EditPolicy = MjpegSettings.EditPolicy.All,
    initiallyExpanded: Set<SettingSearchGroup> = emptySet(),
    initialQuery: String = "",
) {
    PreviewSettings { settings ->
        PreviewPane {
            PreviewSearchableSettings(
                settings = settings,
                editPolicy = editPolicy,
                hidePinOnCapture = editPolicy == MjpegSettings.EditPolicy.LiveOnly && data.access.hidePinOnCaptureStart,
                data = data,
                initiallyExpanded = initiallyExpanded,
                initialQuery = initialQuery,
            )
        }
    }
}

@Composable
internal fun PreviewSearchableSettings(
    settings: MjpegSettings,
    editPolicy: MjpegSettings.EditPolicy,
    hidePinOnCapture: Boolean,
    data: MjpegSettings.Data = MjpegSettings.Data(web = WebPageSettings()),
    initiallyExpanded: Set<SettingSearchGroup> = emptySet(),
    initialQuery: String = "",
) {
    val query = rememberTextFieldState(initialText = initialQuery)
    val matches = rememberMatchingSettings(query.text.toString())
    var expandedGroups by remember { mutableStateOf(initiallyExpanded) }
    SearchSettingsField(query, Modifier.padding(vertical = 4.dp))
    if (matches?.isEmpty() == true) {
        Text(stringResource(R.string.mjpeg_pref_search_no_results), Modifier.padding(16.dp))
    }
    previewSettingsSections(
        settings = settings,
        editPolicy = editPolicy,
        hidePinOnCapture = hidePinOnCapture,
        data = data,
        matches = matches,
        expandedGroups = expandedGroups,
        onExpandedChange = { group, expanded ->
            expandedGroups = if (expanded) expandedGroups + group else expandedGroups - group
        },
    ).forEach { section -> key(section.id) { section.content() } }
}
