package io.screenstream.mjpeg.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.rememberLifecycleOwner
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModule.Ui.Section.Role
import io.screenstream.mjpeg.MjpegCaptureSession.State.SuspensionProblem
import io.screenstream.mjpeg.settings.MjpegSettings
import io.screenstream.mjpeg.settings.SecretValue
import io.screenstream.mjpeg.ui.UiController.Action
import io.screenstream.mjpeg.ui.main.previewFailedListeners
import io.screenstream.mjpeg.ui.main.previewListeningWifi
import io.screenstream.mjpeg.ui.main.previewLiveStatistics
import io.screenstream.mjpeg.ui.settings.PreviewSearchableSettings
import kotlinx.coroutines.flow.MutableStateFlow

internal val previewInstanceId = StreamingModule.InstanceId(StreamingModule.Id("MJPEG"))
private val attempt = StreamingModule.CaptureAttemptId(previewInstanceId)
internal val previewWifiAddress = previewListeningWifi("192.168.1.5")

internal class PreviewUiController(val snapshot: UiController.State) : UiController {
    override val state = MutableStateFlow(snapshot)

    override fun send(uiCommand: UiController.Command) = Unit
}

@MjpegPreviews
@Composable
private fun DiscoveringAddressesPreview() {
    PreviewOverview(UiController.State(previewInstanceId, Action.Busy, isDiscovering = true))
}

@MjpegPreviews
@Composable
private fun ReadyPreview() {
    PreviewOverview(
        UiController.State(
            instanceId = previewInstanceId,
            action = Action.Start(enabled = true),
            addressServers = listOf(previewWifiAddress),
            editPolicy = MjpegSettings.EditPolicy.All,
            statistics = UiController.Statistics(outgoingBytesPerSecond = 0.0),
        ),
        showSettings = true,
    )
}

@MjpegPreviews
@Composable
private fun StartingCapturePreview() {
    PreviewOverview(
        UiController.State(
            instanceId = previewInstanceId,
            action = Action.Busy,
            addressServers = listOf(previewWifiAddress),
            editPolicy = MjpegSettings.EditPolicy.LiveOnly,
            hidePinOnCapture = true,
            statistics = UiController.Statistics(outgoingBytesPerSecond = 0.0),
        ),
        showSettings = true,
    )
}

@MjpegPreviews
@Composable
private fun StreamingPreview() {
    PreviewOverview(
        UiController.State(
            instanceId = previewInstanceId,
            action = Action.Stop(attempt),
            addressServers = listOf(previewWifiAddress),
            editPolicy = MjpegSettings.EditPolicy.LiveOnly,
            hidePinOnCapture = true,
            statistics = previewLiveStatistics(previewWifiAddress),
        ),
        showSettings = true,
    )
}

@MjpegPreviews
@Composable
private fun NoAddressesPreview() {
    PreviewOverview(
        UiController.State(
            instanceId = previewInstanceId,
            action = Action.Start(enabled = false),
            editPolicy = MjpegSettings.EditPolicy.All,
            statistics = UiController.Statistics(outgoingBytesPerSecond = 0.0),
        ),
    )
}

@MjpegCompactPreviews
@Composable
private fun SuspendedInvalidRequestPreview() {
    SuspendedOverview(SuspensionProblem.InvalidRequest)
}

@MjpegCompactPreviews
@Composable
private fun SuspendedCaptureUnavailablePreview() {
    SuspendedOverview(SuspensionProblem.CaptureUnavailable)
}

@MjpegCompactPreviews
@Composable
private fun SuspendedResourceExhaustedPreview() {
    SuspendedOverview(SuspensionProblem.ResourceExhausted)
}

@Composable
private fun SuspendedOverview(problem: SuspensionProblem) {
    // Suspension allows Stop even before startup confirmation. There is no current FPS.
    PreviewOverview(
        UiController.State(
            instanceId = previewInstanceId,
            action = Action.Stop(attempt),
            addressServers = listOf(previewWifiAddress),
            suspensionProblem = problem,
            hidePinOnCapture = true,
            statistics = UiController.Statistics(outgoingBytesPerSecond = 0.0),
        ),
    )
}

@MjpegTallCompactPreviews
@Composable
private fun AllListenersFailedCountdownPreview() {
    // A static screen can stay active at zero FPS until the last-listener timeout.
    PreviewOverview(
        UiController.State(
            instanceId = previewInstanceId,
            action = Action.Stop(attempt),
            addressServers = previewFailedListeners,
            remainingSeconds = 42,
            hidePinOnCapture = true,
            statistics = UiController.Statistics(currentFps = 0.0, outgoingBytesPerSecond = 0.0),
        ),
    )
}

@MjpegLargeTextPreviews
@Composable
private fun ProtectedStreamingPreview() {
    val address = remember {
        previewListeningWifi("2001:db8:abcd:1234:5678:9abc:def0:1234", appliedToken = SecretValue("preview-only"))
    }
    PreviewOverview(
        UiController.State(
            instanceId = previewInstanceId,
            action = Action.Stop(attempt),
            addressServers = listOf(address),
            appliedPin = SecretValue("012345"),
            hidePinOnCapture = true,
            statistics = previewLiveStatistics(address),
        ),
    )
}

@Composable
internal fun PreviewOverview(snapshot: UiController.State, showSettings: Boolean = false) {
    PreviewSettings { settings ->
        val controller = remember(snapshot) { PreviewUiController(snapshot) }
        // Use the controller's initial StateFlow value without collecting file-backed settings.
        val owner = rememberLifecycleOwner(maxLifecycle = Lifecycle.State.CREATED)
        CompositionLocalProvider(LocalLifecycleOwner provides owner) {
            MjpegContent(controller, settings) { ui ->
                PreviewPane {
                    ui.sections.forEach { section ->
                        if (section.role == Role.Overview) section.content()
                    }
                    if (showSettings) {
                        PreviewSearchableSettings(settings, snapshot.editPolicy, snapshot.hidePinOnCapture)
                    }
                    ui.CaptureActionButton(
                        allowStart = true,
                        modifier = Modifier
                            .align(Alignment.CenterHorizontally)
                            .padding(vertical = 12.dp),
                    )
                }
            }
        }
    }
}
