package io.screenstream.capture

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

internal class PublicApiValuesContractTest {
    // Verification: API-01
    @Test
    fun parameterDefaultsAndPublicRotationDegreesAreExact() {
        val targetSizeDefaults = OutputSize.TargetSize(widthPx = 1920, heightPx = 1080)
        val defaults = ScreenCaptureParameters.DEFAULT

        assertEquals(OutputSize.ContentMode.AspectFit, targetSizeDefaults.contentMode)
        assertEquals(ScreenCaptureParameters(), defaults)
        assertEquals(SourceRegion.Full, defaults.sourceRegion)
        assertEquals(CropInsetsPx.ZERO, defaults.crop)
        assertEquals(OutputSize.ScaleFactor(0.5), defaults.outputSize)
        assertEquals(Rotation.Degrees0, defaults.rotation)
        assertEquals(Mirror.None, defaults.mirror)
        assertEquals(ColorMode.Color, defaults.colorMode)
        assertEquals(FrameRate.Auto, defaults.frameRate)

        assertEquals(
            listOf(0, 90, 180, 270),
            listOf(Rotation.Degrees0, Rotation.Degrees90, Rotation.Degrees180, Rotation.Degrees270).map { it.degrees },
        )
    }

    // Verification: API-01
    @Test
    fun parameterCopyReplacesSelectedSettingsAndRetainsTheOthers() {
        val custom = createStructuralParameters()
        val copied = custom.copy()

        assertNotSame(custom, copied)
        assertEquals(custom, copied)
        assertEquals(custom.hashCode(), copied.hashCode())
        val replacementRate = FrameRate.MaxFps(40)
        val updated = custom.copy(frameRate = replacementRate)
        assertEquals(replacementRate, updated.frameRate)
        assertEquals(custom.sourceRegion, updated.sourceRegion)
        assertEquals(custom.crop, updated.crop)
        assertEquals(custom.outputSize, updated.outputSize)
        assertEquals(custom.rotation, updated.rotation)
        assertEquals(custom.mirror, updated.mirror)
        assertEquals(custom.colorMode, updated.colorMode)
        assertEquals(FrameRate.SamplingInterval(1_500.milliseconds), custom.frameRate)

        assertNotEquals(custom, custom.copy(sourceRegion = SourceRegion.LeftHalf), "sourceRegion")
        assertNotEquals(custom, custom.copy(crop = CropInsetsPx.ZERO), "crop")
        assertNotEquals(custom, custom.copy(outputSize = OutputSize.ScaleFactor(1.0)), "outputSize")
        assertNotEquals(custom, custom.copy(rotation = Rotation.Degrees180), "rotation")
        assertNotEquals(custom, custom.copy(mirror = Mirror.Horizontal), "mirror")
        assertNotEquals(custom, custom.copy(colorMode = ColorMode.Color), "colorMode")
        assertNotEquals(custom, custom.copy(frameRate = FrameRate.MaxFps(60)), "frameRate")
    }

    // Verification: API-01
    @Test
    fun frameRateRangesMatchDocumentedLimits() {
        assertEquals(1..120, FrameRate.MAX_FPS_RANGE)
        assertEquals(1_000.milliseconds..3_600_000.milliseconds, FrameRate.SAMPLING_INTERVAL_RANGE)
    }

