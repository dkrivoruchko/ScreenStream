package io.screenstream.vnc.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import io.screenstream.core.StreamingModuleManager
import io.screenstream.core.module.StreamingModule
import io.screenstream.vnc.VncStreamingModule
import io.screenstream.vnc.ui.UiController.Action
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.uuid.Uuid

private val previewModule = VncStreamingModule()
public val VncPreviewModuleId: StreamingModule.Id = previewModule.id

@Composable
public fun VncStatusPreviewContent(
    state: StreamingModuleManager.State,
    hasAddress: Boolean = true,
    content: @Composable (StreamingModuleManager, StreamingModule.Ui?) -> Unit,
) {
    val manager = remember(state, hasAddress) { PreviewModuleManager(state, hasAddress) }
    val id = state.instanceId
    if (id == null) content(manager, null)
    else manager.InstanceContent(id, fallback = { content(manager, null) }) { content(manager, it) }
}

// The app owns the recovery UI. Supply its pane with the actual VNC sections without starting a service.
private class PreviewModuleManager(
    private val initialState: StreamingModuleManager.State,
    private val hasAddress: Boolean,
) : StreamingModuleManager {
    override val modules = listOf(previewModule)
    override val state = MutableStateFlow(initialState)

    @Composable
    override fun InstanceContent(
        instanceId: StreamingModule.InstanceId,
        fallback: @Composable () -> Unit,
        layout: @Composable (StreamingModule.Ui) -> Unit,
    ) {
        val status = when (initialState) {
            is StreamingModuleManager.State.Running -> initialState.status
            is StreamingModuleManager.State.Unresponsive -> initialState.lastStatus
            else -> return fallback()
        }
        val controller = remember(instanceId, status, hasAddress) {
            val attempt = status.captureAttempt
            val sample = when {
                attempt == null && !hasAddress -> previewReady.copy(addresses = emptyList(), action = Action.Start(enabled = false))
                attempt == null -> previewReady
                status.isStreaming -> previewStreaming.copy(action = Action.Stop(attempt))
                else -> previewStarting
            }
            PreviewUiController(sample.copy(attempt = attempt))
        }
        VncContent(controller, layout)
    }

    override fun enterApp() = Unit
    override suspend fun openInitialModule(): Boolean = false
    override fun selectModule(moduleId: StreamingModule.Id) = Unit
    override fun restartModule(expectedInstanceId: StreamingModule.InstanceId) = Unit
    override fun exit(): Boolean = false
    override fun requestStreamStop(attempt: StreamingModule.CaptureAttemptId, fromNotification: Boolean) = Unit
    override fun requestRecovery(instanceId: StreamingModule.InstanceId, errorToken: Uuid) = Unit
}
