package info.dvkr.screenstream.ui.home

import android.content.res.Configuration.UI_MODE_NIGHT_NO
import android.content.res.Configuration.UI_MODE_NIGHT_YES
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import info.dvkr.screenstream.ui.AppPreviewTheme
import info.dvkr.screenstream.ui.ModuleStatusPanePreview
import io.screenstream.core.StreamingModuleManager.State
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModule.Status.Error
import io.screenstream.mjpeg.ui.MjpegStatusPreviewContent
import io.screenstream.mjpeg.R as MjpegR

private val instance = StreamingModule.InstanceId(StreamingModule.Id("MJPEG"))
private val attempt = StreamingModule.CaptureAttemptId(instance)
private val standby = StreamingModule.Status(isStreaming = false, hasConsumer = false, captureAttempt = null, error = null)

@Preview(name = "MJPEG · Invalid image settings · English LTR · Light", widthDp = 384, heightDp = 880, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "MJPEG · Invalid image settings · English LTR · Dark", widthDp = 384, heightDp = 880, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "MJPEG · Invalid image settings · Urdu RTL · Light", widthDp = 384, heightDp = 920, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "MJPEG · Invalid image settings · Urdu RTL · Dark", widthDp = 384, heightDp = 920, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun MjpegInvalidImagePreview() {
    val error = Error.Visible(MjpegR.string.mjpeg_error_invalid_image_settings, offersRestart = false)
    MjpegStatusPreview(State.Running(instance, standby.copy(error = error)))
}

@Preview(name = "MJPEG · Capture failed · English LTR · Light", widthDp = 384, heightDp = 880, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "MJPEG · Capture failed · English LTR · Dark", widthDp = 384, heightDp = 880, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "MJPEG · Capture failed · Urdu RTL · Light", widthDp = 384, heightDp = 904, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "MJPEG · Capture failed · Urdu RTL · Dark", widthDp = 384, heightDp = 904, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun MjpegCaptureFailurePreview() {
    val error = Error.Visible(MjpegR.string.mjpeg_error_capture_failed, offersRestart = false)
    MjpegStatusPreview(State.Running(instance, standby.copy(error = error)))
}

@Preview(name = "MJPEG · Capture failed, no addresses · English LTR · Light", widthDp = 384, heightDp = 976, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "MJPEG · Capture failed, no addresses · English LTR · Dark", widthDp = 384, heightDp = 976, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "MJPEG · Capture failed, no addresses · Urdu RTL · Light", widthDp = 384, heightDp = 976, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "MJPEG · Capture failed, no addresses · Urdu RTL · Dark", widthDp = 384, heightDp = 976, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun MjpegCaptureFailureNoAddressesPreview() {
    // MJPEG statusError omits the retry hint without an available listener.
    val error = Error.Visible(messageRes = null, offersRestart = false)
    MjpegStatusPreview(State.Running(instance, standby.copy(error = error)), hasAddress = false)
}

@Preview(name = "MJPEG · Repeated startup failure · English LTR · Light", widthDp = 384, heightDp = 912, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "MJPEG · Repeated startup failure · English LTR · Dark", widthDp = 384, heightDp = 912, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "MJPEG · Repeated startup failure · Urdu RTL · Light", widthDp = 384, heightDp = 960, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "MJPEG · Repeated startup failure · Urdu RTL · Dark", widthDp = 384, heightDp = 960, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun MjpegRepeatedStartupFailurePreview() {
    val error = Error.Visible(MjpegR.string.mjpeg_error_capture_failed, offersRestart = true)
    MjpegStatusPreview(State.Running(instance, standby.copy(error = error)))
}

@Preview(name = "MJPEG · Repeated startup failure, no addresses · English LTR · Light", widthDp = 384, heightDp = 976, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "MJPEG · Repeated startup failure, no addresses · English LTR · Dark", widthDp = 384, heightDp = 976, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "MJPEG · Repeated startup failure, no addresses · Urdu RTL · Light", widthDp = 384, heightDp = 976, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "MJPEG · Repeated startup failure, no addresses · Urdu RTL · Dark", widthDp = 384, heightDp = 976, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun MjpegRepeatedStartupFailureNoAddressesPreview() {
    val error = Error.Visible(messageRes = null, offersRestart = true)
    MjpegStatusPreview(State.Running(instance, standby.copy(error = error)), hasAddress = false)
}

@Preview(name = "MJPEG · Retrying capture · English LTR · Light", widthDp = 384, heightDp = 880, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "MJPEG · Retrying capture · English LTR · Dark", widthDp = 384, heightDp = 880, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "MJPEG · Retrying capture · Urdu RTL · Light", widthDp = 384, heightDp = 880, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "MJPEG · Retrying capture · Urdu RTL · Dark", widthDp = 384, heightDp = 880, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun MjpegRetryPreview() {
    val retry = standby.copy(captureAttempt = attempt, error = Error.Hidden)
    MjpegStatusPreview(State.Running(instance, retry))
}

@Preview(name = "MJPEG · Stop delayed · English LTR · Light", widthDp = 384, heightDp = 880, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "MJPEG · Stop delayed · English LTR · Dark", widthDp = 384, heightDp = 880, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "MJPEG · Stop delayed · Urdu RTL · Light", widthDp = 384, heightDp = 880, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "MJPEG · Stop delayed · Urdu RTL · Dark", widthDp = 384, heightDp = 880, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun MjpegStopDelayedPreview() {
    val error = Error.Visible(MjpegR.string.mjpeg_stream_stop_delayed, offersRestart = true)
    MjpegStatusPreview(State.Running(instance, standby.copy(captureAttempt = attempt, error = error)))
}

@Preview(name = "MJPEG · Unresponsive while streaming · English LTR · Light", widthDp = 384, heightDp = 960, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "MJPEG · Unresponsive while streaming · English LTR · Dark", widthDp = 384, heightDp = 960, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "MJPEG · Unresponsive while streaming · Urdu RTL · Light", widthDp = 384, heightDp = 960, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "MJPEG · Unresponsive while streaming · Urdu RTL · Dark", widthDp = 384, heightDp = 960, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun MjpegUnresponsiveStreamingPreview() {
    val lastStatus = standby.copy(isStreaming = true, captureAttempt = attempt)
    MjpegStatusPreview(State.Unresponsive(instance, lastStatus))
}

@Preview(name = "MJPEG · Unresponsive while idle · English LTR · Light", widthDp = 384, heightDp = 960, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "MJPEG · Unresponsive while idle · English LTR · Dark", widthDp = 384, heightDp = 960, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "MJPEG · Unresponsive while idle · Urdu RTL · Light", widthDp = 384, heightDp = 960, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "MJPEG · Unresponsive while idle · Urdu RTL · Dark", widthDp = 384, heightDp = 960, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun MjpegUnresponsiveIdlePreview() {
    MjpegStatusPreview(State.Unresponsive(instance, standby))
}

@Preview(name = "MJPEG · Unresponsive with capture pending · English LTR · Light", widthDp = 384, heightDp = 960, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "MJPEG · Unresponsive with capture pending · English LTR · Dark", widthDp = 384, heightDp = 960, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "MJPEG · Unresponsive with capture pending · Urdu RTL · Light", widthDp = 384, heightDp = 960, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "MJPEG · Unresponsive with capture pending · Urdu RTL · Dark", widthDp = 384, heightDp = 960, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun MjpegUnresponsivePendingPreview() {
    MjpegStatusPreview(State.Unresponsive(instance, standby.copy(captureAttempt = attempt)))
}

@Preview(name = "MJPEG · Mode unavailable · English LTR · Light", widthDp = 384, heightDp = 800, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "MJPEG · Mode unavailable · English LTR · Dark", widthDp = 384, heightDp = 800, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "MJPEG · Mode unavailable · Urdu RTL · Light", widthDp = 384, heightDp = 800, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "MJPEG · Mode unavailable · Urdu RTL · Dark", widthDp = 384, heightDp = 800, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun MjpegModeFailurePreview() {
    MjpegStatusPreview(State.Failed(instance))
}

@Preview(name = "MJPEG · Restarting mode · English LTR · Light", widthDp = 384, heightDp = 800, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "MJPEG · Restarting mode · English LTR · Dark", widthDp = 384, heightDp = 800, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "MJPEG · Restarting mode · Urdu RTL · Light", widthDp = 384, heightDp = 800, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "MJPEG · Restarting mode · Urdu RTL · Dark", widthDp = 384, heightDp = 800, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun MjpegRestartPreview() {
    MjpegStatusPreview(State.Opening)
}

@Composable
private fun MjpegStatusPreview(state: State, hasAddress: Boolean = true) {
    AppPreviewTheme { settingsContext ->
        MjpegStatusPreviewContent(state, settingsContext, hasAddress) { manager, ui ->
            ModuleStatusPanePreview(state, manager, ui)
        }
    }
}
