package io.screenstream.capture

import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.time.Duration.Companion.milliseconds

internal fun <T> assertStructuralEquality(create: () -> T, vararg variants: T) {
    val baseline = create()
    assertEqualWithHashCode(baseline, create())
    for (variant in variants) {
        assertNotEquals(baseline, variant)
        assertNotEquals(variant, baseline)
    }
}

internal fun <T> assertEqualWithHashCode(first: T, second: T) {
    assertEquals(first, second)
    assertEquals(second, first)
    assertEquals(first.hashCode(), second.hashCode())
}

internal fun nonDefaultParameters(
    region: SourceRegion = SourceRegion.RightHalf,
    crop: CropInsetsPx = CropInsetsPx(1, 2, 3, 4),
    size: OutputSize = OutputSize.TargetSize(640, 360, OutputSize.ContentMode.Stretch),
    rotation: Rotation = Rotation.Degrees270,
    mirror: Mirror = Mirror.Vertical,
    color: ColorMode = ColorMode.Grayscale,
    rate: FrameRate = FrameRate.SamplingInterval(1_500.milliseconds),
) = ScreenCaptureParameters(
    sourceRegion = region,
    crop = crop,
    outputSize = size,
    rotation = rotation,
    mirror = mirror,
    colorMode = color,
    frameRate = rate,
)

internal fun sampleOutput(
    parameters: ScreenCaptureParameters = nonDefaultParameters(),
    geometry: CaptureGeometry = CaptureGeometry.create(1280, 720, 320),
    rect: ImageRect = ImageRect.create(641, 2, 1277, 716),
    size: ImageSize = ImageSize.create(640, 360),
) = CaptureOutputInfo.create(parameters, geometry, rect, size)
