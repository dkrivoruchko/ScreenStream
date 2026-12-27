package io.screenstream.vnc.ui.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.IntSize
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.FrameRate
import io.screenstream.capture.OutputSize
import io.screenstream.core.networkaddress.AddressCategory
import io.screenstream.core.networkaddress.AddressFamily
import io.screenstream.core.networkaddress.InterfaceType
import io.screenstream.core.networkaddress.NetworkAddressFilter
import io.screenstream.vnc.R
import io.screenstream.vnc.access.CertificateDetails
import io.screenstream.vnc.settings.AccessSettings
import io.screenstream.vnc.settings.ImageSettings
import io.screenstream.vnc.settings.NetworkSettings
import io.screenstream.vnc.ui.VncCompactPreviews
import io.screenstream.vnc.ui.VncLargeTextPreviews
import io.screenstream.vnc.ui.VncPreviewTheme
import io.screenstream.vnc.ui.VncPreviews
import io.screenstream.vnc.ui.previewCertificate
import io.screenstream.vnc.ui.previewSettings
import io.screenstream.vnc.ui.previewTls
import io.screenstream.vnc.ui.settings.access.CertificateEditor
import io.screenstream.vnc.ui.settings.access.CertificateTab
import io.screenstream.vnc.ui.settings.access.LoginLimitEditor
import io.screenstream.vnc.ui.settings.access.PasswordEditor
import io.screenstream.vnc.ui.settings.access.PasswordEditorContent
import io.screenstream.vnc.ui.settings.automation.StopAfterAddressLossEditor
import io.screenstream.vnc.ui.settings.connection.NetworkFilterEditor
import io.screenstream.vnc.ui.settings.connection.PortEditor
import io.screenstream.vnc.ui.settings.connection.StreamNameEditor
import io.screenstream.vnc.ui.settings.images.CropEditor
import io.screenstream.vnc.ui.settings.images.FrameRateEditor
import io.screenstream.vnc.ui.settings.images.SizeEditor
import kotlin.time.Duration.Companion.seconds

private val screen = IntSize(1080, 2400)
private val permanentPassword = previewTls.copy(x509Plain = previewTls.x509Plain.copy(permanent = true))

@VncCompactPreviews
@Composable
private fun VncCropEditorInsetsPreview() {
    VncPreviewTheme { CropEditor(CropInsetsPx(16, 48, 32, 24), onImageChange = {}, onDismiss = {}) }
}

@VncCompactPreviews
@Composable
private fun VncCropEditorMissingLeftInsetPreview() {
    VncPreviewTheme {
        CropEditor(CropInsetsPx.ZERO, onImageChange = {}, leftDraft = "", onDismiss = {})
    }
}

@VncCompactPreviews
@Composable
private fun VncSizeEditorScale150PercentPreview() {
    VncPreviewTheme { SizeEditor(ImageSettings(scalePercent = 150.0), onImageChange = {}, screenSize = screen, onDismiss = {}) }
}

@VncCompactPreviews
@Composable
private fun VncSizeEditorStretchPreview() {
    val image = ImageSettings(
        outputSelection = ImageSettings.OutputSelection.TargetSize,
        targetSize = OutputSize.TargetSize(1440, 2560, OutputSize.ContentMode.Stretch),
    )
    VncPreviewTheme { SizeEditor(image, onImageChange = {}, screenSize = screen, onDismiss = {}) }
}

@VncPreviews
@Composable
private fun VncSizeEditorAspectFitPreview() {
    val image = ImageSettings(
        outputSelection = ImageSettings.OutputSelection.TargetSize,
        targetSize = OutputSize.TargetSize(1280, 720),
    )
    VncPreviewTheme { SizeEditor(image, onImageChange = {}, screenSize = screen, onDismiss = {}) }
}

