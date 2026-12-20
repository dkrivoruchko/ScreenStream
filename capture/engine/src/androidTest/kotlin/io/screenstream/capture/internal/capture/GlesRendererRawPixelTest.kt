package io.screenstream.capture.internal.capture

import android.graphics.Color
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.screenstream.capture.ColorMode
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.Mirror
import io.screenstream.capture.OutputSize
import io.screenstream.capture.Rotation
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.SourceRegion
import org.junit.runner.RunWith
import java.nio.Buffer
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/** Checks the pixels from real Canvas posts using the precision selected by the device. */
@RunWith(AndroidJUnit4::class)
internal class GlesRendererRawPixelTest {
    @Test
    fun eachRotationAndMirrorPlacesPixelsAtTheExpectedCoordinates() {
        val cases = mutableListOf<RawPixelCase>()
        val rotationCases = listOf(
            RotationCase(Rotation.Degrees0, outputWidthPx = 5, outputHeightPx = 3),
            RotationCase(Rotation.Degrees90, outputWidthPx = 3, outputHeightPx = 5),
            RotationCase(Rotation.Degrees180, outputWidthPx = 5, outputHeightPx = 3),
            RotationCase(Rotation.Degrees270, outputWidthPx = 3, outputHeightPx = 5),
        )
        for (rotationCase in rotationCases) {
            for (mirror in Mirror.entries) {
                cases += fullCase(
                    name = "rotation=${rotationCase.rotation},mirror=$mirror",
                    parameters = ScreenCaptureParameters(
                        outputSize = OutputSize.ScaleFactor(1.0),
                        rotation = rotationCase.rotation,
                        mirror = mirror,
                    ),
                    outputWidthPx = rotationCase.outputWidthPx,
                    outputHeightPx = rotationCase.outputHeightPx,
                )
            }
        }
        verifyCases(*cases.toTypedArray())
    }

    @Test
    fun halvesAndCropSelectTheExpectedPixelsFromAnOddWidthSource() {
        verifyCases(
            fullCase(
                name = "left-half",
                parameters = ScreenCaptureParameters(
                    sourceRegion = SourceRegion.LeftHalf,
                    outputSize = OutputSize.ScaleFactor(1.0),
                ),
                outputWidthPx = 2,
                outputHeightPx = 3,
            ),
            fullCase(
                name = "right-half",
                parameters = ScreenCaptureParameters(
                    sourceRegion = SourceRegion.RightHalf,
                    outputSize = OutputSize.ScaleFactor(1.0),
                ),
                outputWidthPx = 3,
                outputHeightPx = 3,
            ),
            fullCase(
                name = "crop-1-0-1-1",
                parameters = ScreenCaptureParameters(
                    crop = ASYMMETRIC_CROP,
                    outputSize = OutputSize.ScaleFactor(1.0),
                ),
                outputWidthPx = 3,
                outputHeightPx = 2,
            ),
        )
    }

