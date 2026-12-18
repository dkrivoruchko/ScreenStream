package io.screenstream.mjpeg.ui.settings

import android.content.res.Configuration
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import io.screenstream.capture.ColorMode
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.FrameRate
import io.screenstream.capture.Mirror
import io.screenstream.capture.OutputSize
import io.screenstream.capture.Rotation
import io.screenstream.capture.SourceRegion
import io.screenstream.capture.jpeg.JpegBackendMode
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.networkaddress.AddressCategory
import io.screenstream.mjpeg.networkaddress.AddressFamily
import io.screenstream.mjpeg.networkaddress.InterfaceType
import io.screenstream.mjpeg.networkaddress.NetworkAddressFilter
import io.screenstream.mjpeg.settings.ImageSettings
import io.screenstream.mjpeg.settings.NetworkSettings
import io.screenstream.mjpeg.settings.StreamBehaviorSettings
import io.screenstream.mjpeg.settings.WebPageSettings
import io.screenstream.mjpeg.settings.WebPageSettings.BlockLayout
import io.screenstream.mjpeg.settings.WebPageSettings.Edge
import io.screenstream.mjpeg.settings.WebPageSettings.Presentation
import io.screenstream.mjpeg.ui.PreviewEditorBody
import io.screenstream.mjpeg.ui.PreviewPane
import io.screenstream.mjpeg.ui.settings.automation.ImageAfterStopSettingItem
import io.screenstream.mjpeg.ui.settings.automation.KeepScreenAwakeSettingItem
import io.screenstream.mjpeg.ui.settings.automation.NotifySlowViewersSettingItem
import io.screenstream.mjpeg.ui.settings.automation.StopAfterAddressLossSettingItem
import io.screenstream.mjpeg.ui.settings.automation.StopWhenScreenTurnsOffSettingItem
import io.screenstream.mjpeg.ui.settings.connection.HttpPortSettingItem
import io.screenstream.mjpeg.ui.settings.connection.NetworkFilterSettingItem
import io.screenstream.mjpeg.ui.settings.images.CaptureAreaSettingItem
import io.screenstream.mjpeg.ui.settings.images.CropSettingItem
import io.screenstream.mjpeg.ui.settings.images.FrameRateSettingItem
import io.screenstream.mjpeg.ui.settings.images.GrayscaleSettingItem
import io.screenstream.mjpeg.ui.settings.images.JpegBackendSettingItem
import io.screenstream.mjpeg.ui.settings.images.JpegQualitySettingItem
import io.screenstream.mjpeg.ui.settings.images.MirrorSettingItem
import io.screenstream.mjpeg.ui.settings.images.RotationSettingItem
import io.screenstream.mjpeg.ui.settings.images.SizeSettingItem
import io.screenstream.mjpeg.ui.settings.webpage.BackgroundSettingItem
import io.screenstream.mjpeg.ui.settings.webpage.ControlsPlacementSearch
import io.screenstream.mjpeg.ui.settings.webpage.ControlsPlacementSettingItem
import io.screenstream.mjpeg.ui.settings.webpage.StreamNamePlacementSettingItem
import io.screenstream.mjpeg.ui.settings.webpage.StreamNameSettingItem
import io.screenstream.mjpeg.ui.settings.webpage.WebPagePlacementEditor
import kotlin.time.Duration.Companion.milliseconds

@Preview(name = "Automation fragment and connection · DE", widthDp = 360, locale = "de", fontScale = 1.15f)
@Composable
private fun AutomationConnectionPreview() {
    val filter = NetworkAddressFilter(
        families = AddressFamily.entries.toSet(),
        interfaceTypes = InterfaceType.entries.toSet(),
        categories = AddressCategory.entries.toSet(),
    )
    PreviewPane {
        PreviewGroup(SettingSearchGroup.Automation, R.drawable.mjpeg_icon_automation) {
            StopAfterAddressLossSettingItem(timeoutSeconds = 1800) {}
            HorizontalDivider()
            ImageAfterStopSettingItem(StreamBehaviorSettings.PostStopImage.LastAvailableFrame) {}
            HorizontalDivider()
            KeepScreenAwakeSettingItem(keepScreenAwake = true) {}
        }
        PreviewGroup(SettingSearchGroup.Connection, R.drawable.mjpeg_icon_settings_ethernet) {
            NetworkFilterSettingItem(filter) {}
            HorizontalDivider()
            HttpPortSettingItem(httpPort = 65535, canEditStreamSetup = false) {}
        }
    }
}

