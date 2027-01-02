package io.screenstream.vnc.ui

import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.computedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModule.Ui.Section
import io.screenstream.core.module.StreamingModule.Ui.Section.Role
import io.screenstream.vnc.R
import io.screenstream.vnc.ui.UiController.Action
import io.screenstream.vnc.ui.main.StreamAddressesContent
import io.screenstream.vnc.ui.main.StreamStatisticsContent
import io.screenstream.vnc.ui.settings.SearchSettingsField
import io.screenstream.vnc.ui.settings.SettingGroup
import io.screenstream.vnc.ui.settings.SettingsGroup
import io.screenstream.vnc.ui.settings.rememberMatchingSettings
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

@Composable
internal fun VncContent(controller: UiController, layout: @Composable (StreamingModule.Ui) -> Unit) {
    val uiState = controller.state.collectAsStateWithLifecycle()
    // Keep periodic statistics updates local to the statistics section.
    val statisticsState = remember(uiState) { computedStateOf { uiState.value.statistics } }
    val settingsData by remember(uiState) { computedStateOf { uiState.value.settings } }
    val discovering by remember(uiState) { computedStateOf { uiState.value.discovering } }
    val stopSeconds by remember(uiState) { computedStateOf { uiState.value.stopSeconds } }
    val addresses by remember(uiState) { computedStateOf { uiState.value.addresses } }
    val attempt by remember(uiState) { computedStateOf { uiState.value.attempt } }
    val certificate by remember(uiState) { computedStateOf { uiState.value.certificate } }
    val certificateWarning by remember(uiState) { computedStateOf { uiState.value.certificateWarning } }
    val suspensionProblem by remember(uiState) { computedStateOf { uiState.value.suspensionProblem } }
    val setupEditable by remember(uiState) { computedStateOf { uiState.value.setupEditable } }
    val captureAction by remember(uiState) { computedStateOf { uiState.value.action } }

    val locale = LocalConfiguration.current.locales[0]
    val query = key(locale) { rememberTextFieldState() }
    val matches = rememberMatchingSettings(query.text.toString())
    var addressesExpanded by retain { mutableStateOf(true) }
    var statisticsExpanded by retain { mutableStateOf(false) }
    var expandedGroups by retain(locale) { mutableStateOf(emptySet<SettingGroup>()) }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    fun submit(@StringRes errorMessageRes: Int, edit: suspend UiController.() -> Boolean) {
        // Enqueue in input order before a sheet dismissal can dispose the editor.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (!controller.edit()) Toast.makeText(context, errorMessageRes, Toast.LENGTH_SHORT).show()
        }
    }

    val uiSections = buildList {
        val settings = settingsData
        if (settings == null) {
            add(Section("loading", Role.Overview) {
                Text(stringResource(R.string.vnc_server_pending), Modifier.padding(16.dp))
            })
            return@buildList
        }
        suspensionProblem?.let { problem ->
            add(Section("suspension", Role.Overview) { SuspensionMessage(problem) })
        }
        add(Section("addresses", Role.Overview) {
            StreamAddressesContent(
                addresses = addresses,
                discovering = discovering,
                access = settings.access,
                attempt = attempt,
                certificateWarning = certificateWarning,
                certificate = certificate,
                expanded = addressesExpanded,
                onExpandedChange = { addressesExpanded = it },
                onRetry = controller::retryListener,
            )
        })
        add(Section("statistics", Role.Overview) {
            StreamStatisticsContent(
                statisticsState = statisticsState,
                expanded = statisticsExpanded,
                onExpandedChange = { statisticsExpanded = it },
            )
        })
        add(Section("settings-search", Role.SettingsSearch) {
            SearchSettingsField(query, Modifier.padding(vertical = 4.dp))
        })
        if (matches?.isEmpty() == true) {
            add(Section("settings-search-empty", Role.Settings) {
                Text(stringResource(R.string.vnc_pref_search_no_results), Modifier.padding(16.dp))
            })
        }
        for (group in SettingGroup.entries) {
            if (matches?.none { it.group == group } == true) continue
            add(Section("settings-${group.name.lowercase()}", Role.Settings) {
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
                    submit = ::submit,
                )
            })
        }
    }
    layout(object : StreamingModule.Ui {
        override val sections: List<Section> = uiSections

        @Composable
        override fun CaptureActionButton(allowStart: Boolean, modifier: Modifier) {
            val displayedAction = if (!allowStart && captureAction is Action.Start) Action.Start(enabled = false) else captureAction
            // Cancel an in-flight press before it can trigger a different action.
            key(displayedAction) {
                CaptureButton(
                    action = displayedAction,
                    stopSeconds = stopSeconds,
                    onClick = {
                        if (controller.state.value.action != displayedAction) return@CaptureButton
                        when (displayedAction) {
                            is Action.Start -> if (allowStart && displayedAction.enabled) controller.start()
                            Action.Busy -> Unit
                            is Action.Stop -> controller.stop(displayedAction.attempt)
                        }
                    },
                    modifier = modifier,
                )
            }
        }
    })
}

@Composable
private fun SuspensionMessage(problem: ScreenCaptureProblem) {
    val dark = isSystemInDarkTheme()
    val colors = MaterialTheme.colorScheme
    val (messageRes, reasonRes) = when (problem) {
        ScreenCaptureProblem.InvalidRequest ->
            R.string.vnc_error_suspension_invalid_request to R.string.vnc_suspension_invalid_request

        ScreenCaptureProblem.CaptureUnavailable ->
            R.string.vnc_error_suspension_unavailable to R.string.vnc_suspension_unavailable

        ScreenCaptureProblem.ResourceExhausted ->
            R.string.vnc_error_suspension_resources to R.string.vnc_suspension_resources

        ScreenCaptureProblem.InternalFailure, ScreenCaptureProblem.UnsupportedColorSpace, ScreenCaptureProblem.VirtualDisplayUnavailable ->
            error("Unexpected suspension problem: $problem")
    }
    val message = stringResource(messageRes)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = if (dark) colors.secondaryContainer else colors.errorContainer,
        contentColor = if (dark) colors.onSecondaryContainer else colors.onErrorContainer,
    ) {
        Row(
            modifier = Modifier
                .padding(16.dp)
                .clearAndSetSemantics { text = AnnotatedString(message) },
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(R.drawable.vnc_icon_warning), contentDescription = null, modifier = Modifier.size(24.dp))
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.vnc_suspension_title), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(reasonRes), style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun CaptureButton(action: Action, stopSeconds: Int?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Button(
        onClick = onClick,
        enabled = when (action) {
            is Action.Start -> action.enabled
            Action.Busy -> false
            is Action.Stop -> true
        },
        modifier = modifier.heightIn(min = 48.dp),
    ) {
        if (action == Action.Busy) {
            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
        } else {
            val start = action is Action.Start
            Icon(painterResource(if (start) R.drawable.vnc_icon_play_arrow else R.drawable.vnc_icon_stop), contentDescription = null)
            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
            val label = stringResource(if (start) R.string.vnc_stream_start_capture else R.string.vnc_stream_stop_capture)
            val text = if (!start && stopSeconds != null) stringResource(R.string.vnc_stream_stop_countdown, stopSeconds) else label
            // Keep the spoken action stable as the visible countdown ticks.
            Text(text, modifier = Modifier.clearAndSetSemantics { contentDescription = label }, fontSize = 18.sp)
        }
    }
}