@VncCompactPreviews
@Composable
private fun VncSizeEditorInvalidDimensionsPreview() {
    val image = ImageSettings(
        outputSelection = ImageSettings.OutputSelection.TargetSize,
        targetSize = OutputSize.TargetSize(1280, 720),
    )
    VncPreviewTheme {
        val invalidWidth = rememberEditorNumberFormat().format(8193)
        SizeEditor(image, onImageChange = {}, screenSize = screen, widthDraft = invalidWidth, heightDraft = "", onDismiss = {})
    }
}

@VncCompactPreviews
@Composable
private fun VncSizeEditorInvalidScalePreview() {
    VncPreviewTheme {
        val invalidScale = rememberEditorNumberFormat().format(201)
        SizeEditor(ImageSettings(), onImageChange = {}, screenSize = screen, scaleDraft = invalidScale, onDismiss = {})
    }
}

@VncCompactPreviews
@Composable
private fun VncFrameRateEditorAutoPreview() {
    VncPreviewTheme { FrameRateEditor(FrameRate.Auto, onImageChange = {}, onDismiss = {}) }
}

@VncPreviews
@Composable
private fun VncFrameRateEditorIntervalPreview() {
    VncPreviewTheme { FrameRateEditor(FrameRate.SamplingInterval(1.5.seconds), onImageChange = {}, onDismiss = {}) }
}

@VncCompactPreviews
@Composable
private fun VncFrameRateEditorInvalidFpsPreview() {
    VncPreviewTheme {
        val invalidFps = rememberEditorNumberFormat().format(FrameRate.MAX_FPS_RANGE.last + 1)
        FrameRateEditor(FrameRate.MaxFps(30), onImageChange = {}, fpsDraft = invalidFps, onDismiss = {})
    }
}

@VncCompactPreviews
@Composable
private fun VncFrameRateEditorInvalidIntervalPreview() {
    VncPreviewTheme {
        val invalidInterval = rememberEditorNumberFormat().format(3601)
        FrameRateEditor(FrameRate.SamplingInterval(60.seconds), onImageChange = {}, intervalDraft = invalidInterval, onDismiss = {})
    }
}

@VncPreviews
@Composable
private fun VncAddressLossTimeoutEditorPreview() {
    VncPreviewTheme { StopAfterAddressLossEditor(timeoutSeconds = 120, onBehaviorChange = {}, onDismiss = {}) }
}

@VncPreviews
@Composable
private fun VncNetworkFilterEditorDefaultPreview() {
    VncPreviewTheme { NetworkFilterEditor(NetworkSettings.DEFAULT_FILTER, onFilterChange = {}, onDismiss = {}) }
}

@VncCompactPreviews
@Composable
private fun VncNetworkFilterEditorIncompatiblePreview() {
    // A single selected chip in each group cannot be cleared, even when no address can match.
    val filter = NetworkAddressFilter(setOf(AddressFamily.Ipv6), setOf(InterfaceType.Vpn), setOf(AddressCategory.LinkLocal))
    VncPreviewTheme { NetworkFilterEditor(filter, onFilterChange = {}, onDismiss = {}) }
}

@VncPreviews
@Composable
private fun VncPortEditorEditablePreview() {
    VncPreviewTheme { PortEditor(NetworkSettings.DEFAULT_PORT, true, onPortChange = {}, onDismiss = {}) }
}

@VncCompactPreviews
@Composable
private fun VncPortEditorLockedInvalidDraftPreview() {
    VncPreviewTheme {
        // A draft can outlive the transition from editable setup to a locked port.
        PortEditor(
            port = NetworkSettings.DEFAULT_PORT,
            setupEditable = false,
            lockedByStream = true,
            onPortChange = {},
            initialInput = rememberEditorNumberFormat().format(NetworkSettings.PORT_RANGE.first - 1),
            onDismiss = {},
        )
    }
}

@VncCompactPreviews
@Composable
private fun VncStreamNameEditorMaximumLengthPreview() {
    VncPreviewTheme { StreamNameEditor(previewMaximumName, onChange = {}, onDismiss = {}) }
}

