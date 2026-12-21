package io.screenstream.vnc.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModule.Ui.Section.Role
import io.screenstream.vnc.R
import io.screenstream.vnc.settings.AccessSettings
import io.screenstream.vnc.settings.VncSettings
import io.screenstream.vnc.ui.UiController.Action
import io.screenstream.vnc.ui.UiController.Address
import io.screenstream.vnc.ui.UiController.Statistics
import io.screenstream.vnc.ui.main.previewBlockedWifi
import io.screenstream.vnc.ui.main.previewFailedListeners
import io.screenstream.vnc.ui.main.previewIpv6Wifi
import io.screenstream.vnc.ui.main.previewLiveStatistics
import io.screenstream.vnc.ui.main.previewViewer
import io.screenstream.vnc.ui.main.previewWifi
import io.screenstream.vnc.ui.main.withAddresses
import kotlinx.coroutines.flow.MutableStateFlow

internal val previewInstanceId = StreamingModule.InstanceId(VncPreviewModuleId)
internal val previewAttempt = StreamingModule.CaptureAttemptId(previewInstanceId)
internal val previewReady = UiController.State(
    settings = previewSettings,
    setupEditable = true,
    action = Action.Start(enabled = true),
    addresses = listOf(previewWifi),
    certificate = previewCertificate,
    statistics = Statistics(outgoingBytesPerSecond = 0.0),
)
internal val previewStarting = previewReady.copy(setupEditable = false, action = Action.Busy, attempt = previewAttempt)
internal val previewStreaming = previewStarting.copy(
    action = Action.Stop(previewAttempt),
    statistics = Statistics(currentFps = 30.0, outgoingBytesPerSecond = 0.0),
)
private val tlsSettings = previewSettings.copy(access = previewTls)
private val pausedStatistics = Statistics(outgoingBytesPerSecond = 0.0)

internal class PreviewUiController(snapshot: UiController.State) : UiController {
    override val state = MutableStateFlow(snapshot)

    override fun start() = Unit
    override fun stop(attempt: StreamingModule.CaptureAttemptId) = Unit
    override fun retryListener(address: Address) = Unit
    override suspend fun editSetup(transform: VncSettings.Data.() -> VncSettings.Data): Boolean = false
    override suspend fun editLive(transform: VncSettings.Data.() -> VncSettings.Data): Boolean = false
    override suspend fun regenerateCertificate(): Boolean = false
}

@VncPreviews
@Composable
private fun VncOverviewDiscoveringAddressesPreview() {
    PreviewOverview(
        previewReady.copy(
            discovering = true,
            addresses = emptyList(),
            action = Action.Start(enabled = false),
            statistics = Statistics(),
        ),
    )
}

@VncOverviewPreviews
@Composable
private fun VncOverviewAndSettingsReadyPreview() {
    PreviewOverview(previewReady, showSettings = true)
}

@VncOverviewPreviews
@Composable
private fun VncOverviewAndSettingsStartingCaptureWithViewerPreview() {
    PreviewOverview(
        previewStarting.copy(statistics = Statistics(outgoingBytesPerSecond = 0.0, clients = listOf(previewViewer))),
        showSettings = true,
    )
}

@VncOverviewPreviews
@Composable
private fun VncOverviewAndSettingsStreamingWithTlsViewersPreview() {
    PreviewOverview(previewStreaming.copy(settings = tlsSettings, statistics = previewLiveStatistics), showSettings = true)
}

@VncPreviews
@Composable
private fun VncOverviewNoAddressesPreview() {
    PreviewOverview(previewReady.copy(addresses = emptyList(), action = Action.Start(enabled = false)))
}

@VncPreviews
@Composable
private fun VncOverviewPasswordUnavailablePreview() {
    PreviewOverview(
        previewReady.copy(
            settings = previewSettings.copy(access = AccessSettings()),
            action = Action.Start(enabled = false),
            addresses = listOf(previewBlockedWifi),
        ),
    )
}

@VncPreviews
@Composable
private fun VncOverviewCertificatePreparingPreview() {
    PreviewOverview(
        previewReady.copy(
            settings = tlsSettings,
            action = Action.Start(enabled = false),
            addresses = listOf(previewBlockedWifi),
            certificate = null,
        ),
    )
}

@VncPreviews
@Composable
private fun VncOverviewCertificateUnavailablePreview() {
    PreviewOverview(
        previewReady.copy(
            settings = tlsSettings,
            action = Action.Start(enabled = false),
            addresses = listOf(previewBlockedWifi),
            certificate = null,
            certificateWarning = R.string.vnc_certificate_unavailable,
        ),
    )
}

@VncPreviews
@Composable
private fun VncOverviewCertificateReplacementDeferredPreview() {
    // Existing viewers can stay connected while a retired key blocks new handshakes.
    val viewer = previewLiveStatistics.clients.first()
    PreviewOverview(
        previewStreaming.copy(
            settings = tlsSettings,
            addresses = listOf(previewBlockedWifi),
            stopSeconds = 42,
            certificate = null,
            certificateWarning = R.string.vnc_certificate_deferred,
            statistics = Statistics(
                currentFps = 30.0,
                outgoingBytesPerSecond = 1_250_000.0,
                clients = listOf(viewer),
                clientBytesPerSecond = mapOf(viewer.id to 1_250_000.0),
            ),
        ),
    )
}

@VncPreviews
@Composable
private fun VncOverviewCertificateLostWithoutViewersPreview() {
    PreviewOverview(
        previewStreaming.copy(
            settings = tlsSettings,
            addresses = listOf(previewBlockedWifi),
            stopSeconds = 42,
            certificate = null,
            certificateWarning = R.string.vnc_certificate_deferred,
        ),
    )
}

@VncCompactPreviews
@Composable
private fun VncOverviewSuspendedCaptureUnavailablePreview() {
    PreviewOverview(previewStreaming.copy(suspensionProblem = ScreenCaptureProblem.CaptureUnavailable, statistics = pausedStatistics))
}

@VncCompactPreviews
@Composable
private fun VncOverviewSuspendedInvalidRequestPreview() {
    PreviewOverview(previewStreaming.copy(suspensionProblem = ScreenCaptureProblem.InvalidRequest, statistics = pausedStatistics))
}

@VncCompactPreviews
@Composable
private fun VncOverviewSuspendedResourceExhaustedPreview() {
    PreviewOverview(previewStreaming.copy(suspensionProblem = ScreenCaptureProblem.ResourceExhausted, statistics = pausedStatistics))
}

@VncTallCompactPreviews
@Composable
private fun VncOverviewAllListenersFailedCountdownPreview() {
    PreviewOverview(
        previewStreaming.withAddresses(previewFailedListeners).copy(
            stopSeconds = 42,
            statistics = Statistics(currentFps = 0.0, outgoingBytesPerSecond = 0.0),
        ),
    )
}

@VncLargeTextPanePreviews
@Composable
private fun VncOverviewTlsStreamingOverIpv6Preview() {
    PreviewOverview(previewStreaming.copy(settings = tlsSettings).withAddresses(listOf(previewIpv6Wifi)))
}

@Composable
internal fun PreviewOverview(snapshot: UiController.State, showSettings: Boolean = false) {
    val controller = remember(snapshot) { PreviewUiController(snapshot) }
    VncContent(controller) { ui ->
        PreviewPane {
            ui.sections.forEach { if (showSettings || it.role == Role.Overview) it.content() }
            ui.CaptureActionButton(
                allowStart = true,
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .padding(vertical = 12.dp),
            )
        }
    }
}
