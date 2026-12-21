package io.screenstream.vnc.ui.settings

import androidx.compose.runtime.Composable
import io.screenstream.capture.ColorMode
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.FrameRate
import io.screenstream.capture.Mirror
import io.screenstream.capture.OutputSize
import io.screenstream.capture.Rotation
import io.screenstream.capture.SourceRegion
import io.screenstream.core.networkaddress.AddressCategory
import io.screenstream.core.networkaddress.AddressFamily
import io.screenstream.core.networkaddress.InterfaceType
import io.screenstream.core.networkaddress.NetworkAddressFilter
import io.screenstream.vnc.R
import io.screenstream.vnc.settings.AccessSettings
import io.screenstream.vnc.settings.ImageSettings
import io.screenstream.vnc.settings.NetworkSettings
import io.screenstream.vnc.settings.StreamBehaviorSettings
import io.screenstream.vnc.ui.VncCompactSettingsPreviews
import io.screenstream.vnc.ui.VncOverviewPreviews
import io.screenstream.vnc.ui.previewAttempt
import io.screenstream.vnc.ui.previewSettings
import io.screenstream.vnc.ui.previewTls
import kotlin.time.Duration.Companion.seconds

internal const val previewMaximumName = "Room 12 · سالانہ اجلاس · Product presentation and discussion hub"

@VncOverviewPreviews
@Composable
private fun VncSettingsPaneDefaultImagePreview() {
    PreviewSettingsPane(initiallyExpanded = setOf(SettingGroup.Image))
}

@VncCompactSettingsPreviews
@Composable
private fun VncSettingsPaneCustomImageDuringCapturePreview() {
    val image = ImageSettings(
        sourceRegion = SourceRegion.RightHalf,
        cropEnabled = true,
        cropInsets = CropInsetsPx(16, 48, 16, 48),
        outputSelection = ImageSettings.OutputSelection.TargetSize,
        targetSize = OutputSize.TargetSize(1920, 1080, OutputSize.ContentMode.Stretch),
        rotation = Rotation.Degrees270,
        mirror = Mirror.Horizontal,
        colorMode = ColorMode.Grayscale,
        frameRate = FrameRate.SamplingInterval(3600.seconds),
    )
    PreviewSettingsPane(
        settings = previewSettings.copy(image = image),
        setupEditable = false,
        attempt = previewAttempt,
        initiallyExpanded = setOf(SettingGroup.Image),
    )
}

@VncOverviewPreviews
@Composable
private fun VncSettingsPaneDefaultConnectionAndAccessPreview() {
    PreviewSettingsPane(
        settings = previewSettings.copy(name = "Android device"),
        initiallyExpanded = setOf(SettingGroup.Connection, SettingGroup.Access),
    )
}

@VncCompactSettingsPreviews
@Composable
private fun VncSettingsPaneLockedConnectionAndDeferredCertificatePreview() {
    val network = NetworkSettings(
        filter = NetworkAddressFilter(AddressFamily.entries.toSet(), InterfaceType.entries.toSet(), AddressCategory.entries.toSet()),
        port = NetworkSettings.PORT_RANGE.last,
    )
    val access = previewTls.copy(
        x509Plain = previewTls.x509Plain.copy(permanent = true),
        blockMinutes = AccessSettings.BLOCK_MINUTES_RANGE.last,
    )
    PreviewSettingsPane(
        initiallyExpanded = setOf(SettingGroup.Connection, SettingGroup.Access),
        settings = previewSettings.copy(network = network, access = access, name = previewMaximumName),
        setupEditable = false,
        attempt = previewAttempt,
        certificate = null,
        certificateWarning = R.string.vnc_certificate_deferred,
    )
}

@VncCompactSettingsPreviews
@Composable
private fun VncSettingsPaneAutomationAndUnavailableCertificatePreview() {
    val behavior = StreamBehaviorSettings(
        keepScreenAwake = true,
        addressLossTimeoutSeconds = StreamBehaviorSettings.ADDRESS_LOSS_TIMEOUT_SECONDS_RANGE.last,
        warnOnViewerDisconnect = false,
    )
    val access = previewTls.copy(
        x509Plain = previewTls.x509Plain.copy(permanent = true),
        limitFailedLogins = false,
        hidePasswordOnCaptureStart = false,
    )
    PreviewSettingsPane(
        settings = previewSettings.copy(behavior = behavior, access = access),
        initiallyExpanded = setOf(SettingGroup.Automation, SettingGroup.Access),
        certificate = null,
        certificateWarning = R.string.vnc_certificate_unavailable,
    )
}

@VncOverviewPreviews
@Composable
private fun VncSettingsPaneAccessSetupLockedPreview() {
    // Without an attempt the setup lock also disables opening the password editor.
    PreviewSettingsPane(setupEditable = false, certificate = null, initiallyExpanded = setOf(SettingGroup.Access))
}
