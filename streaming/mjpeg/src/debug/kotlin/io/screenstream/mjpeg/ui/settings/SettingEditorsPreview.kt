package io.screenstream.mjpeg.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.FrameRate
import io.screenstream.capture.OutputSize
import io.screenstream.core.module.StreamingModule.Ui.ModalHost
import io.screenstream.core.networkaddress.AddressCategory
import io.screenstream.core.networkaddress.AddressFamily
import io.screenstream.core.networkaddress.InterfaceType
import io.screenstream.core.networkaddress.NetworkAddressFilter
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.AccessSettings
import io.screenstream.mjpeg.settings.ImageSettings
import io.screenstream.mjpeg.settings.SecretValue
import io.screenstream.mjpeg.settings.WebPageSettings
import io.screenstream.mjpeg.settings.WebPageSettings.BlockLayout
import io.screenstream.mjpeg.settings.WebPageSettings.Edge
import io.screenstream.mjpeg.settings.WebPageSettings.Presentation
import io.screenstream.mjpeg.ui.MjpegCompactPreviews
import io.screenstream.mjpeg.ui.MjpegLargeTextPreviews
import io.screenstream.mjpeg.ui.MjpegPreviewTheme
import io.screenstream.mjpeg.ui.MjpegPreviews
import io.screenstream.mjpeg.ui.settings.access.LimitPinAttemptsEditor
import io.screenstream.mjpeg.ui.settings.access.PinEditor
import io.screenstream.mjpeg.ui.settings.automation.StopAfterAddressLossEditor
import io.screenstream.mjpeg.ui.settings.connection.HttpPortEditor
import io.screenstream.mjpeg.ui.settings.connection.NetworkFilterEditor
import io.screenstream.mjpeg.ui.settings.images.CropEditor
import io.screenstream.mjpeg.ui.settings.images.FrameRateEditor
import io.screenstream.mjpeg.ui.settings.images.SizeEditor
import io.screenstream.mjpeg.ui.settings.webpage.BackgroundEditor
import io.screenstream.mjpeg.ui.settings.webpage.ControlsPlacementSearch
import io.screenstream.mjpeg.ui.settings.webpage.StreamNameEditor
import io.screenstream.mjpeg.ui.settings.webpage.StreamNamePlacementSearch
import io.screenstream.mjpeg.ui.settings.webpage.WebPagePlacementEditor
import kotlin.time.Duration.Companion.milliseconds

@MjpegCompactPreviews
@Composable
private fun CropEditorPreview() {
    PreviewSettingEditor {
        CropEditor(CropInsetsPx(16, 24, 32, 8), onImageChange = {}, onDismiss = {})
    }
}

@MjpegCompactPreviews
@Composable
private fun ScaleSizeEditorPreview() {
    PreviewSettingEditor {
        SizeEditor(ImageSettings(scalePercent = 150.0), onImageChange = {}, onDismiss = {})
    }
}

@MjpegCompactPreviews
@Composable
private fun TargetSizeEditorPreview() {
    val image = ImageSettings(
        outputSelection = ImageSettings.OutputSelection.TargetSize,
        targetSize = OutputSize.TargetSize(1280, 720, OutputSize.ContentMode.Stretch),
    )
    PreviewSettingEditor {
        SizeEditor(image, onImageChange = {}, onDismiss = {})
    }
}

@MjpegCompactPreviews
@Composable
private fun FrameRateAutoEditorPreview() {
    PreviewSettingEditor {
        FrameRateEditor(FrameRate.Auto, onImageChange = {}, onDismiss = {})
    }
}

@MjpegCompactPreviews
@Composable
private fun FpsLimitEditorPreview() {
    PreviewSettingEditor {
        FrameRateEditor(FrameRate.MaxFps(30), onImageChange = {}, onDismiss = {})
    }
}

@MjpegPreviews
@Composable
private fun FrameIntervalEditorPreview() {
    PreviewSettingEditor {
        FrameRateEditor(FrameRate.SamplingInterval(1500.milliseconds), onImageChange = {}, onDismiss = {})
    }
}

@MjpegCompactPreviews
@Composable
private fun StopAfterAddressLossEditorPreview() {
    PreviewSettingEditor {
        StopAfterAddressLossEditor(timeoutSeconds = 120, onBehaviorChange = {}, onDismiss = {})
    }
}

@MjpegPreviews
@Composable
private fun NetworkFilterEditorPreview() {
    val filter = NetworkAddressFilter(
        families = setOf(AddressFamily.Ipv6),
        interfaceTypes = setOf(InterfaceType.Wifi, InterfaceType.Vpn),
        categories = setOf(AddressCategory.Private, AddressCategory.NonPrivate),
    )
    PreviewSettingEditor {
        NetworkFilterEditor(filter, onNetworkChange = {}, onDismiss = {})
    }
}

@MjpegPreviews
@Composable
private fun HttpPortEditorPreview() {
    PreviewSettingEditor {
        HttpPortEditor(httpPort = 9090, canEditStreamSetup = true, onNetworkChange = {}, onDismiss = {})
    }
}

