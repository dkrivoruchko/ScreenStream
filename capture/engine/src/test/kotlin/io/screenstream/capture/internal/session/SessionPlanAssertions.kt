package io.screenstream.capture.internal.session

import android.os.Build
import io.screenstream.capture.CaptureGeometry
import io.screenstream.capture.ImageSize
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.internal.capture.CaptureTargetMode
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

internal fun resolveDefinitivePlan(
    parameters: ScreenCaptureParameters,
    widthPx: Int = 6,
    heightPx: Int = 4,
    densityDpi: Int = 320,
    platformSdkInt: Int = Build.VERSION_CODES.R,
): SessionPlanResolution.Definitive {
    val result = resolveWithAuthoritativeSize(parameters, widthPx, heightPx, densityDpi, platformSdkInt)
    val plan = assertIs<SessionPlanResolution.Definitive>(result)
    assertEquals(parameters, plan.outputInfo.parameters)
    assertEquals(CaptureGeometry.create(widthPx, heightPx, densityDpi), plan.outputInfo.captureGeometry)
    assertEquals(widthPx, plan.capturePlan.sourceWidthPx)
    assertEquals(heightPx, plan.capturePlan.sourceHeightPx)
    assertEquals(densityDpi, plan.capturePlan.densityDpi)
    assertEquals(parameters.rotation, plan.capturePlan.rotation)
    assertEquals(parameters.mirror, plan.capturePlan.mirror)
    assertEquals(parameters.colorMode, plan.capturePlan.colorMode)
    assertEquals(plan.outputInfo.appliedSourceRect, plan.capturePlan.appliedSourceRect)
    assertSame(plan.capturePlan.rgbaLayout, plan.rgbaLayout)
    val size = plan.outputInfo.finalImageSize
    assertEquals(size.widthPx, plan.rgbaLayout.widthPx)
    assertEquals(size.heightPx, plan.rgbaLayout.heightPx)
    assertEquals(size.widthPx * 4, plan.rgbaLayout.rowByteCount)
    assertEquals(size.widthPx.toLong() * size.heightPx * 4, plan.rgbaLayout.byteCount.toLong())
    return plan
}

internal fun resolveWithAuthoritativeSize(
    parameters: ScreenCaptureParameters,
    widthPx: Int,
    heightPx: Int,
    densityDpi: Int = 320,
    platformSdkInt: Int = Build.VERSION_CODES.R,
): SessionPlanResolution =
    SessionPlanResolution.resolve(
        requestedParameters = parameters,
        sourceWidthPx = widthPx,
        sourceHeightPx = heightPx,
        densityDpi = densityDpi,
        platformSdkInt = platformSdkInt,
        sourceDimensionsAreAuthoritative = true,
    )

internal fun assertImageSize(resolved: SessionPlanResolution.Definitive, widthPx: Int, heightPx: Int) {
    assertEquals(ImageSize.create(widthPx, heightPx), resolved.outputInfo.finalImageSize)
}

internal fun assertMinimumTarget(
    resolved: SessionPlanResolution.Resolved,
    targetMode: CaptureTargetMode,
    widthPx: Int,
    heightPx: Int,
) {
    val description = (resolved as? SessionPlanResolution.Definitive)?.outputInfo?.toString() ?: "Provisional capture"
    assertEquals(targetMode, resolved.capturePlan.targetMode, description)
    assertEquals(widthPx, resolved.capturePlan.minimumTargetWidthPx, description)
    assertEquals(heightPx, resolved.capturePlan.minimumTargetHeightPx, description)
}
