package info.dvkr.screenstream.ui.home

import android.content.res.Configuration.UI_MODE_NIGHT_NO
import android.content.res.Configuration.UI_MODE_NIGHT_YES
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import info.dvkr.screenstream.ui.AppPreviewTheme
import info.dvkr.screenstream.ui.ModuleStatusPanePreview
import io.screenstream.core.StreamingModuleManager.State
import io.screenstream.core.module.StreamingModule
import io.screenstream.vnc.ui.VncPreviewModuleId
import io.screenstream.vnc.ui.VncStatusPreviewContent
import io.screenstream.vnc.R as VncR

private val instance = StreamingModule.InstanceId(VncPreviewModuleId)
private val standby = StreamingModule.Status(isStreaming = false, hasConsumer = false, captureAttempt = null, error = null)

@Preview(name = "VNC · Invalid image settings · English LTR · Light", widthDp = 384, heightDp = 976, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "VNC · Invalid image settings · English LTR · Dark", widthDp = 384, heightDp = 976, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "VNC · Invalid image settings · Urdu RTL · Light", widthDp = 384, heightDp = 1024, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "VNC · Invalid image settings · Urdu RTL · Dark", widthDp = 384, heightDp = 1024, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun VncInvalidImagePreview() {
    val error = StreamingModule.Status.Error.Visible(VncR.string.vnc_error_invalid_image_settings, offersRestart = false)
    VncStatusPreview(State.Running(instance, standby.copy(error = error)))
}

@Preview(name = "VNC · Capture failed · English LTR · Light", widthDp = 384, heightDp = 976, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "VNC · Capture failed · English LTR · Dark", widthDp = 384, heightDp = 976, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "VNC · Capture failed · Urdu RTL · Light", widthDp = 384, heightDp = 976, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "VNC · Capture failed · Urdu RTL · Dark", widthDp = 384, heightDp = 976, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun VncCaptureFailurePreview() {
    val error = StreamingModule.Status.Error.Visible(VncR.string.vnc_error_capture_failed, offersRestart = false)
    VncStatusPreview(State.Running(instance, standby.copy(error = error)))
}

@Preview(name = "VNC · Capture failed, no addresses · English LTR · Light", widthDp = 384, heightDp = 976, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "VNC · Capture failed, no addresses · English LTR · Dark", widthDp = 384, heightDp = 976, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "VNC · Capture failed, no addresses · Urdu RTL · Light", widthDp = 384, heightDp = 976, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "VNC · Capture failed, no addresses · Urdu RTL · Dark", widthDp = 384, heightDp = 976, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun VncCaptureFailureNoAddressesPreview() {
    // VNC reportStatus omits the retry hint while Start is disabled.
    val error = StreamingModule.Status.Error.Visible(messageRes = null, offersRestart = false)
    VncStatusPreview(State.Running(instance, standby.copy(error = error)), hasAddress = false)
}

@Preview(name = "VNC · Repeated capture failure · English LTR · Light", widthDp = 384, heightDp = 976, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "VNC · Repeated capture failure · English LTR · Dark", widthDp = 384, heightDp = 976, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "VNC · Repeated capture failure · Urdu RTL · Light", widthDp = 384, heightDp = 1024, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "VNC · Repeated capture failure · Urdu RTL · Dark", widthDp = 384, heightDp = 1024, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun VncRepeatedCaptureFailurePreview() {
    val error = StreamingModule.Status.Error.Visible(VncR.string.vnc_error_capture_failed, offersRestart = true)
    VncStatusPreview(State.Running(instance, standby.copy(error = error)))
}

@Preview(name = "VNC · Repeated capture failure, no addresses · English LTR · Light", widthDp = 384, heightDp = 976, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "VNC · Repeated capture failure, no addresses · English LTR · Dark", widthDp = 384, heightDp = 976, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "VNC · Repeated capture failure, no addresses · Urdu RTL · Light", widthDp = 384, heightDp = 976, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "VNC · Repeated capture failure, no addresses · Urdu RTL · Dark", widthDp = 384, heightDp = 976, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun VncRepeatedCaptureFailureNoAddressesPreview() {
    val error = StreamingModule.Status.Error.Visible(messageRes = null, offersRestart = true)
    VncStatusPreview(State.Running(instance, standby.copy(error = error)), hasAddress = false)
}

@Preview(name = "VNC · Retrying capture · English LTR · Light", widthDp = 384, heightDp = 880, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "VNC · Retrying capture · English LTR · Dark", widthDp = 384, heightDp = 880, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "VNC · Retrying capture · Urdu RTL · Light", widthDp = 384, heightDp = 880, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "VNC · Retrying capture · Urdu RTL · Dark", widthDp = 384, heightDp = 880, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun VncRetryPreview() {
    // The previous error persists until the next capture confirms startup.
    val retry = standby.copy(captureAttempt = StreamingModule.CaptureAttemptId(instance), error = StreamingModule.Status.Error.Hidden)
    VncStatusPreview(State.Running(instance, retry))
}

@Preview(name = "VNC · Stop delayed · English LTR · Light", widthDp = 384, heightDp = 976, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "VNC · Stop delayed · English LTR · Dark", widthDp = 384, heightDp = 976, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "VNC · Stop delayed · Urdu RTL · Light", widthDp = 384, heightDp = 1024, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "VNC · Stop delayed · Urdu RTL · Dark", widthDp = 384, heightDp = 1024, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun VncStopDelayedPreview() {
    val error = StreamingModule.Status.Error.Visible(VncR.string.vnc_stream_stop_delayed, offersRestart = true)
    val pending = standby.copy(captureAttempt = StreamingModule.CaptureAttemptId(instance), error = error)
    VncStatusPreview(State.Running(instance, pending))
}

@Preview(name = "VNC · Unresponsive while idle · English LTR · Light", widthDp = 384, heightDp = 976, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "VNC · Unresponsive while idle · English LTR · Dark", widthDp = 384, heightDp = 976, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "VNC · Unresponsive while idle · Urdu RTL · Light", widthDp = 384, heightDp = 1024, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "VNC · Unresponsive while idle · Urdu RTL · Dark", widthDp = 384, heightDp = 1024, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun VncUnresponsiveIdlePreview() {
    VncStatusPreview(State.Unresponsive(instance, standby))
}

@Preview(name = "VNC · Unresponsive while streaming · English LTR · Light", widthDp = 384, heightDp = 976, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "VNC · Unresponsive while streaming · English LTR · Dark", widthDp = 384, heightDp = 976, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(
    name = "VNC · Unresponsive while streaming · Urdu RTL · Light",
    widthDp = 384,
    heightDp = 1024,
    locale = "ur",
    uiMode = UI_MODE_NIGHT_NO
)
@Preview(
    name = "VNC · Unresponsive while streaming · Urdu RTL · Dark",
    widthDp = 384,
    heightDp = 1024,
    locale = "ur",
    uiMode = UI_MODE_NIGHT_YES
)
@Composable
private fun VncUnresponsiveStreamingPreview() {
    val live = standby.copy(isStreaming = true, captureAttempt = StreamingModule.CaptureAttemptId(instance))
    VncStatusPreview(State.Unresponsive(instance, live))
}

@Preview(name = "VNC · Unresponsive with capture pending · English LTR · Light", widthDp = 384, heightDp = 976, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "VNC · Unresponsive with capture pending · English LTR · Dark", widthDp = 384, heightDp = 976, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(
    name = "VNC · Unresponsive with capture pending · Urdu RTL · Light",
    widthDp = 384,
    heightDp = 1024,
    locale = "ur",
    uiMode = UI_MODE_NIGHT_NO
)
@Preview(
    name = "VNC · Unresponsive with capture pending · Urdu RTL · Dark",
    widthDp = 384,
    heightDp = 1024,
    locale = "ur",
    uiMode = UI_MODE_NIGHT_YES
)
@Composable
private fun VncUnresponsivePendingPreview() {
    val pending = standby.copy(captureAttempt = StreamingModule.CaptureAttemptId(instance))
    VncStatusPreview(State.Unresponsive(instance, pending))
}

@Preview(name = "VNC · Mode unavailable · English LTR · Light", widthDp = 384, heightDp = 800, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "VNC · Mode unavailable · English LTR · Dark", widthDp = 384, heightDp = 800, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "VNC · Mode unavailable · Urdu RTL · Light", widthDp = 384, heightDp = 800, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "VNC · Mode unavailable · Urdu RTL · Dark", widthDp = 384, heightDp = 800, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun VncModeFailurePreview() {
    VncStatusPreview(State.Failed(instance, VncR.string.vnc_mode_failed))
}

@Preview(name = "VNC · Restarting mode · English LTR · Light", widthDp = 384, heightDp = 800, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "VNC · Restarting mode · English LTR · Dark", widthDp = 384, heightDp = 800, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "VNC · Restarting mode · Urdu RTL · Light", widthDp = 384, heightDp = 800, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "VNC · Restarting mode · Urdu RTL · Dark", widthDp = 384, heightDp = 800, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun VncRestartPreview() {
    VncStatusPreview(State.Opening)
}

@Composable
private fun VncStatusPreview(state: State, hasAddress: Boolean = true) {
    AppPreviewTheme {
        VncStatusPreviewContent(state, hasAddress) { manager, ui ->
            ModuleStatusPanePreview(state, manager, ui)
        }
    }
}