@MjpegCompactPreviews
@Composable
private fun InvalidHttpPortEditorPreview() {
    PreviewSettingEditor {
        // Represents a typed draft. NetworkSettings cannot save this port.
        HttpPortEditor(httpPort = 80, canEditStreamSetup = true, onNetworkChange = {}, onDismiss = {})
    }
}

@MjpegPreviews
@Composable
private fun BackgroundColorEditorPreview() {
    PreviewSettingEditor {
        BackgroundEditor(background = "#2064CA", onWebPageChange = {}, onDismiss = {})
    }
}

@MjpegCompactPreviews
@Composable
private fun StreamNameEditorPreview() {
    PreviewSettingEditor {
        StreamNameEditor(streamName = "Room 12 · سالانہ اجلاس", onWebPageChange = {}, onDismiss = {})
    }
}

@MjpegCompactPreviews
@Composable
private fun StreamNameBarEditorPreview() {
    PreviewSettingEditor {
        WebPagePlacementEditor(
            title = stringResource(StreamNamePlacementSearch.info.titleRes),
            description = stringResource(StreamNamePlacementSearch.info.summaryRes),
            layout = BlockLayout(Edge.Bottom, Presentation.Bar, autoHide = false),
            defaultLayout = WebPageSettings.DEFAULT_TITLE_LAYOUT,
            onLayoutChange = {},
            onDismiss = {},
        )
    }
}

@MjpegLargeTextPreviews
@Composable
private fun ControlsOverlayEditorPreview() {
    PreviewSettingEditor {
        WebPagePlacementEditor(
            title = stringResource(ControlsPlacementSearch.info.titleRes),
            description = stringResource(ControlsPlacementSearch.info.summaryRes),
            layout = BlockLayout(Edge.Top, Presentation.Overlay, autoHide = false),
            defaultLayout = WebPageSettings.DEFAULT_CONTROLS_LAYOUT,
            onLayoutChange = {},
            onDismiss = {},
        )
    }
}

@MjpegPreviews
@Composable
private fun NewPinOnOpenEditorPreview() {
    PreviewPinEditor(AccessSettings.PinPolicy.NewOnModuleStart, pinEnabled = true)
}

@MjpegCompactPreviews
@Composable
private fun PermanentPinEditorPreview() {
    PreviewPinEditor(AccessSettings.PinPolicy.Permanent, pinEnabled = true)
}

@MjpegCompactPreviews
@Composable
private fun PinProtectionOffEditorPreview() {
    PreviewPinEditor(AccessSettings.PinPolicy.Permanent, pinEnabled = false)
}

@MjpegPreviews
@Composable
private fun AutomaticPinProtectionOffEditorPreview() {
    PreviewPinEditor(AccessSettings.PinPolicy.NewOnModuleStart, pinEnabled = false)
}

@MjpegCompactPreviews
@Composable
private fun LockedPinEditorPreview() {
    PreviewPinEditor(AccessSettings.PinPolicy.Permanent, pinEnabled = true, canEditStreamSetup = false)
}

@Composable
private fun PreviewPinEditor(
    pinPolicy: AccessSettings.PinPolicy,
    pinEnabled: Boolean,
    canEditStreamSetup: Boolean = true,
) {
    PreviewSettingEditor {
        PinEditor(
            pin = SecretValue("012345"),
            pinPolicy = pinPolicy,
            pinEnabled = pinEnabled,
            canEditStreamSetup = canEditStreamSetup,
            hidePinOnCapture = false,
            onAccessChange = {},
            onDismiss = {},
        )
    }
}

@MjpegCompactPreviews
@Composable
private fun LimitPinAttemptsEditorPreview() {
    PreviewSettingEditor {
        LimitPinAttemptsEditor(blockMinutes = 15, canEditStreamSetup = true, onAccessChange = {}, onDismiss = {})
    }
}

@Composable
internal fun PreviewSettingEditor(content: @Composable () -> Unit) {
    MjpegPreviewTheme(SettingEditorPreviewHost, content)
}

// Mirror the app's sheet header without opening a separate preview window.
private object SettingEditorPreviewHost : ModalHost {
    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    override fun Modal(title: String, onDismissRequest: () -> Unit, content: @Composable () -> Unit) {
        Surface(color = BottomSheetDefaults.ContainerColor, shape = BottomSheetDefaults.ExpandedShape) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 1100.dp)
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                        .padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = title,
                        modifier = Modifier
                            .weight(1f)
                            .semantics { heading() },
                        style = MaterialTheme.typography.titleLarge,
                    )
                    IconButton(onClick = onDismissRequest) {
                        Icon(painterResource(R.drawable.mjpeg_icon_close), contentDescription = null)
                    }
                }
                content()
            }
        }
    }

    @Composable
    override fun ContentDialog(onDismissRequest: () -> Unit, content: @Composable () -> Unit) {
        content()
    }
}
