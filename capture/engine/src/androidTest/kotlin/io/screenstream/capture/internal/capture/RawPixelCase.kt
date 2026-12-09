package io.screenstream.capture.internal.capture

import android.os.Build
import io.screenstream.capture.ColorMode
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.internal.session.SessionPlanResolution
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The modeled SDK selects the input plan. [CanvasRendererFixture] uses the actual SDK for rendering. */
internal class RawPixelCase(
    val resolverSdkInt: Int,
    val oracleInput: RawPixelOracle.Input,
    val anchors: List<PixelAnchor> = emptyList(),
    val provisionalRequest: ScreenCaptureParameters? = null,
    val useGuardedCarrier: Boolean = false,
    val keepCurrentPlan: Boolean = false,
)

internal class PixelAnchor(
    val x: Int,
    val y: Int,
    val red: Int,
    val green: Int,
    val blue: Int,
)

internal fun identityPixelCase(name: String): RawPixelCase =
    fullCase(name, ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0)), 5, 3)

internal fun fullCase(
    name: String,
    parameters: ScreenCaptureParameters,
    outputWidthPx: Int,
    outputHeightPx: Int,
    anchors: List<PixelAnchor> = emptyList(),
    useGuardedCarrier: Boolean = false,
    keepCurrentPlan: Boolean = false,
    targetImage: RawPixelOracle.TargetImage = RawPixelOracle.fiveByThreeTarget,
): RawPixelCase = RawPixelCase(
    resolverSdkInt = Build.VERSION_CODES.S_V2,
    oracleInput = RawPixelOracle.Input(
        name = name,
        parameters = parameters,
        logicalWidthPx = 5,
        logicalHeightPx = 3,
        targetImage = targetImage,
        expectedTargetMode = RawPixelOracle.TargetMode.Full,
        expectedTargetWidthPx = 5,
        expectedTargetHeightPx = 3,
        expectedOutputWidthPx = outputWidthPx,
        expectedOutputHeightPx = outputHeightPx,
    ),
    anchors = anchors,
    useGuardedCarrier = useGuardedCarrier,
    keepCurrentPlan = keepCurrentPlan,
)

internal fun resolvePixelPlan(renderCase: RawPixelCase): CapturePlan {
    val oracleInput = renderCase.oracleInput
    val resolved = SessionPlanResolution.resolve(
        requestedParameters = renderCase.provisionalRequest ?: oracleInput.parameters,
        sourceWidthPx = oracleInput.logicalWidthPx,
        sourceHeightPx = oracleInput.logicalHeightPx,
        densityDpi = DENSITY_DPI,
        platformSdkInt = renderCase.resolverSdkInt,
        sourceDimensionsAreAuthoritative = renderCase.provisionalRequest == null,
    )
    val message = "${oracleInput.name}: unexpected resolution"
    val plan = if (renderCase.provisionalRequest == null) {
        assertIs<SessionPlanResolution.Definitive>(resolved, message).capturePlan
    } else {
        assertIs<SessionPlanResolution.Provisional>(resolved, message).capturePlan
    }
    val mode = when (oracleInput.expectedTargetMode) {
        RawPixelOracle.TargetMode.Full -> CaptureTargetMode.Full
        RawPixelOracle.TargetMode.Downscaled -> CaptureTargetMode.Downscaled
    }
    assertEquals(mode, plan.targetMode, "${oracleInput.name}: target mode")
    assertEquals(oracleInput.expectedTargetWidthPx, plan.minimumTargetWidthPx, "${oracleInput.name}: target width")
    assertEquals(oracleInput.expectedTargetHeightPx, plan.minimumTargetHeightPx, "${oracleInput.name}: target height")
    assertEquals(oracleInput.expectedOutputWidthPx, plan.outputWidthPx, "${oracleInput.name}: output width")
    assertEquals(oracleInput.expectedOutputHeightPx, plan.outputHeightPx, "${oracleInput.name}: output height")
    return plan
}