    // Verification: API-01
    @Test
    fun parameterAndGeometryValuesPreserveStructuralEquality() {
        assertStructuralValue { CaptureMetrics(widthPx = 1920, heightPx = 1080, densityDpi = 420) }
        assertStructuralValue { CropInsetsPx(left = 1, top = 2, right = 3, bottom = 4) }
        assertStructuralValue { OutputSize.ScaleFactor(factor = 0.75) }
        assertStructuralValue {
            OutputSize.TargetSize(
                widthPx = 1280,
                heightPx = 720,
                contentMode = OutputSize.ContentMode.Stretch,
            )
        }
        assertStructuralValue { FrameRate.MaxFps(fps = 60) }
        assertStructuralValue { FrameRate.SamplingInterval(interval = 1_500.milliseconds) }
        assertStructuralValue { ImageRect.create(leftPx = 1, topPx = 2, rightPx = 1279, bottomPx = 718) }
        assertStructuralValue { CaptureGeometry.create(widthPx = 1280, heightPx = 720, densityDpi = 320) }
        assertStructuralValue { ImageSize.create(widthPx = 640, heightPx = 360) }
        val metrics = CaptureMetrics(widthPx = 1920, heightPx = 1080, densityDpi = 420)
        assertVariantsDifferFromBaseline(
            metrics,
            CaptureMetrics(widthPx = 1921, heightPx = 1080, densityDpi = 420),
            CaptureMetrics(widthPx = 1920, heightPx = 1081, densityDpi = 420),
            CaptureMetrics(widthPx = 1920, heightPx = 1080, densityDpi = 421),
        )

        val crop = CropInsetsPx(left = 1, top = 2, right = 3, bottom = 4)
        assertVariantsDifferFromBaseline(
            crop,
            CropInsetsPx(left = 2, top = 2, right = 3, bottom = 4),
            CropInsetsPx(left = 1, top = 3, right = 3, bottom = 4),
            CropInsetsPx(left = 1, top = 2, right = 4, bottom = 4),
            CropInsetsPx(left = 1, top = 2, right = 3, bottom = 5),
        )

        val scaleFactor = OutputSize.ScaleFactor(factor = 0.75)
        assertVariantsDifferFromBaseline(scaleFactor, OutputSize.ScaleFactor(factor = 0.76))

        val targetSize = OutputSize.TargetSize(
            widthPx = 1280,
            heightPx = 720,
            contentMode = OutputSize.ContentMode.Stretch,
        )
        assertVariantsDifferFromBaseline(
            targetSize,
            OutputSize.TargetSize(1281, 720, OutputSize.ContentMode.Stretch),
            OutputSize.TargetSize(1280, 721, OutputSize.ContentMode.Stretch),
            OutputSize.TargetSize(1280, 720, OutputSize.ContentMode.AspectFit),
        )

        val maxFps = FrameRate.MaxFps(fps = 60)
        assertVariantsDifferFromBaseline(maxFps, FrameRate.MaxFps(fps = 61))

        val samplingInterval = FrameRate.SamplingInterval(interval = 1_500.milliseconds)
        assertVariantsDifferFromBaseline(
            samplingInterval,
            FrameRate.SamplingInterval(interval = 1_501.milliseconds),
        )

        val imageRect = ImageRect.create(leftPx = 1, topPx = 2, rightPx = 1279, bottomPx = 718)
        assertVariantsDifferFromBaseline(
            imageRect,
            ImageRect.create(leftPx = 2, topPx = 2, rightPx = 1279, bottomPx = 718),
            ImageRect.create(leftPx = 1, topPx = 3, rightPx = 1279, bottomPx = 718),
            ImageRect.create(leftPx = 1, topPx = 2, rightPx = 1280, bottomPx = 718),
            ImageRect.create(leftPx = 1, topPx = 2, rightPx = 1279, bottomPx = 719),
        )

        val geometry = CaptureGeometry.create(widthPx = 1280, heightPx = 720, densityDpi = 320)
        assertVariantsDifferFromBaseline(
            geometry,
            CaptureGeometry.create(widthPx = 1281, heightPx = 720, densityDpi = 320),
            CaptureGeometry.create(widthPx = 1280, heightPx = 721, densityDpi = 320),
            CaptureGeometry.create(widthPx = 1280, heightPx = 720, densityDpi = 321),
        )

        val imageSize = ImageSize.create(widthPx = 640, heightPx = 360)
        assertVariantsDifferFromBaseline(
            imageSize,
            ImageSize.create(widthPx = 641, heightPx = 360),
            ImageSize.create(widthPx = 640, heightPx = 361),
        )

    }

