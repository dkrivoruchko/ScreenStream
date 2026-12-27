package io.screenstream.mjpeg.ui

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
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.computedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModule.Ui.Section
import io.screenstream.core.module.StreamingModule.Ui.Section.Role
import io.screenstream.mjpeg.MjpegCaptureSession
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.MjpegSettings
import io.screenstream.mjpeg.ui.main.StreamAddressesContent
import io.screenstream.mjpeg.ui.main.StreamStatisticsContent
import io.screenstream.mjpeg.ui.settings.SearchSettingsField
import io.screenstream.mjpeg.ui.settings.SettingSearchGroup
import io.screenstream.mjpeg.ui.settings.access.AccessSettingsGroup
import io.screenstream.mjpeg.ui.settings.automation.AutomationSettingsGroup
import io.screenstream.mjpeg.ui.settings.connection.ConnectionSettingsGroup
import io.screenstream.mjpeg.ui.settings.images.ImageSettingsGroup
import io.screenstream.mjpeg.ui.settings.rememberMatchingSettings
import io.screenstream.mjpeg.ui.settings.webpage.WebPageSettingsGroup

@Composable
internal fun MjpegContent(
    uiController: UiController,
    mjpegSettings: MjpegSettings,
    layout: @Composable (StreamingModule.Ui) -> Unit,
) {
    val uiState = uiController.state.collectAsStateWithLifecycle()
    // Observe only the fields needed by each scope.
    val addressServers by remember(uiState) { computedStateOf { uiState.value.addressServers } }
    val appliedPin by remember(uiState) { computedStateOf { uiState.value.appliedPin } }
    val hidePinOnCapture by remember(uiState) { computedStateOf { uiState.value.hidePinOnCapture } }
    val suspensionProblem by remember(uiState) { computedStateOf { uiState.value.suspensionProblem } }
    val editPolicy by remember(uiState) { computedStateOf { uiState.value.editPolicy } }
    val captureAction by remember(uiState) { computedStateOf { uiState.value.action } }
    val isDiscovering by remember(uiState) { computedStateOf { uiState.value.isDiscovering } }
    val remainingSeconds by remember(uiState) { computedStateOf { uiState.value.remainingSeconds } }

    // Compose retained editors in the first restored frame, before the settings flow emits.
    var retainedSettingsWithoutPin by retain { mutableStateOf<MjpegSettings.Data?>(null) }
    val settingsData by mjpegSettings.data.collectAsStateWithLifecycle(initialValue = retainedSettingsWithoutPin)
    SideEffect(settingsData) {
        retainedSettingsWithoutPin = settingsData?.let { it.copy(access = it.access.copy(pin = null)) }
    }

    val locale = LocalConfiguration.current.locales[0]
    val searchQuery = key(locale) { rememberTextFieldState() }
    val matchingSettings = rememberMatchingSettings(searchQuery.text.toString())
    var addressesExpanded by retain { mutableStateOf(true) }
    var statisticsExpanded by retain { mutableStateOf(false) }
    var expandedGroups by retain(locale) { mutableStateOf(emptySet<SettingSearchGroup>()) }

    val uiSections = buildList {
        suspensionProblem?.let { problem ->
            add(Section("suspension", Role.Overview) { SuspensionProblemMessage(problem) })
        }
        add(
            Section("interfaces", Role.Overview) {
                StreamAddressesContent(
                    addressServers = addressServers,
                    isDiscovering = isDiscovering,
                    appliedPin = appliedPin,
                    hidePinOnCapture = hidePinOnCapture,
                    expanded = addressesExpanded,
                    onExpandedChange = { addressesExpanded = it },
                    onRetry = { serverId -> uiController.send(UiController.Command.RetryServer(serverId)) },
                )
            },
        )
        add(
            Section("statistics", Role.Overview) {
                StreamStatisticsContent(
                    uiState = uiState,
                    expanded = statisticsExpanded,
                    onExpandedChange = { statisticsExpanded = it },
                    hasCurrentClients = { uiController.state.value.statistics.clients.isNotEmpty() },
                )
            },
        )
        add(
            Section("settings-search", Role.SettingsSearch) {
                SearchSettingsField(query = searchQuery, modifier = Modifier.padding(vertical = 4.dp))
            },
        )
        settingsData?.let { settings ->
            if (matchingSettings?.isEmpty() == true) {
                add(
                    Section("settings-search-empty", Role.Settings) {
                        Text(stringResource(R.string.mjpeg_pref_search_no_results), Modifier.padding(16.dp))
                    },
                )
            }
            for (group in SettingSearchGroup.entries) {
                if (matchingSettings?.none { it.group == group } == true) continue
                add(
                    Section("settings-${group.name.lowercase()}", Role.Settings) {
                        val expanded = group in expandedGroups
                        val onExpandedChange: (Boolean) -> Unit = { isExpanded ->
                            expandedGroups = if (isExpanded) expandedGroups + group else expandedGroups - group
                        }
                        when (group) {
                            SettingSearchGroup.Image -> ImageSettingsGroup(
                                imageSettings = settings.image,
                                mjpegSettings = mjpegSettings,
                                editPolicy = editPolicy,
                                visibleSettings = matchingSettings,
                                expanded = expanded,
                                onExpandedChange = onExpandedChange,
                            )

                            SettingSearchGroup.Automation -> AutomationSettingsGroup(
                                behaviorSettings = settings.behavior,
                                mjpegSettings = mjpegSettings,
                                visibleSettings = matchingSettings,
                                expanded = expanded,
                                onExpandedChange = onExpandedChange,
                            )

                            SettingSearchGroup.Connection -> ConnectionSettingsGroup(
                                networkSettings = settings.network,
                                mjpegSettings = mjpegSettings,
                                editPolicy = editPolicy,
                                visibleSettings = matchingSettings,
                                expanded = expanded,
                                onExpandedChange = onExpandedChange,
                            )

                            SettingSearchGroup.WebPage -> WebPageSettingsGroup(
                                webPageSettings = settings.web,
                                mjpegSettings = mjpegSettings,
                                visibleSettings = matchingSettings,
                                expanded = expanded,
                                onExpandedChange = onExpandedChange,
                            )

                            SettingSearchGroup.Access -> AccessSettingsGroup(
                                accessSettings = settings.access,
                                mjpegSettings = mjpegSettings,
                                editPolicy = editPolicy,
                                hidePinOnCapture = hidePinOnCapture,
                                visibleSettings = matchingSettings,
                                expanded = expanded,
                                onExpandedChange = onExpandedChange,
                                onAccessSavingChange = { uiController.send(UiController.Command.AccessSaveChanged(it)) },
                            )
                        }
                    },
                )
            }
        }
    }

    layout(
        object : StreamingModule.Ui {
            override val sections: List<Section> = uiSections

            @Composable
            override fun CaptureActionButton(allowStart: Boolean, modifier: Modifier) {
                val currentAction = captureAction
                val displayedAction = when {
                    !allowStart && currentAction is UiController.Action.Start -> UiController.Action.Start(enabled = false)
                    currentAction == UiController.Action.Busy && isDiscovering && addressServers.isEmpty() ->
                        UiController.Action.Start(enabled = false)

                    else -> currentAction
                }
                // Cancel an in-flight press before it can trigger a different action.
                key(displayedAction) {
                    CaptureButton(
                        action = displayedAction,
                        remainingSeconds = remainingSeconds,
                        onClick = {
                            if (uiController.state.value.action != currentAction) return@CaptureButton
                            when (displayedAction) {
                                is UiController.Action.Start -> if (displayedAction.enabled) uiController.send(UiController.Command.Start)
                                UiController.Action.Busy -> Unit
                                is UiController.Action.Stop -> uiController.send(UiController.Command.Stop(displayedAction.attempt))
                            }
                        },
                        modifier = modifier,
                    )
                }
            }
        },
    )
}