@VncPreviews
@Composable
private fun VncPasswordEditorAutomaticPreview() {
    VncPreviewTheme {
        PasswordEditor(previewSettings.access, onChange = {}, onDismiss = {})
    }
}

@VncPreviews
@Composable
private fun VncPasswordEditorPermanentRevealedPreview() {
    PermanentDraft(permanentPassword, text = "NewPreview123456", revealed = true)
}

@VncLargeTextPreviews
@Composable
private fun VncPasswordEditorEmptyVncAuthDraftPreview() {
    PermanentDraft(previewSettings.access, text = "")
}

@VncLargeTextPreviews
@Composable
private fun VncPasswordEditorPartialVncAuthDraftPreview() {
    PermanentDraft(previewSettings.access, text = "Short1")
}

@VncPreviews
@Composable
private fun VncPasswordEditorMissingPasswordPreview() {
    VncPreviewTheme {
        PasswordEditor(AccessSettings(), onChange = {}, onDismiss = {})
    }
}

@VncCompactPreviews
@Composable
private fun VncPasswordEditorReadOnlyDuringCapturePreview() {
    VncPreviewTheme {
        PasswordEditor(permanentPassword, setupEditable = false, onChange = {}, onDismiss = {})
    }
}

@Composable
private fun PermanentDraft(access: AccessSettings, text: String, revealed: Boolean = false) {
    VncPreviewTheme {
        PasswordEditorContent(
            access = access,
            setupEditable = true,
            permanent = true,
            staged = access.active.password,
            draft = remember { TextFieldState(text) },
            revealed = revealed,
            onToggleVisibility = {},
            onPolicyChange = {},
            onRegenerate = {},
            onDismiss = {},
        )
    }
}

@VncPreviews
@Composable
private fun VncLoginLimitEditorPreview() {
    VncPreviewTheme {
        LoginLimitEditor(
            blockMinutes = AccessSettings.DEFAULT_BLOCK_MINUTES,
            setupEditable = true,
            lockedByStream = false,
            onAccessChange = {},
            onDismiss = {},
        )
    }
}

@VncPreviews
@Composable
private fun VncCertificateEditorFingerprintPreview() {
    PreviewCertificateEditor()
}

@VncPreviews
@Composable
private fun VncCertificateEditorPemPreview() {
    PreviewCertificateEditor(tab = CertificateTab.Pem)
}

@VncCompactPreviews
@Composable
private fun VncCertificateEditorLockedPublicKeyPinPreview() {
    PreviewCertificateEditor(tab = CertificateTab.PublicKeyPin, lockedByStream = true)
}

@VncPreviews
@Composable
private fun VncCertificateEditorNoDetailsPreview() {
    PreviewCertificateEditor(certificate = null)
}

@VncPreviews
@Composable
private fun VncCertificateEditorDeferredPreview() {
    PreviewCertificateEditor(lockedByStream = true, certificateWarning = R.string.vnc_certificate_deferred)
}

@VncCompactPreviews
@Composable
private fun VncCertificateEditorConfirmReplacementPreview() {
    PreviewCertificateEditor(certificateWarning = R.string.vnc_certificate_unavailable, confirming = true)
}

@Composable
private fun PreviewCertificateEditor(
    tab: CertificateTab = CertificateTab.Fingerprint,
    lockedByStream: Boolean = false,
    @StringRes certificateWarning: Int? = null,
    certificate: CertificateDetails? = if (certificateWarning == null) previewCertificate else null,
    confirming: Boolean = false,
) {
    VncPreviewTheme {
        CertificateEditor(
            certificate = certificate,
            certificateWarning = certificateWarning,
            setupEditable = !lockedByStream,
            tab = tab,
            onTabChange = {},
            confirming = confirming,
            onConfirmingChange = {},
            onRegenerate = {},
            onDismiss = {},
        )
    }
}
