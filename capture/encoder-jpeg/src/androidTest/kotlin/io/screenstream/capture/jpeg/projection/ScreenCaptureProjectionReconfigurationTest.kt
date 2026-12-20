package io.screenstream.capture.jpeg.projection

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.screenstream.capture.CropInsetsPx
import org.junit.runner.RunWith
import kotlin.test.Test

@RunWith(AndroidJUnit4::class)
internal class ScreenCaptureProjectionReconfigurationTest {
    @Test
    fun qualityOnlyUpdatesPreserveGeometryAndDeliverRequestedQualityMetadata() = ProjectionCaptureFixture.history(
        "quality-only-reconfiguration", listOf("default-quality", "lower-quality", "default-restored"),
    ) {
        val parameters = explicitHalfSizeStretchParameters()
        start(parameters)
        checkpoint("default-quality", parameters)
        updateQualityAndCheckpoint("lower-quality", parameters, quality = 65)
        updateQualityAndCheckpoint("default-restored", parameters, quality = 80)
    }

    @Test
    fun invalidCropSuspendsAndRecoveryProducesFreshContent() = ProjectionCaptureFixture.history(
        "invalid-crop-recovery", listOf("valid-before", "invalid-crop", "recovered", "cropped", "full-restored"),
    ) {
        val validParameters = explicitHalfSizeStretchParameters()
        start(validParameters)
        checkpoint("valid-before", validParameters)
        invalidCropAndRecover("invalid-crop", validParameters.copy(crop = CropInsetsPx(Int.MAX_VALUE, 0, 0, 0)), validParameters)
        val crop = CropInsetsPx(left = display.width / 4, top = 0, right = 0, bottom = display.height / 3)
        updateAndCheckpoint("cropped", validParameters.copy(crop = crop))
        updateAndCheckpoint("full-restored", validParameters)
    }
}