    // Verification: API-01
    @Test
    fun outputAndStateValuesPreserveStructuralEquality() {
        assertStructuralValue { createStructuralOutputInfo() }
        assertStructuralValue {
            ScreenCaptureState.Active.create(
                outputInfo = createStructuralOutputInfo(),
                isCapturedContentVisible = true,
            )
        }
        assertStructuralValue {
            ScreenCaptureState.Reconfiguring.create(
                requestedParameters = createStructuralParameters(),
                lastOutputInfo = createStructuralOutputInfo(),
                isCapturedContentVisible = false,
            )
        }
        assertStructuralValue {
            ScreenCaptureState.Suspended.create(
                requestedParameters = createStructuralParameters(),
                problem = ScreenCaptureProblem.ResourceExhausted,
                lastOutputInfo = createStructuralOutputInfo(),
                isCapturedContentVisible = null,
            )
        }
        assertStructuralValue {
            ScreenCaptureState.Stopped.create(
                reason = ScreenCaptureStopReason.ProjectionStopped,
                requestedParameters = createStructuralParameters(),
                lastOutputInfo = createStructuralOutputInfo(),
            )
        }
        assertStructuralValue {
            ScreenCaptureState.Failed.create(
                problem = ScreenCaptureProblem.InternalFailure,
                requestedParameters = createStructuralParameters(),
                lastOutputInfo = createStructuralOutputInfo(),
            )
        }

        val parameters = createStructuralParameters()
        val alternateParameters = parameters.copy(rotation = Rotation.Degrees180)
        val outputInfo = createStructuralOutputInfo()
        val alternateOutputInfo = createStructuralOutputInfo(parameters = alternateParameters)
        assertVariantsDifferFromBaseline(
            outputInfo,
            createStructuralOutputInfo(parameters = alternateParameters),
            createStructuralOutputInfo(
                captureGeometry = CaptureGeometry.create(widthPx = 1281, heightPx = 720, densityDpi = 320),
            ),
            createStructuralOutputInfo(
                appliedSourceRect = ImageRect.create(leftPx = 1, topPx = 2, rightPx = 1278, bottomPx = 718),
            ),
            createStructuralOutputInfo(finalImageSize = ImageSize.create(widthPx = 641, heightPx = 360)),
        )

        val active = ScreenCaptureState.Active.create(outputInfo, isCapturedContentVisible = true)
        assertVariantsDifferFromBaseline(
            active,
            ScreenCaptureState.Active.create(alternateOutputInfo, isCapturedContentVisible = true),
            ScreenCaptureState.Active.create(outputInfo, isCapturedContentVisible = false),
        )

        val reconfiguring = ScreenCaptureState.Reconfiguring.create(
            requestedParameters = parameters,
            lastOutputInfo = outputInfo,
            isCapturedContentVisible = false,
        )
        assertVariantsDifferFromBaseline(
            reconfiguring,
            ScreenCaptureState.Reconfiguring.create(
                alternateParameters,
                outputInfo,
                isCapturedContentVisible = false,
            ),
            ScreenCaptureState.Reconfiguring.create(
                parameters,
                alternateOutputInfo,
                isCapturedContentVisible = false,
            ),
            ScreenCaptureState.Reconfiguring.create(
                parameters,
                outputInfo,
                isCapturedContentVisible = true,
            ),
        )

        val suspended = ScreenCaptureState.Suspended.create(
            requestedParameters = parameters,
            problem = ScreenCaptureProblem.ResourceExhausted,
            lastOutputInfo = outputInfo,
            isCapturedContentVisible = null,
        )
        assertVariantsDifferFromBaseline(
            suspended,
            ScreenCaptureState.Suspended.create(
                alternateParameters,
                ScreenCaptureProblem.ResourceExhausted,
                outputInfo,
                isCapturedContentVisible = null,
            ),
            ScreenCaptureState.Suspended.create(
                parameters,
                ScreenCaptureProblem.InvalidRequest,
                outputInfo,
                isCapturedContentVisible = null,
            ),
            ScreenCaptureState.Suspended.create(
                parameters,
                ScreenCaptureProblem.ResourceExhausted,
                alternateOutputInfo,
                isCapturedContentVisible = null,
            ),
            ScreenCaptureState.Suspended.create(
                parameters,
                ScreenCaptureProblem.ResourceExhausted,
                outputInfo,
                isCapturedContentVisible = true,
            ),
        )

        val stopped = ScreenCaptureState.Stopped.create(
            reason = ScreenCaptureStopReason.ProjectionStopped,
            requestedParameters = parameters,
            lastOutputInfo = outputInfo,
        )
        assertVariantsDifferFromBaseline(
            stopped,
            ScreenCaptureState.Stopped.create(
                ScreenCaptureStopReason.Requested,
                parameters,
                outputInfo,
            ),
            ScreenCaptureState.Stopped.create(
                ScreenCaptureStopReason.ProjectionStopped,
                alternateParameters,
                outputInfo,
            ),
            ScreenCaptureState.Stopped.create(
                ScreenCaptureStopReason.ProjectionStopped,
                parameters,
                lastOutputInfo = null,
            ),
        )

        val failed = ScreenCaptureState.Failed.create(
            problem = ScreenCaptureProblem.InternalFailure,
            requestedParameters = parameters,
            lastOutputInfo = outputInfo,
        )
        assertVariantsDifferFromBaseline(
            failed,
            ScreenCaptureState.Failed.create(
                ScreenCaptureProblem.InvalidRequest,
                parameters,
                outputInfo,
            ),
            ScreenCaptureState.Failed.create(
                ScreenCaptureProblem.InternalFailure,
                alternateParameters,
                outputInfo,
            ),
            ScreenCaptureState.Failed.create(
                ScreenCaptureProblem.InternalFailure,
                parameters,
                lastOutputInfo = null,
            ),
        )
    }