@Preview(name = "Connection · AR", widthDp = 280, locale = "ar", fontScale = 2f)
@Composable
private fun ConnectionNarrowPreview() {
    PreviewPane {
        PreviewGroup(SettingSearchGroup.Connection, R.drawable.mjpeg_icon_settings_ethernet) {
            NetworkFilterSettingItem(NetworkSettings.DEFAULT_FILTER) {}
            HorizontalDivider()
            HttpPortSettingItem(httpPort = 65535, canEditStreamSetup = true) {}
        }
    }
}

@Preview(name = "Automation switches · AR", widthDp = 320, locale = "ar", fontScale = 1.3f)
@Composable
private fun AutomationSwitchesPreview() {
    PreviewPane {
        PreviewGroup(SettingSearchGroup.Automation, R.drawable.mjpeg_icon_automation) {
            StopWhenScreenTurnsOffSettingItem(stopOnScreenOff = StreamBehaviorSettings.DEFAULT_STOP_ON_SCREEN_OFF) {}
            HorizontalDivider()
            NotifySlowViewersSettingItem(notifySlowViewers = StreamBehaviorSettings.DEFAULT_NOTIFY_SLOW_VIEWERS) {}
        }
    }
}

@Preview(name = "Image fragment · Geometry · RU", widthDp = 360, locale = "ru", fontScale = 1.15f)
@Composable
private fun GeometryRowsPreview() {
    val image = ImageSettings(
        sourceRegion = SourceRegion.LeftHalf,
        cropEnabled = true,
        cropInsets = CropInsetsPx(16, 24, 16, 8),
        outputSelection = ImageSettings.OutputSelection.TargetSize,
        targetSize = OutputSize.TargetSize(1920, 1080, OutputSize.ContentMode.Stretch),
        rotation = Rotation.Degrees90,
        mirror = Mirror.Horizontal,
    )
    PreviewPane {
        PreviewGroup(SettingSearchGroup.Image, R.drawable.mjpeg_icon_image) {
            CaptureAreaSettingItem(image.sourceRegion) {}
            HorizontalDivider()
            CropSettingItem(image.cropEnabled, image.cropInsets) {}
            HorizontalDivider()
            SizeSettingItem(image) {}
            HorizontalDivider()
            RotationSettingItem(image.rotation) {}
            HorizontalDivider()
            MirrorSettingItem(image.mirror) {}
        }
    }
}

@Preview(
    name = "Image fragment · Encoding · AR",
    widthDp = 320,
    locale = "ar",
    fontScale = 1.15f,
    uiMode = Configuration.UI_MODE_NIGHT_YES or Configuration.UI_MODE_TYPE_NORMAL,
)
@Composable
private fun EncodingRowsPreview() {
    PreviewPane {
        PreviewGroup(SettingSearchGroup.Image, R.drawable.mjpeg_icon_image) {
            GrayscaleSettingItem(ColorMode.Grayscale) {}
            HorizontalDivider()
            JpegQualitySettingItem(95) {}
            HorizontalDivider()
            FrameRateSettingItem(FrameRate.SamplingInterval(1500.milliseconds)) {}
            HorizontalDivider()
            JpegBackendSettingItem(JpegBackendMode.FrameworkOnly, canEditStreamSetup = false) {}
        }
    }
}

@Preview(name = "Web page settings · DE", widthDp = 320, locale = "de", fontScale = 1.15f)
@Composable
private fun WebRowsPreview() {
    PreviewPane {
        PreviewGroup(SettingSearchGroup.WebPage, R.drawable.mjpeg_icon_web) {
            BackgroundSettingItem("#2064CA") {}
            HorizontalDivider()
            StreamNameSettingItem("Konferenzraum Nord – Präsentation und Bildschirmfreigabe", nameEnabled = true) {}
            HorizontalDivider()
            StreamNamePlacementSettingItem(WebPageSettings.DEFAULT_TITLE_LAYOUT) {}
            HorizontalDivider()
            ControlsPlacementSettingItem(BlockLayout(Edge.Top, Presentation.Bar, autoHide = false)) {}
        }
    }
}

@Preview(name = "Web controls editor body · RU", widthDp = 320, heightDp = 540, locale = "ru", fontScale = 1.15f)
@Preview(locale = "ru", widthDp = 280, heightDp = 1100, fontScale = 2f)
@Composable
private fun WebPlacementBodyPreview() {
    PreviewEditorBody {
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