internal fun assertIdentityGrid(oracleInput: RawPixelOracle.Input, matrix: FloatArray) {
    val width = oracleInput.targetImage.widthPx
    val height = oracleInput.targetImage.heightPx
    for (y in 0 until height) {
        val v = (y + 0.5) / height
        val flippedV = 1.0 - v
        for (x in 0 until width) {
            val u = (x + 0.5) / width
            val mappedU = matrix[0] * u + matrix[4] * flippedV + matrix[12]
            val mappedV = matrix[1] * u + matrix[5] * flippedV + matrix[13]
            val errorX = abs(mappedU - u) * width
            val errorY = abs(mappedV - v) * height
            assertTrue(
                errorX <= GRID_TOLERANCE_TEXELS && errorY <= GRID_TOLERANCE_TEXELS,
                "${oracleInput.name}: identity-grid premise failed at ($x,$y), texel error=($errorX,$errorY), " +
                        "transform=${matrix.contentToString()}",
            )
        }
    }
}

internal fun assertReadbackPixels(
    renderCase: RawPixelCase,
    expected: RawPixelOracle.ExpectedImage,
    rendered: CanvasRendererFixture.Readback,
) {
    val oracleInput = renderCase.oracleInput
    assertIdentityGrid(oracleInput, rendered.transform)
    val tolerance = when (rendered.precision) {
        EglOwner.FragmentPrecision.High -> HIGH_PRECISION_TOLERANCE
        EglOwner.FragmentPrecision.Medium -> MEDIUM_PRECISION_TOLERANCE
    }
    val carrier = rendered.carrier
    val byteCount = expected.widthPx * expected.heightPx * 4
    assertTrue(carrier.isDirect && !carrier.isReadOnly, "${oracleInput.name}: writable direct readback")
    assertEquals(byteCount, carrier.capacity(), "${oracleInput.name}: carrier capacity")
    assertEquals(0, carrier.position(), "${oracleInput.name}: carrier position")
    assertEquals(byteCount, carrier.limit(), "${oracleInput.name}: carrier limit")
    for (y in 0 until expected.heightPx) {
        for (x in 0 until expected.widthPx) {
            val offset = ((y * expected.widthPx) + x) * 4
            val red = carrier.get(offset).toInt() and 0xFF
            val green = carrier.get(offset + 1).toInt() and 0xFF
            val blue = carrier.get(offset + 2).toInt() and 0xFF
            val alpha = carrier.get(offset + 3).toInt() and 0xFF
            val actualChannels = intArrayOf(red, green, blue)
            for (channel in 0..2) {
                val expectedChannel = expected.channelAt(x, y, channel)
                val error = abs(actualChannels[channel] - expectedChannel)
                assertTrue(
                    error <= tolerance,
                    "${oracleInput.name}: ${rendered.precision}, pixel=($x,$y), channel=$channel, expected=$expectedChannel, " +
                            "actual=${actualChannels[channel]}, tolerance=$tolerance",
                )
            }
            assertEquals(255, alpha, "${oracleInput.name}: pixel=($x,$y), alpha")
            if (oracleInput.parameters.colorMode == ColorMode.Grayscale) {
                assertEquals(red, green, "${oracleInput.name}: pixel=($x,$y), grayscale R/G")
                assertEquals(green, blue, "${oracleInput.name}: pixel=($x,$y), grayscale G/B")
            }
        }
    }
    for (anchor in renderCase.anchors) {
        val offset = ((anchor.y * expected.widthPx) + anchor.x) * 4
        val literalChannels = intArrayOf(anchor.red, anchor.green, anchor.blue)
        for (channel in 0..2) {
            assertEquals(
                literalChannels[channel],
                expected.channelAt(anchor.x, anchor.y, channel),
                "${oracleInput.name}: literal CPU anchor=(${anchor.x},${anchor.y}), channel=$channel",
            )
            val actual = carrier.get(offset + channel).toInt() and 0xFF
            val error = abs(actual - literalChannels[channel])
            assertTrue(
                error <= tolerance,
                "${oracleInput.name}: literal actual anchor=(${anchor.x},${anchor.y}), channel=$channel, " +
                        "expected=${literalChannels[channel]}, actual=$actual, tolerance=$tolerance",
            )
        }
        assertEquals(
            255,
            expected.channelAt(anchor.x, anchor.y, 3),
            "${oracleInput.name}: literal CPU anchor=(${anchor.x},${anchor.y}), alpha",
        )
        assertEquals(
            255,
            carrier.get(offset + 3).toInt() and 0xFF,
            "${oracleInput.name}: literal actual anchor=(${anchor.x},${anchor.y}), alpha",
        )
    }
}

private const val DENSITY_DPI = 320
private const val HIGH_PRECISION_TOLERANCE = 2
private const val MEDIUM_PRECISION_TOLERANCE = 6
private const val GRID_TOLERANCE_TEXELS = 1e-3
