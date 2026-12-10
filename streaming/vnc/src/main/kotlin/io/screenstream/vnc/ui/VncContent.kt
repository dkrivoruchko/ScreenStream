package io.screenstream.vnc.ui

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModule.Ui.Section
import io.screenstream.core.module.StreamingModule.Ui.Section.Role
import io.screenstream.vnc.R
import io.screenstream.vnc.VncCapturePhase
import io.screenstream.vnc.VncState
import io.screenstream.vnc.networkaddress.NetworkAddress
import io.screenstream.vnc.settings.AccessSettings
import io.screenstream.vnc.settings.VncSettings
import io.screenstream.vnc.ui.main.StreamAddressesContent
import io.screenstream.vnc.ui.settings.SearchSettingsField
import io.screenstream.vnc.ui.settings.SettingSearchGroup
import io.screenstream.vnc.ui.settings.access.AccessSettingsGroup
import io.screenstream.vnc.ui.settings.automation.AutomationSettingsGroup
import io.screenstream.vnc.ui.settings.connection.ConnectionSettingsGroup
import io.screenstream.vnc.ui.settings.images.ImageSettingsGroup
import io.screenstream.vnc.ui.settings.rememberMatchingSettings
import io.screenstream.vnc.ui.settings.rememberVncSettingsSave
import kotlinx.coroutines.flow.StateFlow

@Composable
internal fun VncContent(
    state: StateFlow<VncState>,
    settings: VncSettings,
    canSaveSettings: () -> Boolean,
    editAccess: (AccessSettings.() -> AccessSettings) -> Unit,
    setPassword: (String) -> Unit,
    regeneratePassword: () -> Unit,
    retryAddress: (NetworkAddress) -> Unit,
    startCapture: () -> Unit,
    stopCapture: (StreamingModule.CaptureAttemptId) -> Unit,
    layout: @Composable (StreamingModule.Ui) -> Unit,
) {
    val snapshot by state.collectAsStateWithLifecycle()
    val savedSettings by settings.saved.collectAsStateWithLifecycle()
    val preferences = savedSettings.takeIf { snapshot.accessReady }
    val searchQuery = rememberTextFieldState()
    val matchingSettings = rememberMatchingSettings(searchQuery.text.toString())
    var addressesExpanded by retain { mutableStateOf(true) }
    var expandedGroups by retain { mutableStateOf(emptySet<SettingSearchGroup>()) }

    val uiSections = buildList {
        add(Section("interfaces", Role.Overview) {
            StreamAddressesContent(
                state = snapshot,
                expanded = addressesExpanded,
                onExpandedChange = { addressesExpanded = it },
                onRetry = retryAddress,
            )
        })
        add(Section("settings-search", Role.SettingsSearch) {
            SearchSettingsField(query = searchQuery, modifier = Modifier.padding(vertical = 4.dp))
        })
        if (matchingSettings?.isEmpty() == true) {
            add(Section("settings-search-empty", Role.Settings) {
                Text(stringResource(R.string.vnc_pref_search_no_results), Modifier.padding(16.dp))
            })
        }
        for (group in SettingSearchGroup.entries) {
            if (matchingSettings?.none { it.group == group } == true) continue
            add(Section("settings-${group.name.lowercase()}", Role.Settings) {
                val expanded = group in expandedGroups
                val onExpandedChange: (Boolean) -> Unit = { isExpanded ->
                    expandedGroups = if (isExpanded) expandedGroups + group else expandedGroups - group
                }
                when (group) {
                    SettingSearchGroup.Image -> preferences?.let { saved ->
                        val save = rememberVncSettingsSave(settings, canSaveSettings, R.string.vnc_image_settings_save_failed)
                        ImageSettingsGroup(
                            imageSettings = saved.image,
                            onImageChange = { edit -> save { copy(image = image.edit()) } },
                            visibleSettings = matchingSettings,
                            expanded = expanded,
                            onExpandedChange = onExpandedChange,
                        )
                    }

                    SettingSearchGroup.Automation -> preferences?.let { saved ->
                        val save = rememberVncSettingsSave(settings, canSaveSettings, R.string.vnc_pref_automation_save_error)
                        AutomationSettingsGroup(
                            automationSettings = saved.automation,
                            onAutomationChange = { edit -> save { copy(automation = automation.edit()) } },
                            visibleSettings = matchingSettings,
                            expanded = expanded,
                            onExpandedChange = onExpandedChange,
                        )
                    }

                    SettingSearchGroup.Connection -> preferences?.let { saved ->
                        ConnectionSettingsGroup(
                            connectionSettings = saved.connection,
                            settings = settings,
                            canSave = canSaveSettings,
                            editPolicy = snapshot.editPolicy,
                            visibleSettings = matchingSettings,
                            expanded = expanded,
                            onExpandedChange = onExpandedChange,
                        )
                    }

                    SettingSearchGroup.Access -> preferences?.let { saved ->
                        val save = rememberVncSettingsSave(settings, canSaveSettings, R.string.vnc_access_settings_failed)
                        AccessSettingsGroup(
                            accessSettings = saved.access,
                            password = saved.access.permanentPassword?.value ?: snapshot.profile.password,
                            editPolicy = snapshot.editPolicy,
                            onAccessChange = editAccess,
                            onToggleHidePassword = {
                                save { copy(access = access.copy(hidePasswordOnCaptureStart = !access.hidePasswordOnCaptureStart)) }
                            },
                            onPasswordChange = setPassword,
                            onRegeneratePassword = regeneratePassword,
                            visibleSettings = matchingSettings,
                            expanded = expanded,
                            onExpandedChange = onExpandedChange,
                        )
                    }
                }
            })
        }
    }

    layout(object : StreamingModule.Ui {
        override val sections: List<Section> = uiSections

        @Composable
        override fun CaptureActionButton(modifier: Modifier) {
            val attempt = snapshot.captureAttempt
            val phase = snapshot.capturePhase
            Button(
                modifier = modifier.heightIn(min = 48.dp),
                onClick = { if (attempt == null) startCapture() else stopCapture(attempt) },
                enabled = phase != VncCapturePhase.Stopping && (attempt != null || snapshot.canStartCapture),
            ) {
                val label = when (phase) {
                    VncCapturePhase.Idle -> R.string.vnc_capture_start
                    VncCapturePhase.Consent, VncCapturePhase.Starting -> R.string.vnc_capture_cancel
                    VncCapturePhase.Streaming -> R.string.vnc_capture_stop
                    VncCapturePhase.Stopping -> R.string.vnc_capture_stopping
                }
                Text(stringResource(label))
            }
        }
    })
}