    // Verification: API-01
    @Test
    fun statsValuesPreserveStructuralEquality() {
        assertStructuralValue { ScreenCaptureStats.create(5L, 4.milliseconds, 2L, 1L) }
        assertVariantsDifferFromBaseline(
            ScreenCaptureStats.create(5L, 4.milliseconds, 2L, 1L),
            ScreenCaptureStats.create(6L, 4.milliseconds, 2L, 1L),
            ScreenCaptureStats.create(5L, null, 2L, 1L),
            ScreenCaptureStats.create(5L, 4.milliseconds, 3L, 1L),
            ScreenCaptureStats.create(5L, 4.milliseconds, 2L, 3L),
        )
    }

    // Verification: API-01
    @Test
    fun diagnosticsPreserveIdentityEquality() {
        val diagnosticCause = IllegalStateException("diagnostic")
        assertIdentityValue {
            ScreenCaptureDiagnosticEvent.create(
                sequence = 1L,
                timestampEpochMillis = 2L,
                source = "source",
                eventName = "event",
                message = "message",
                cause = diagnosticCause,
            )
        }
    }

    // Verification: API-01
    @Test
    fun parameterNumericBoundariesAreInclusiveAndRejectAdjacentValues() {
        listOf(1, 120).forEach { fps ->
            assertEquals(fps, FrameRate.MaxFps(fps).fps)
        }
        listOf(0, 121).forEach { fps ->
            assertFailsWith<IllegalArgumentException> { FrameRate.MaxFps(fps) }
        }

        listOf(1_000L, 3_600_000L).forEach { millis ->
            assertEquals(millis.milliseconds, FrameRate.SamplingInterval(millis.milliseconds).interval)
        }
        listOf(999L, 3_600_001L).forEach { millis ->
            assertFailsWith<IllegalArgumentException> {
                FrameRate.SamplingInterval(millis.milliseconds)
            }
        }
        assertFailsWith<IllegalArgumentException> {
            FrameRate.SamplingInterval(Duration.INFINITE)
        }
    }

