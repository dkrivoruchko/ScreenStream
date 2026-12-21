package io.screenstream.mjpeg.ui.settings

import androidx.compose.runtime.Composable
import io.screenstream.capture.ColorMode
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.FrameRate
import io.screenstream.capture.Mirror
import io.screenstream.capture.OutputSize
import io.screenstream.capture.Rotation
import io.screenstream.capture.SourceRegion
import io.screenstream.capture.jpeg.JpegBackendMode
import io.screenstream.core.networkaddress.AddressCategory
import io.screenstream.core.networkaddress.AddressFamily
import io.screenstream.core.networkaddress.InterfaceType
import io.screenstream.core.networkaddress.NetworkAddressFilter
import io.screenstream.mjpeg.settings.AccessSettings
import io.screenstream.mjpeg.settings.ImageSettings
import io.screenstream.mjpeg.settings.MjpegSettings
import io.screenstream.mjpeg.settings.NetworkSettings
import io.screenstream.mjpeg.settings.SecretValue
import io.screenstream.mjpeg.settings.StreamBehaviorSettings
import io.screenstream.mjpeg.settings.WebPageSettings
import io.screenstream.mjpeg.settings.WebPageSettings.BlockLayout
import io.screenstream.mjpeg.settings.WebPageSettings.Edge
import io.screenstream.mjpeg.settings.WebPageSettings.Presentation
import io.screenstream.mjpeg.ui.MjpegCompactSettingsPreviews
import io.screenstream.mjpeg.ui.MjpegConnectionSettingsPreviews
import io.screenstream.mjpeg.ui.MjpegImageSettingsPreviews
import io.screenstream.mjpeg.ui.MjpegPreviews
import io.screenstream.mjpeg.ui.MjpegTallCompactSettingsPreviews
import io.screenstream.mjpeg.ui.PreviewPane
import io.screenstream.mjpeg.ui.PreviewSettings
import io.screenstream.mjpeg.ui.settings.access.AccessSettingsGroup
import kotlin.time.Duration.Companion.milliseconds

@MjpegImageSettingsPreviews
@Composable
private fun DefaultImageSettingsPreview() {
    PreviewSettingsPane(initiallyExpanded = setOf(SettingSearchGroup.Image))
}

@MjpegCompactSettingsPreviews
@Composable
private fun CustomImageWhileStreamingPreview() {
    val image = ImageSettings(
        sourceRegion = SourceRegion.RightHalf,
        cropEnabled = true,
        cropInsets = CropInsetsPx(16, 24, 16, 8),
        outputSelection = ImageSettings.OutputSelection.TargetSize,
        targetSize = OutputSize.TargetSize(1920, 1080, OutputSize.ContentMode.Stretch),
        rotation = Rotation.Degrees90,
        mirror = Mirror.Vertical,
        colorMode = ColorMode.Grayscale,
        jpegQuality = 95,
        frameRate = FrameRate.SamplingInterval(1500.milliseconds),
        jpegBackendMode = JpegBackendMode.FrameworkOnly,
    )
    PreviewSettingsPane(
        data = MjpegSettings.Data(image = image, web = WebPageSettings()),
        editPolicy = MjpegSettings.EditPolicy.LiveOnly,
        initiallyExpanded = setOf(SettingSearchGroup.Image),
    )
}

@MjpegConnectionSettingsPreviews
@Composable
private fun DefaultConnectionAndAccessPreview() {
    PreviewSettingsPane(initiallyExpanded = setOf(SettingSearchGroup.Connection, SettingSearchGroup.Access))
}

@MjpegPreviews
@Composable
private fun PermanentPinAccessPreview() {
    PreviewSettings { settings ->
        PreviewPane {
            AccessSettingsGroup(
                accessSettings = AccessSettings(pinEnabled = true, pinPolicy = AccessSettings.PinPolicy.Permanent, pin = SecretValue("012345")),
                mjpegSettings = settings,
                editPolicy = MjpegSettings.EditPolicy.All,
                hidePinOnCapture = false,
                visibleSettings = null,
                expanded = true,
                onExpandedChange = {},
                onAccessSavingChange = {},
            )
        }
    }
}

@MjpegTallCompactSettingsPreviews
@Composable
private fun ProtectedAccessWithNameOffPreview() {
    PreviewSettingsPane(
        data = MjpegSettings.Data(
            web = WebPageSettings(title = "Room 12", titleEnabled = false),
            access = AccessSettings(pinEnabled = true, pin = SecretValue("012345")),
        ),
        initiallyExpanded = setOf(SettingSearchGroup.WebPage, SettingSearchGroup.Access),
    )
}

@MjpegTallCompactSettingsPreviews
@Composable
private fun AutomationAndCustomWebPagePreview() {
    val behavior = StreamBehaviorSettings(
        keepScreenAwake = true,
        stopOnScreenOff = false,
        addressLossTimeoutSeconds = 1800,
        postStopImage = StreamBehaviorSettings.PostStopImage.LastAvailableFrame,
        notifySlowViewers = true,
    )
    val page = WebPageSettings(
        background = "#2064CA",
        title = WebPageSettings.normalizeTitle("Room 12 · سالانہ اجلاس · Product presentation and discussion"),
        controlsLayout = BlockLayout(Edge.Bottom, Presentation.Bar, autoHide = false),
    )
    PreviewSettingsPane(
        data = MjpegSettings.Data(behavior = behavior, web = page),
        initiallyExpanded = setOf(SettingSearchGroup.Automation, SettingSearchGroup.WebPage),
    )
}

@MjpegCompactSettingsPreviews
@Composable
private fun ConnectionAndAccessWhileStreamingPreview() {
    val filter = NetworkAddressFilter(
        families = AddressFamily.entries.toSet(),
        interfaceTypes = InterfaceType.entries.toSet(),
        categories = AddressCategory.entries.toSet(),
    )
    val access = AccessSettings(
        pinEnabled = true,
        pinPolicy = AccessSettings.PinPolicy.Permanent,
        pin = SecretValue("012345"),
        blockMinutes = 60,
    )
    PreviewSettingsPane(
        data = MjpegSettings.Data(
            network = NetworkSettings(filter = filter, httpPort = 65535),
            access = access,
            web = WebPageSettings(),
        ),
        editPolicy = MjpegSettings.EditPolicy.LiveOnly,
        initiallyExpanded = setOf(SettingSearchGroup.Connection, SettingSearchGroup.Access),
    )
}