@Composable
private fun CaptureButton(action: UiController.Action, remainingSeconds: Int?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Button(
        onClick = onClick,
        enabled = when (action) {
            is UiController.Action.Start -> action.enabled
            UiController.Action.Busy -> false
            is UiController.Action.Stop -> true
        },
        modifier = modifier.heightIn(min = 48.dp),
    ) {
        when (action) {
            is UiController.Action.Start -> {
                Icon(painterResource(R.drawable.mjpeg_icon_play_arrow), contentDescription = null)
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                Text(stringResource(R.string.mjpeg_stream_start_capture), fontSize = 18.sp)
            }

            UiController.Action.Busy -> CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)

            is UiController.Action.Stop -> {
                Icon(painterResource(R.drawable.mjpeg_icon_stop), contentDescription = null)
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                val stop = stringResource(R.string.mjpeg_stream_stop_capture)
                // Keep the spoken label stable while the visible countdown changes.
                Text(
                    text = if (remainingSeconds == null) stop else stringResource(R.string.mjpeg_stream_stop_countdown, remainingSeconds),
                    modifier = Modifier.clearAndSetSemantics { contentDescription = stop },
                    fontSize = 18.sp,
                )
            }
        }
    }
}

@Composable
private fun SuspensionProblemMessage(problem: MjpegCaptureSession.State.SuspensionProblem) {
    val dark = isSystemInDarkTheme()
    val colors = MaterialTheme.colorScheme
    val (messageRes, reasonRes) = when (problem) {
        MjpegCaptureSession.State.SuspensionProblem.InvalidRequest ->
            R.string.mjpeg_error_suspension_invalid_request to R.string.mjpeg_suspension_invalid_request

        MjpegCaptureSession.State.SuspensionProblem.CaptureUnavailable ->
            R.string.mjpeg_error_suspension_unavailable to R.string.mjpeg_suspension_unavailable

        MjpegCaptureSession.State.SuspensionProblem.ResourceExhausted ->
            R.string.mjpeg_error_suspension_resources to R.string.mjpeg_suspension_resources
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
            Icon(painterResource(R.drawable.mjpeg_icon_warning), contentDescription = null, modifier = Modifier.size(24.dp))
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.mjpeg_suspension_title), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(reasonRes), style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}