    // Verification: API-01
    @Test
    fun outputSizingRejectsInvalidScaleFactorsAndTargetDimensions() {
        listOf(Double.MIN_VALUE, 1.0, Double.MAX_VALUE).forEach { factor ->
            assertEquals(factor, OutputSize.ScaleFactor(factor).factor, 0.0)
        }
        listOf(0.0, -0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY).forEach { factor ->
            assertFailsWith<IllegalArgumentException> { OutputSize.ScaleFactor(factor) }
        }

        val largestTarget = OutputSize.TargetSize(widthPx = 1, heightPx = Int.MAX_VALUE)
        assertEquals(1, largestTarget.widthPx)
        assertEquals(Int.MAX_VALUE, largestTarget.heightPx)
        listOf(0, -1).forEach { invalid ->
            assertFailsWith<IllegalArgumentException> {
                OutputSize.TargetSize(widthPx = invalid, heightPx = 1)
            }
            assertFailsWith<IllegalArgumentException> {
                OutputSize.TargetSize(widthPx = 1, heightPx = invalid)
            }
        }
    }

    // Verification: API-01
    @Test
    fun cropAndGeometryEnforceValueAndContainmentRules() {
        assertEquals(CropInsetsPx.ZERO, CropInsetsPx(left = 0, top = 0, right = 0, bottom = 0))
        listOf(
            { CropInsetsPx(left = -1, top = 0, right = 0, bottom = 0) },
            { CropInsetsPx(left = 0, top = -1, right = 0, bottom = 0) },
            { CropInsetsPx(left = 0, top = 0, right = -1, bottom = 0) },
            { CropInsetsPx(left = 0, top = 0, right = 0, bottom = -1) },
        ).forEach { create ->
            assertFailsWith<IllegalArgumentException> { create() }
        }

        val metrics = CaptureMetrics(widthPx = 1, heightPx = Int.MAX_VALUE, densityDpi = 1)
        assertEquals(Int.MAX_VALUE, metrics.heightPx)
        assertPositiveGeometryTriplet { width, height, density -> CaptureMetrics(width, height, density) }
        assertPositiveGeometryTriplet { width, height, density -> CaptureGeometry.create(width, height, density) }

        assertEquals(Int.MAX_VALUE, ImageSize.create(1, Int.MAX_VALUE).heightPx)
        listOf(0, -1).forEach { invalid ->
            assertFailsWith<IllegalArgumentException> { ImageSize.create(invalid, 1) }
            assertFailsWith<IllegalArgumentException> { ImageSize.create(1, invalid) }
        }

        assertEquals(Int.MAX_VALUE, ImageRect.create(0, 0, 1, Int.MAX_VALUE).bottomPx)
        listOf(
            { ImageRect.create(-1, 0, 1, 1) },
            { ImageRect.create(0, -1, 1, 1) },
            { ImageRect.create(0, 0, 0, 1) },
            { ImageRect.create(1, 0, 1, 1) },
            { ImageRect.create(0, 0, 1, 0) },
            { ImageRect.create(0, 1, 1, 1) },
        ).forEach { create ->
            assertFailsWith<IllegalArgumentException> { create() }
        }

        val geometry = CaptureGeometry.create(widthPx = 4, heightPx = 3, densityDpi = 320)
        val finalSize = ImageSize.create(widthPx = 2, heightPx = 2)
        CaptureOutputInfo.create(
            parameters = ScreenCaptureParameters.DEFAULT,
            captureGeometry = geometry,
            appliedSourceRect = ImageRect.create(leftPx = 0, topPx = 0, rightPx = 4, bottomPx = 3),
            finalImageSize = finalSize,
        )
        assertFailsWith<IllegalArgumentException> {
            CaptureOutputInfo.create(
                ScreenCaptureParameters.DEFAULT,
                geometry,
                ImageRect.create(leftPx = 0, topPx = 0, rightPx = 5, bottomPx = 3),
                finalSize,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            CaptureOutputInfo.create(
                ScreenCaptureParameters.DEFAULT,
                geometry,
                ImageRect.create(leftPx = 0, topPx = 0, rightPx = 4, bottomPx = 4),
                finalSize,
            )
        }
    }

    // Verification: API-01
    @Test
    fun screenCaptureProblemValuesRemainComplete() {
        assertEquals(
            setOf(
                ScreenCaptureProblem.InvalidRequest,
                ScreenCaptureProblem.CaptureUnavailable,
                ScreenCaptureProblem.ResourceExhausted,
                ScreenCaptureProblem.InternalFailure,
                ScreenCaptureProblem.UnsupportedColorSpace,
            ),
            ScreenCaptureProblem.entries.toSet(),
        )
    }

    // Verification: API-01
    @Test
    fun statsDistinguishNoReadbackSampleFromMeasuredZero() {
        val unmeasured = ScreenCaptureStats.create(0L, null, 0L, 0L)
        val measuredZero = ScreenCaptureStats.create(0L, Duration.ZERO, 0L, 0L)
        assertNull(unmeasured.averageReadbackDuration)
        assertEquals(Duration.ZERO, measuredZero.averageReadbackDuration)
        assertNotEquals(unmeasured, measuredZero)
        assertFailsWith<IllegalArgumentException> { ScreenCaptureStats.create(-1L, null, 0L, 0L) }
        listOf((-1).milliseconds, Duration.INFINITE).forEach { invalid ->
            assertFailsWith<IllegalArgumentException> { ScreenCaptureStats.create(1L, invalid, 0L, 0L) }
        }
    }

    // Verification: API-01
    @Test
    fun dropTotalsSaturateAndRejectNegativeComponents() {
        val frameDrops = ScreenCaptureStats.create(0L, null, Long.MAX_VALUE, 1L)
        assertEquals(Long.MAX_VALUE, frameDrops.inputDropReasonCount)
        assertEquals(3L, ScreenCaptureStats.create(0L, null, 1L, 2L).inputDropReasonCount)
        assertFailsWith<IllegalArgumentException> { ScreenCaptureStats.create(0L, null, -1L, 0L) }
        assertFailsWith<IllegalArgumentException> { ScreenCaptureStats.create(0L, null, 0L, -1L) }
    }

    private fun assertPositiveGeometryTriplet(create: (Int, Int, Int) -> Any) {
        listOf(
            intArrayOf(0, 1, 1),
            intArrayOf(-1, 1, 1),
            intArrayOf(1, 0, 1),
            intArrayOf(1, -1, 1),
            intArrayOf(1, 1, 0),
            intArrayOf(1, 1, -1),
        ).forEach { values ->
            assertFailsWith<IllegalArgumentException> {
                create(values[0], values[1], values[2])
            }
        }
    }

    private fun assertStructuralValue(create: () -> Any) {
        val first = create()
        val second = create()

        assertNotSame(first, second)
        assertEquals(first, second)
        assertEquals(first.hashCode(), second.hashCode())
    }

    private fun assertVariantsDifferFromBaseline(baseline: Any, vararg variants: Any) {
        variants.forEach { variant -> assertNotEquals(baseline, variant) }
    }

    private fun assertIdentityValue(create: () -> Any) {
        val first = create()
        val second = create()

        assertNotSame(first, second)
        assertNotEquals(first, second)
    }

    private fun createStructuralParameters(): ScreenCaptureParameters = ScreenCaptureParameters(
        sourceRegion = SourceRegion.RightHalf,
        crop = CropInsetsPx(left = 1, top = 2, right = 3, bottom = 4),
        outputSize = OutputSize.TargetSize(
            widthPx = 1280,
            heightPx = 720,
            contentMode = OutputSize.ContentMode.Stretch,
        ),
        rotation = Rotation.Degrees270,
        mirror = Mirror.Vertical,
        colorMode = ColorMode.Grayscale,
        frameRate = FrameRate.SamplingInterval(interval = 1_500.milliseconds),
    )

    private fun createStructuralOutputInfo(
        parameters: ScreenCaptureParameters = createStructuralParameters(),
        captureGeometry: CaptureGeometry = CaptureGeometry.create(widthPx = 1280, heightPx = 720, densityDpi = 320),
        appliedSourceRect: ImageRect = ImageRect.create(leftPx = 1, topPx = 2, rightPx = 1279, bottomPx = 718),
        finalImageSize: ImageSize = ImageSize.create(widthPx = 640, heightPx = 360),
    ): CaptureOutputInfo =
        CaptureOutputInfo.create(
            parameters = parameters,
            captureGeometry = captureGeometry,
            appliedSourceRect = appliedSourceRect,
            finalImageSize = finalImageSize,
        )
}