    @Test
    fun scalingStretchAspectFitAndGrayscaleMatchTheReferencePixels() {
        verifyCases(
            fullCase(
                name = "scale-factor-2",
                parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(2.0)),
                outputWidthPx = 10,
                outputHeightPx = 6,
            ),
            fullCase(
                name = "stretch-8x8",
                parameters = ScreenCaptureParameters(
                    outputSize = OutputSize.TargetSize(8, 8, OutputSize.ContentMode.Stretch),
                ),
                outputWidthPx = 8,
                outputHeightPx = 8,
                useGuardedCarrier = true,
            ),
            fullCase(
                name = "aspect-fit-8x8",
                parameters = ScreenCaptureParameters(
                    outputSize = OutputSize.TargetSize(8, 8, OutputSize.ContentMode.AspectFit),
                ),
                outputWidthPx = 8,
                outputHeightPx = 5,
            ),
            fullCase(
                name = "grayscale-fractional-stretch",
                parameters = ScreenCaptureParameters(
                    outputSize = OutputSize.TargetSize(8, 8, OutputSize.ContentMode.Stretch),
                    colorMode = ColorMode.Grayscale,
                ),
                outputWidthPx = 8,
                outputHeightPx = 8,
            ),
        )
    }

    @Test
    fun magnificationRepeatsRetainedEdgePixelsWithoutBleedingAcrossCuts() {
        verifyCases(
            fullCase(
                name = "left-half-scale-2-retained-edge",
                parameters = ScreenCaptureParameters(
                    sourceRegion = SourceRegion.LeftHalf,
                    outputSize = OutputSize.ScaleFactor(2.0),
                ),
                outputWidthPx = 4,
                outputHeightPx = 6,
                anchors = listOf(
                    PixelAnchor(x = 3, y = 0, red = 179, green = 77, blue = 38),
                    PixelAnchor(x = 1, y = 0, red = 236, green = 19, blue = 10),
                ),
            ),
            fullCase(
                name = "crop-1-0-1-1-scale-2-retained-edges",
                parameters = ScreenCaptureParameters(
                    crop = ASYMMETRIC_CROP,
                    outputSize = OutputSize.ScaleFactor(2.0),
                ),
                outputWidthPx = 6,
                outputHeightPx = 4,
                anchors = listOf(
                    PixelAnchor(x = 0, y = 0, red = 179, green = 77, blue = 38),
                    PixelAnchor(x = 5, y = 0, red = 0, green = 255, blue = 255),
                    PixelAnchor(x = 0, y = 3, red = 64, green = 64, blue = 64),
                    PixelAnchor(x = 2, y = 1, red = 62, green = 42, blue = 35),
                ),
            ),
            fullCase(
                name = "crop-scale-2-rotated-mirrored-retained-edges",
                parameters = ScreenCaptureParameters(
                    crop = ASYMMETRIC_CROP,
                    outputSize = OutputSize.ScaleFactor(2.0),
                    rotation = Rotation.Degrees90,
                    mirror = Mirror.Horizontal,
                ),
                outputWidthPx = 4,
                outputHeightPx = 6,
                anchors = listOf(
                    PixelAnchor(x = 0, y = 0, red = 179, green = 77, blue = 38),
                    PixelAnchor(x = 0, y = 5, red = 0, green = 255, blue = 255),
                    PixelAnchor(x = 3, y = 0, red = 64, green = 64, blue = 64),
                    PixelAnchor(x = 1, y = 2, red = 62, green = 42, blue = 35),
                ),
            ),
            fullCase(
                name = "single-retained-pixel-scale-2",
                parameters = ScreenCaptureParameters(
                    crop = CropInsetsPx(left = 2, top = 1, right = 2, bottom = 1),
                    outputSize = OutputSize.ScaleFactor(2.0),
                ),
                outputWidthPx = 2,
                outputHeightPx = 2,
                anchors = listOf(
                    PixelAnchor(x = 0, y = 0, red = 128, green = 128, blue = 128),
                    PixelAnchor(x = 1, y = 0, red = 128, green = 128, blue = 128),
                    PixelAnchor(x = 0, y = 1, red = 128, green = 128, blue = 128),
                    PixelAnchor(x = 1, y = 1, red = 128, green = 128, blue = 128),
                ),
            ),
        )
    }

    @Test
    fun fullResolutionInputIsFilteredWhenTheTargetCannotShrink() {
        verifyCases(
            expandedFullCase(
                name = "full-closure-left-half-subscale",
                parameters = ScreenCaptureParameters(
                    sourceRegion = SourceRegion.LeftHalf,
                    outputSize = OutputSize.ScaleFactor(0.5),
                ),
                outputWidthPx = 3,
                outputHeightPx = 3,
            ),
            expandedFullCase(
                name = "full-closure-crop-subscale",
                parameters = ScreenCaptureParameters(
                    crop = ASYMMETRIC_CROP,
                    outputSize = OutputSize.ScaleFactor(0.5),
                ),
                outputWidthPx = 4,
                outputHeightPx = 3,
                anchors = listOf(PixelAnchor(x = 0, y = 2, red = 91, green = 27, blue = 197)),
            ),
            expandedFullCase(
                name = "full-stretch-before-api-32",
                resolverSdkInt = Build.VERSION_CODES.S,
                parameters = ScreenCaptureParameters(
                    outputSize = OutputSize.TargetSize(5, 3, OutputSize.ContentMode.Stretch),
                ),
                outputWidthPx = 5,
                outputHeightPx = 3,
            ),
            expandedFullCase(
                name = "full-closure-required-aspect-multiple",
                parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(0.9)),
                outputWidthPx = 9,
                outputHeightPx = 5,
            ),
        )
    }

    @Test
    fun downscaledInputPreservesOrientationCropAndFinalSizing() {
        val requestedParameters = ScreenCaptureParameters(
            outputSize = OutputSize.ScaleFactor(0.5),
            rotation = Rotation.Degrees90,
            mirror = Mirror.Horizontal,
        )
        verifyCases(
            downscaledCase("authoritative-downscaled-rotated-mirrored", requestedParameters, 3, 5),
            downscaledCase(
                "downscaled-cropped-right-half",
                ScreenCaptureParameters(
                    sourceRegion = SourceRegion.RightHalf,
                    crop = CropInsetsPx(left = 1, top = 0, right = 0, bottom = 2),
                    outputSize = OutputSize.ScaleFactor(0.5),
                ),
                outputWidthPx = 2,
                outputHeightPx = 2,
                anchors = listOf(
                    // Target column 3 begins with cyan next to excluded black. The excluded bottom row ends in yellow.
                    PixelAnchor(x = 0, y = 0, red = 0, green = 255, blue = 255),
                    PixelAnchor(x = 1, y = 1, red = 255, green = 255, blue = 255),
                ),
            ),
            downscaledCase(
                "downscaled-aspect-fit",
                ScreenCaptureParameters(outputSize = OutputSize.TargetSize(8, 2)),
                outputWidthPx = 3,
                outputHeightPx = 2,
            ),
            downscaledCase(
                "downscaled-stretch",
                ScreenCaptureParameters(outputSize = OutputSize.TargetSize(4, 3, OutputSize.ContentMode.Stretch)),
                outputWidthPx = 4,
                outputHeightPx = 3,
            ),
        )
    }

    @Test
    fun provisionalFullTargetSamplesTheColorCenterWithoutApplyingTheRequestedCrop() {
        val requestedParameters = ScreenCaptureParameters(
            outputSize = OutputSize.ScaleFactor(0.5),
            rotation = Rotation.Degrees90,
            mirror = Mirror.Horizontal,
        )
        val neutralProvisionalParameters = ScreenCaptureParameters(
            outputSize = OutputSize.TargetSize(1, 1, OutputSize.ContentMode.Stretch),
        )
        verifyCases(
            RawPixelCase(
                resolverSdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
                oracleInput = RawPixelOracle.Input(
                    name = "provisional-forced-full-leaf",
                    // The provisional plan renders a neutral 1x1 output from the full 10x6 target.
                    // Session admission and publication are outside this render.
                    parameters = neutralProvisionalParameters,
                    logicalWidthPx = 10,
                    logicalHeightPx = 6,
                    targetImage = RawPixelOracle.provisionalTarget,
                    expectedTargetMode = RawPixelOracle.TargetMode.Full,
                    expectedTargetWidthPx = 10,
                    expectedTargetHeightPx = 6,
                    expectedOutputWidthPx = 1,
                    expectedOutputHeightPx = 1,
                ),
                anchors = listOf(PixelAnchor(x = 0, y = 0, red = 255, green = 0, blue = 0)),
                provisionalRequest = requestedParameters.copy(
                    crop = CropInsetsPx(left = 4, top = 0, right = 0, bottom = 2),
                    colorMode = ColorMode.Grayscale,
                ),
            ),
        )
    }

    @Test
    fun translucentBlackCanvasPostProducesOpaqueBlack() {
        val renderCase = identityPixelCase("non-opaque-input")
        val oracleInput = renderCase.oracleInput
        val plan = resolvePixelPlan(renderCase)
        val rendered = CanvasRendererFixture().use { fixture ->
            fixture.render(plan, oracleInput.targetImage, oracleInput.name, canvasFillColor = Color.argb(0x40, 0, 0, 0))
        }

        assertIdentityGrid(oracleInput, rendered.transform)
        val byteCount = oracleInput.expectedOutputWidthPx * oracleInput.expectedOutputHeightPx * 4
        assertEquals(byteCount, rendered.carrier.capacity())
        assertEquals(0, rendered.carrier.position())
        assertEquals(byteCount, rendered.carrier.limit())
        // If the stack supplies opaque input, alpha passthrough would also pass this test.
        val opaqueBlack = ByteArray(byteCount) { if (it % 4 == 3) 0xFF.toByte() else 0 }
        assertContentEquals(opaqueBlack, ByteArray(byteCount) { rendered.carrier.get(it) })
    }

    @Test
    fun sameTargetApplyRestoresWholeSourceSampling() {
        val parameters = ScreenCaptureParameters(
            outputSize = OutputSize.TargetSize(8, 8, OutputSize.ContentMode.Stretch),
        )
        val cropped = parameters.copy(crop = CropInsetsPx(left = 1, top = 1, right = 1, bottom = 1))
        val grayscale = cropped.copy(colorMode = ColorMode.Grayscale)
        val wholeSourceAnchors = listOf(
            PixelAnchor(x = 0, y = 3, red = 255, green = 0, blue = 207),
            PixelAnchor(x = 3, y = 7, red = 61, green = 120, blue = 108),
        )
        // The center texel contributes under both mappings without changing the whole-source anchors.
        val cases = listOf(
            fullCase(
                "whole-source", parameters, 8, 8, wholeSourceAnchors,
                targetImage = RawPixelOracle.fiveByThreeTargetWithCenter(Color.RED),
            ),
            fullCase(
                "restricted-source", cropped, 8, 8,
                targetImage = RawPixelOracle.fiveByThreeTargetWithCenter(Color.GREEN),
            ),
            fullCase(
                "restricted-grayscale", grayscale, 8, 8,
                targetImage = RawPixelOracle.fiveByThreeTargetWithCenter(Color.YELLOW),
            ),
            fullCase(
                "restricted-grayscale-without-apply", grayscale, 8, 8,
                targetImage = RawPixelOracle.fiveByThreeTargetWithCenter(Color.MAGENTA),
                keepCurrentPlan = true,
            ),
            fullCase(
                "restored-whole-source", parameters, 8, 8, wholeSourceAnchors,
                targetImage = RawPixelOracle.fiveByThreeTargetWithCenter(Color.BLUE),
            ),
        )
        verifySequence("same-Target Apply", cases)
    }

    @Test
    fun equalByteReshapesReadEveryPixelIntoTheGuardedRange() {
        val horizontal = ScreenCaptureParameters(outputSize = OutputSize.TargetSize(2, 1, OutputSize.ContentMode.Stretch))
        val vertical = horizontal.copy(outputSize = OutputSize.TargetSize(1, 2, OutputSize.ContentMode.Stretch))
        // A horizontal read skips the center column. Change the whole input to distinguish the final post.
        val original = RawPixelOracle.fiveByThreeTarget
        val inverted = RawPixelOracle.TargetImage(
            5, 3, original.copyTopDownArgbPixels().map { it xor 0x00FFFFFF }.toIntArray(),
        )
        verifySequence(
            "equal-byte reshape",
            listOf(
                fullCase("two columns", horizontal, 2, 1),
                fullCase("two rows", vertical, 1, 2, targetImage = RawPixelOracle.fiveByThreeTargetWithCenter(Color.RED)),
                fullCase("two columns restored", horizontal, 2, 1, targetImage = inverted),
            ),
        )
    }

    private fun verifySequence(name: String, cases: List<RawPixelCase>) {
        class Frame(val case: RawPixelCase) {
            val plan = resolvePixelPlan(case)
            val expected = RawPixelOracle.expected(case.oracleInput)
            val loan = GuardedCarrier(plan.rgbaLayout.byteCount)
        }

        val frames = cases.map { Frame(it) }
        val posts = frames.mapIndexed { index, frame ->
            val case = frame.case
            val update = if (index == 0 || case.keepCurrentPlan) null else frame.plan
            CanvasRendererFixture.Post(case.oracleInput.targetImage, frame.loan.carrier, update)
        }
        CanvasRendererFixture().use { fixture ->
            val reads = fixture.renderSequence(frames.first().plan, posts, name)
            assertEquals(frames.size, reads.size, "$name readback count")
            frames.forEachIndexed { index, frame ->
                frame.loan.assertGuards(frame.case.oracleInput.name)
                assertReadbackPixels(frame.case, frame.expected, reads[index])
            }
        }
    }

    private fun expandedFullCase(
        name: String,
        parameters: ScreenCaptureParameters,
        outputWidthPx: Int,
        outputHeightPx: Int,
        anchors: List<PixelAnchor> = emptyList(),
        resolverSdkInt: Int = Build.VERSION_CODES.S_V2,
    ): RawPixelCase = RawPixelCase(
        resolverSdkInt = resolverSdkInt,
        oracleInput = RawPixelOracle.Input(
            name = name,
            parameters = parameters,
            logicalWidthPx = 10,
            logicalHeightPx = 6,
            targetImage = RawPixelOracle.expandedTenBySixTarget,
            expectedTargetMode = RawPixelOracle.TargetMode.Full,
            expectedTargetWidthPx = 10,
            expectedTargetHeightPx = 6,
            expectedOutputWidthPx = outputWidthPx,
            expectedOutputHeightPx = outputHeightPx,
        ),
        anchors = anchors,
    )

    private fun downscaledCase(
        name: String,
        parameters: ScreenCaptureParameters,
        outputWidthPx: Int,
        outputHeightPx: Int,
        anchors: List<PixelAnchor> = emptyList(),
    ): RawPixelCase = RawPixelCase(
        resolverSdkInt = Build.VERSION_CODES.S_V2,
        oracleInput = RawPixelOracle.Input(
            name = name,
            parameters = parameters,
            logicalWidthPx = 10,
            logicalHeightPx = 6,
            targetImage = RawPixelOracle.fiveByThreeTarget,
            expectedTargetMode = RawPixelOracle.TargetMode.Downscaled,
            expectedTargetWidthPx = 5,
            expectedTargetHeightPx = 3,
            expectedOutputWidthPx = outputWidthPx,
            expectedOutputHeightPx = outputHeightPx,
        ),
        anchors = anchors,
    )

    private fun verifyCases(vararg cases: RawPixelCase) {
        CanvasRendererFixture().use { fixture ->
            for (renderCase in cases) {
                val oracleInput = renderCase.oracleInput
                val expected = RawPixelOracle.expected(oracleInput)
                val plan = resolvePixelPlan(renderCase)
                val rendered = if (renderCase.useGuardedCarrier) {
                    val loan = GuardedCarrier(plan.rgbaLayout.byteCount)
                    fixture.render(plan, oracleInput.targetImage, oracleInput.name, loan.carrier).also {
                        loan.assertGuards(oracleInput.name)
                    }
                } else {
                    fixture.render(plan, oracleInput.targetImage, oracleInput.name)
                }
                assertReadbackPixels(renderCase, expected, rendered)
            }
        }
    }

    private class RotationCase(
        val rotation: Rotation,
        val outputWidthPx: Int,
        val outputHeightPx: Int,
    )

    private class GuardedCarrier(byteCount: Int) {
        private val endOfLoan = GUARD_SIZE + byteCount
        private val backing = ByteBuffer.allocateDirect(endOfLoan + GUARD_SIZE)
        val carrier: ByteBuffer

        init {
            for (offset in 0 until GUARD_SIZE) {
                backing.put(offset, GUARD_BYTE)
                backing.put(endOfLoan + offset, GUARD_BYTE)
            }
            val window = backing.duplicate()
            val range: Buffer = window
            range.position(GUARD_SIZE)
            range.limit(endOfLoan)
            carrier = window.slice()
        }

        fun assertGuards(caseName: String) {
            for (offset in 0 until GUARD_SIZE) {
                assertEquals(GUARD_BYTE, backing.get(offset), "$caseName: prefix guard byte $offset")
                assertEquals(GUARD_BYTE, backing.get(endOfLoan + offset), "$caseName: suffix guard byte $offset")
            }
        }
    }

    private companion object {
        private const val GUARD_SIZE = 16
        private const val GUARD_BYTE: Byte = 0x5A
        private val ASYMMETRIC_CROP = CropInsetsPx(left = 1, top = 0, right = 1, bottom = 1)
    }
}
