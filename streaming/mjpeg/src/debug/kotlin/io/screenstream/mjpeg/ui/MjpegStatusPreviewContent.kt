package io.screenstream.mjpeg.ui

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import io.screenstream.core.StreamingModuleManager
import io.screenstream.core.StreamingModuleManager.State
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModule.Ui.Section.Role
import io.screenstream.mjpeg.MjpegStreamingModule
import io.screenstream.mjpeg.settings.MjpegSettings
import io.screenstream.mjpeg.ui.UiController.Action
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.uuid.Uuid

@Composable
public fun MjpegStatusPreviewContent(
    state: State,
    settingsContext: Context,
    hasAddress: Boolean = true,
    content: @Composable (StreamingModuleManager, StreamingModule.Ui?) -> Unit,
) {
    val manager = remember(state, settingsContext, hasAddress) { PreviewModuleManager(state, settingsContext, hasAddress) }
    val instance = state.instanceId
    if (instance == null) content(manager, null)
    else manager.InstanceContent(instance, fallback = { content(manager, null) }) { content(manager, it) }
}

private class PreviewModuleManager(
    private val initialState: State,
    private val settingsContext: Context,
    private val hasAddress: Boolean,
) : StreamingModuleManager {
    override val modules: List<StreamingModule> = listOf(MjpegStreamingModule())
    override val state = MutableStateFlow(initialState)

    @Composable
    override fun InstanceContent(
        instanceId: StreamingModule.InstanceId,
        fallback: @Composable () -> Unit,
        layout: @Composable (StreamingModule.Ui) -> Unit,
    ) {
        val status = when (initialState) {
            is State.Running -> initialState.status
            is State.Unresponsive -> initialState.lastStatus
            else -> return fallback()
        }
        val controller = remember(instanceId, status, hasAddress) {
            val attempt = status.captureAttempt
            val snapshot = UiController.State(
                instanceId = instanceId,
                action = when {
                    attempt == null -> Action.Start(enabled = hasAddress)
                    status.isStreaming -> Action.Stop(attempt)
                    else -> Action.Busy
                },
                addressServers = if (hasAddress) listOf(previewWifiAddress) else emptyList(),
                editPolicy = if (attempt == null) MjpegSettings.EditPolicy.All else MjpegSettings.EditPolicy.LiveOnly,
                hidePinOnCapture = attempt != null,
                statistics = UiController.Statistics(currentFps = 30.0.takeIf { status.isStreaming }, outgoingBytesPerSecond = 0.0),
            )
            PreviewUiController(snapshot)
        }
        PreviewSettings(settingsContext) { settings ->
            MjpegContent(controller, settings) { ui ->
                if (ui.sections.any { it.role == Role.Settings }) {
                    layout(ui)
                } else {
                    // The renderer can capture the first frame before the settings flow emits.
                    val snapshot = controller.snapshot
                    layout(object : StreamingModule.Ui by ui {
                        override val sections = ui.sections + previewSettingsSections(settings, snapshot.editPolicy, snapshot.hidePinOnCapture)
                    })
                }
            }
        }
    }

    override fun enterApp() = Unit
    override suspend fun openInitialModule(): Boolean = false
    override fun selectModule(moduleId: StreamingModule.Id) = Unit
    override fun restartModule(expectedInstanceId: StreamingModule.InstanceId) = Unit
    override fun exit(): Boolean = false
    override fun requestStreamStop(attempt: StreamingModule.CaptureAttemptId, fromNotification: Boolean) = Unit
    override fun requestRecovery(instanceId: StreamingModule.InstanceId, errorToken: Uuid) = Unit
}
