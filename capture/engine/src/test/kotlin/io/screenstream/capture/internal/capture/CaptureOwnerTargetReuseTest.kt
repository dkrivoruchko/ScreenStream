package io.screenstream.capture.internal.capture

import android.os.Build
import io.screenstream.capture.ImageRect
import io.screenstream.capture.Rotation
import io.screenstream.capture.ScreenCaptureProblem
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
@LooperMode(LooperMode.Mode.PAUSED)
internal class CaptureOwnerTargetReuseTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    fun halfTurnReusesTheFullTargetAndSource() {
        CaptureOwnerFixture().use { fixture ->
            val opened = fixture.open()
            val compatiblePlan = capturePlan(
                sourceWidthPx = 4,
                sourceHeightPx = 4,
                rotation = Rotation.Degrees180,
            )

            val applied = assertIs<CaptureApplyResult.Applied>(fixture.applyPlan(compatiblePlan))
            assertSame(compatiblePlan, applied.plan)
            assertSame(opened.sourceIdentity, applied.sourceIdentity)
            assertSame(fixture.initialSurface, fixture.projectionPlatform.attachedSurface)
            assertEquals(0, fixture.projectionPlatform.replacementSurfaceCount)

            fixture.deliverSourceFrame(fixture.initialSurfaceTexture)
            assertSame(opened.sourceIdentity, fixture.factPort.sourceIdentities.single())

            fixture.retire()
        }
    }

    @Test
    fun halfSelectionChecksEdgeAlignmentAtTheRetainedExtentAfterShrink() {
        val halves = listOf(
            ImageRect.create(6, 0, 12, 12) to Rotation.Degrees0,
            ImageRect.create(0, 0, 6, 12) to Rotation.Degrees0,
            ImageRect.create(0, 6, 12, 12) to Rotation.Degrees90,
            ImageRect.create(0, 0, 12, 6) to Rotation.Degrees90,
        )
        for ((cut, rotation) in halves) {
            for (retained in listOf(8, 9)) {
                CaptureOwnerFixture(initialPlan = capturePlan(12, 12, CaptureTargetMode.Downscaled, retained, retained)).use { fixture ->
                    val opened = fixture.open()
                    val shrink = capturePlan(12, 12, CaptureTargetMode.Downscaled, 6, 6)
                    val shrunk = assertIs<CaptureApplyResult.Applied>(fixture.applyPlan(shrink))
                    assertSame(opened.sourceIdentity, shrunk.sourceIdentity)

                    val half = capturePlan(
                        12, 12, CaptureTargetMode.Downscaled, 6, 6,
                        outputWidthPx = 3,
                        rotation = rotation,
                        appliedSourceRect = cut,
                    )
                    val applied = assertIs<CaptureApplyResult.Applied>(fixture.applyPlan(half))
                    assertSame(half, applied.plan)
                    if (retained == 8) {
                        assertSame(opened.sourceIdentity, applied.sourceIdentity)
                        assertSame(fixture.initialSurface, fixture.projectionPlatform.attachedSurface)
                        assertEquals(DisplayConfiguration(8, 8, 320), fixture.projectionPlatform.configuredDisplay)
                    } else {
                        assertNotSame(opened.sourceIdentity, applied.sourceIdentity)
                        assertSame(fixture.candidateSurface, fixture.projectionPlatform.attachedSurface)
                        assertEquals(DisplayConfiguration(6, 6, 320), fixture.projectionPlatform.configuredDisplay)
                    }
                    fixture.retire()
                }
            }
        }
    }

    @Test
    fun shrinkAndRegrowthKeepTheSourceUntilTheRetainedTargetIsTooSmall() {
        val initialPlan = capturePlan(
            sourceWidthPx = 8,
            sourceHeightPx = 8,
            targetMode = CaptureTargetMode.Downscaled,
            targetWidthPx = 4,
            targetHeightPx = 4,
        )
        CaptureOwnerFixture(initialPlan = initialPlan).use { fixture ->
            val opened = fixture.open()
            assertEquals(DisplayConfiguration(4, 4, 320), fixture.projectionPlatform.configuredDisplay)
            val shrinkPlan = capturePlan(
                sourceWidthPx = 8,
                sourceHeightPx = 8,
                targetMode = CaptureTargetMode.Downscaled,
                targetWidthPx = 2,
                targetHeightPx = 2,
            )

            val shrink = assertIs<CaptureApplyResult.Applied>(fixture.applyPlan(shrinkPlan))
            assertSame(shrinkPlan, shrink.plan)
            assertSame(opened.sourceIdentity, shrink.sourceIdentity)
            assertSame(fixture.initialSurface, fixture.projectionPlatform.attachedSurface)
            assertEquals(DisplayConfiguration(4, 4, 320), fixture.projectionPlatform.configuredDisplay)
            assertEquals(0, fixture.projectionPlatform.resizeCount)

            val regrowthPlan = capturePlan(
                sourceWidthPx = 8,
                sourceHeightPx = 8,
                targetMode = CaptureTargetMode.Downscaled,
                targetWidthPx = 3,
                targetHeightPx = 3,
            )
            val regrowth = assertIs<CaptureApplyResult.Applied>(fixture.applyPlan(regrowthPlan))
            assertSame(regrowthPlan, regrowth.plan)
            assertSame(opened.sourceIdentity, regrowth.sourceIdentity)
            assertSame(fixture.initialSurface, fixture.projectionPlatform.attachedSurface)
            assertEquals(DisplayConfiguration(4, 4, 320), fixture.projectionPlatform.configuredDisplay)
            assertEquals(0, fixture.projectionPlatform.resizeCount)

            val growthPlan = capturePlan(
                sourceWidthPx = 8,
                sourceHeightPx = 8,
                targetMode = CaptureTargetMode.Downscaled,
                targetWidthPx = 6,
                targetHeightPx = 6,
            )
            val growth = assertIs<CaptureApplyResult.Applied>(fixture.applyPlan(growthPlan))
            assertSame(growthPlan, growth.plan)
            assertEquals(DisplayConfiguration(6, 6, 320), fixture.projectionPlatform.configuredDisplay)
            assertEquals(1, fixture.projectionPlatform.resizeCount)
            assertNotSame(opened.sourceIdentity, growth.sourceIdentity)
            assertSame(fixture.candidateSurface, fixture.projectionPlatform.attachedSurface)
            assertEquals(1, fixture.projectionPlatform.replacementSurfaceCount)
            assertEquals(listOf(fixture.initialSurface), fixture.targetPlatform.releasedSurfaces)
            assertEquals(listOf(fixture.initialSurfaceTexture), fixture.targetPlatform.releasedSurfaceTextures)
            assertSame(fixture.candidateSurface, fixture.projectionPlatform.surfacesAtResize.single())
            assertEquals(
                listOf(
                    BufferSize(fixture.initialSurfaceTexture, 4, 4),
                    BufferSize(fixture.candidateSurfaceTexture, 6, 6),
                ),
                fixture.targetPlatform.configuredBufferSizes,
            )

            // These callbacks run before availability is set, so coalescing cannot hide a wrong SurfaceTexture.
            fixture.deliverSourceFrame(fixture.candidateSurfaceTexture, callbackTexture = fixture.initialSurfaceTexture)
            fixture.deliverSourceFrame(fixture.initialSurfaceTexture)
            assertTrue(fixture.factPort.sourceIdentities.isEmpty())
            fixture.deliverSourceFrame(fixture.candidateSurfaceTexture)
            assertSame(growth.sourceIdentity, fixture.factPort.sourceIdentities.single())

            val initialBytes = ByteArray(growthPlan.rgbaLayout.byteCount) { (it + 1).toByte() }
            val staleCarrier = carrierContaining(initialBytes)
            val rejected = assertIs<CaptureReadResult.Failed>(fixture.read(growthPlan, opened.sourceIdentity, staleCarrier))
            assertSame(ScreenCaptureProblem.InternalFailure, rejected.problem)
            assertSame(CaptureFailureScope.OperationLocal, rejected.scope)
            assertFalse(rejected.sourceMayHaveBeenConsumed)
            assertFalse(rejected.sourceOpportunityAvailable)
            assertCarrierUnchanged(initialBytes, staleCarrier)
            assertTrue(fixture.targetPlatform.frameAccesses.isEmpty())
            assertEquals(0, fixture.gles.readbackAttempts)

            // No successor callback: the previous Read must have left this exact opportunity available.
            val currentCarrier = ByteBuffer.allocateDirect(growthPlan.rgbaLayout.byteCount)
            assertTrue(fixture.read(growthPlan, growth.sourceIdentity, currentCarrier) is CaptureReadResult.Filled)
            assertEquals(listOf(fixture.candidateSurfaceTexture), fixture.targetPlatform.latchAttempts)
            assertTrue(fixture.targetPlatform.frameAccesses.all { it === fixture.candidateSurfaceTexture })
            assertEquals(1, fixture.gles.readbackAttempts)
            assertReadback(growthPlan, currentCarrier)

            fixture.retire()

            assertEquals(
                listOf(fixture.initialSurface, fixture.candidateSurface),
                fixture.targetPlatform.surfaceReleaseAttempts,
            )
            assertEquals(
                listOf(fixture.initialSurface, fixture.candidateSurface),
                fixture.targetPlatform.releasedSurfaces,
            )
            assertEquals(
                listOf(fixture.initialSurfaceTexture, fixture.candidateSurfaceTexture),
                fixture.targetPlatform.releasedSurfaceTextures,
            )
            assertEquals(1, fixture.projectionPlatform.detachSurfaceCount)
            assertEquals(1, fixture.projectionPlatform.releaseAttempts)
            assertEquals(1, fixture.projectionPlatform.unregisterAttempts)
            assertEquals(1, fixture.projectionPlatform.stopCount)
        }
    }

    @Test
    fun changedSourceDimensionsReplaceTargetDespiteRetainedCapacity() {
        val initial = capturePlan(8, 8, CaptureTargetMode.Downscaled, 4, 4)
        val shrunk = capturePlan(2, 4, CaptureTargetMode.Downscaled, 1, 2)
        CaptureOwnerFixture(initialPlan = initial).use { fixture ->
            val opened = fixture.open()

            val applied = assertIs<CaptureApplyResult.Applied>(fixture.applyPlan(shrunk))
            assertSame(shrunk, applied.plan)
            assertNotSame(opened.sourceIdentity, applied.sourceIdentity)
            assertEquals(DisplayConfiguration(1, 2, 320), fixture.projectionPlatform.configuredDisplay)
            assertSame(fixture.candidateSurface, fixture.projectionPlatform.attachedSurface)
            assertEquals(listOf(fixture.initialSurface), fixture.targetPlatform.releasedSurfaces)
            fixture.deliverSourceFrame(fixture.initialSurfaceTexture)
            assertTrue(fixture.factPort.sourceIdentities.isEmpty())
            fixture.deliverSourceFrame(fixture.candidateSurfaceTexture)
            assertSame(applied.sourceIdentity, fixture.factPort.sourceIdentities.single())

            fixture.retire()
            assertEquals(listOf(fixture.initialSurface, fixture.candidateSurface), fixture.targetPlatform.releasedSurfaces)
            assertEquals(1, fixture.projectionPlatform.releaseAttempts)
        }
    }

    @Test
    fun modeRoundTripReplacesBothTargetsOnTheSameDisplay() {
        CaptureOwnerFixture(initialPlan = capturePlan(8, 8)).use { fixture ->
            val initial = fixture.open()
            val reduced = assertIs<CaptureApplyResult.Applied>(
                fixture.applyPlan(capturePlan(8, 8, CaptureTargetMode.Downscaled, 4, 4)),
            )
            val restored = assertIs<CaptureApplyResult.Applied>(fixture.applyPlan(capturePlan(8, 8)))
            assertNotSame(initial.sourceIdentity, reduced.sourceIdentity)
            assertNotSame(initial.sourceIdentity, restored.sourceIdentity)
            assertNotSame(reduced.sourceIdentity, restored.sourceIdentity)
            val display = fixture.projectionPlatform
            assertEquals(listOf(DisplayConfiguration(8, 8, 320)), display.creationRequests)
            assertEquals(DisplayConfiguration(8, 8, 320), display.configuredDisplay)
            assertEquals(listOf(fixture.candidateSurface, checkNotNull(display.attachedSurface)), display.surfacesAtResize)
            val textures = fixture.targetPlatform.createdSurfaceTextures
            assertEquals(listOf(fixture.initialSurfaceTexture, fixture.candidateSurfaceTexture), fixture.targetPlatform.releasedSurfaceTextures)
            fixture.deliverSourceFrame(textures.first())
            fixture.deliverSourceFrame(textures[1])
            fixture.deliverSourceFrame(textures.last())
            assertSame(restored.sourceIdentity, fixture.factPort.sourceIdentities.single())
            val carrier = sentinelCarrier(restored.plan.rgbaLayout.byteCount)
            assertIs<CaptureReadResult.Filled>(fixture.read(restored.plan, restored.sourceIdentity, carrier))
            assertReadback(restored.plan, carrier)
            assertSame(textures.last(), fixture.targetPlatform.latchAttempts.single())
            fixture.retire()
            assertEquals(textures, fixture.targetPlatform.releasedSurfaceTextures)
            assertEquals(display.offeredSurfaces, fixture.targetPlatform.releasedSurfaces)
            assertEquals(1, display.releaseAttempts)
        }
    }
}
