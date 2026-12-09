package io.screenstream.capture.device

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.screenstream.capture.CropInsetsPx
import org.junit.runner.RunWith
import kotlin.test.Test

@RunWith(AndroidJUnit4::class)
internal class ScreenCaptureProjectionReconfigurationTest {
    // Verification: IMG-02
    // Verification: SES-06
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

    // Verification: IMG-02
    // Verification: SES-03
    @Test
    fun invalidCropSuspendsAndRecoveryProducesFreshContent() = ProjectionCaptureFixture.history(
        "invalid-crop-recovery", listOf("valid-before", "invalid-crop", "recovered"),
    ) {
        val full = explicitHalfSizeStretchParameters()
        start(full)
        checkpoint("valid-before", full)
        invalidCropAndRecover("invalid-crop", full.copy(crop = CropInsetsPx(Int.MAX_VALUE, 0, 0, 0)), full)
    }
}
