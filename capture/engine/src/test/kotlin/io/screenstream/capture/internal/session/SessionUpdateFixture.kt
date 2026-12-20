package io.screenstream.capture.internal.session

import android.os.Build
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.ProjectionPlatform
import io.screenstream.capture.sink.CaptureInputChange
import io.screenstream.capture.sink.RecordingRgbaSession
import kotlin.test.assertIs

internal suspend fun withConfiguredSession(
    platform: CapturePlatformFixture,
    sink: RecordingRgbaSession,
    metrics: CaptureMetrics = CaptureMetrics(8, 6, 320),
    projectionPlatform: ProjectionPlatform = platform.projectionPlatform,
    body: suspend SessionHarness.() -> Unit,
) {
    SessionHarness(
        platform = platform,
        metrics = metrics,
        platformSdkInt = Build.VERSION.SDK_INT,
        projectionPlatform = projectionPlatform,
        sinkSession = sink,
    ).use { harness ->
        try {
            harness.body()
        } finally {
            requestStopAndDrainSession(harness)
        }
    }
}

internal fun SessionHarness.activeState() = assertIs<ScreenCaptureState.Active>(session.state.value)

internal data class PauseFlags(val imageContinuityLost: Boolean, val frameRateChanged: Boolean)

internal fun RecordingRgbaSession.pauseFlags() = inputChanges.filterIsInstance<CaptureInputChange.Paused>().map {
    PauseFlags(it.imageContinuityLost, it.frameRateChanged)
}

internal fun croppedRightHalf() = ScreenCaptureParameters(
    crop = CropInsetsPx(4, 0, 0, 0),
    outputSize = OutputSize.TargetSize(4, 6, OutputSize.ContentMode.Stretch),
)
