package io.screenstream.capture.internal.capture

import android.opengl.EGL14
import android.opengl.GLES20
import android.os.Build
import android.view.Surface
import io.screenstream.capture.ScreenCaptureProblem
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
@LooperMode(LooperMode.Mode.PAUSED)
internal class CaptureOwnerApplyFailureTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    fun glCapacityDenialPreservesTheInstalledTargetAndReadablePlan() {
        CaptureOwnerFixture().use { fixture ->
            val opened = fixture.open()
            val denied = planWithUnsupportedOutput(fixture.initialPlan)

            assertIs<CaptureApplyResult.ResourceDenied>(fixture.applyPlan(denied))
            assertEquals(0, fixture.projectionPlatform.resizeCount)
            assertEquals(0, fixture.projectionPlatform.replacementSurfaceCount)
            fixture.assertOldTargetStillReadable(opened.sourceIdentity)
            fixture.retire()
            assertEquals(1, fixture.retirementEvents.count { it == RetirementEvent.ContextDestroyed })
        }
    }

    @Test
    fun bindingDisturbedDuringReadReturnInvalidatesApplyBeforeMutationOrCapacityDenial() {
        val bindingFailure = IllegalStateException("current display query failed")
        for (plan in listOf(capturePlan(4, 4, densityDpi = 480), capturePlan(6, 4), capturePlan(4, 4, outputWidthPx = 4097))) {
            for (failure in listOf(null, bindingFailure)) {
                CaptureOwnerFixture().use { fixture ->
                    val opened = fixture.open()
                    val source = opened.sourceIdentity
                    fixture.deliverSourceFrame()
                    val pixels = sentinelCarrier(fixture.initialPlan.rgbaLayout.byteCount)
                    val result = fixture.read(opened.plan, source, pixels) {
                        // A client can change EGL state while settling a detached read on the Capture lane.
                        if (failure == null) fixture.egl.binding.currentReadSurface = EGL14.EGL_NO_SURFACE
                        else fixture.egl.nextBindingFailure = failure
                        fixture.gles.graphics.beforeNameDeletion = { fail("GL deletion after binding loss") }
                        fixture.gles.graphics.beforeTextureCreation = { fail("GL allocation after binding loss") }
                    }
                    assertIs<CaptureReadResult.Filled>(result)
                    assertReadback(fixture.initialPlan, pixels)
                    fixture.factPort.onApplyResult = {
                        fixture.targetPlatform.listenerFor(fixture.initialSurfaceTexture).onFrameAvailable(fixture.initialSurfaceTexture)
                    }

                    val rejected = assertIs<CaptureApplyResult.Failed>(fixture.applyPlan(plan))
                    assertSame(ScreenCaptureProblem.InternalFailure, rejected.problem)
                    assertSame(CaptureFailureScope.OwnerInvalidated, rejected.scope)
                    if (failure != null) assertSame(failure, rejected.cause)
                    assertSame(source, fixture.factPort.sourceIdentities.single())
                    assertEquals(listOf(fixture.initialSurface), fixture.projectionPlatform.offeredSurfaces)
                    assertTrue(fixture.projectionPlatform.surfacesAtResize.isEmpty())
                    assertEquals(listOf(fixture.initialSurfaceTexture), fixture.targetPlatform.createdSurfaceTextures)
                    val loan = sentinelCarrier(fixture.initialPlan.rgbaLayout.byteCount)
                    val later = assertIs<CaptureReadResult.Failed>(fixture.read(opened.plan, source, loan))
                    assertSame(ScreenCaptureProblem.InternalFailure, later.problem)
                    assertSame(CaptureFailureScope.OwnerInvalidated, later.scope)
                    assertFalse(later.sourceMayHaveBeenConsumed)
                    assertFalse(later.sourceOpportunityAvailable)
                    assertUnusedCarrier(loan)
                    assertEquals(listOf(fixture.initialSurfaceTexture), fixture.targetPlatform.latchAttempts)
                    assertEquals(1, fixture.gles.readbackAttempts)
                    assertInvalidatedApply(fixture, opened.plan)
                    fixture.retire()
                    fixture.assertTargetRetiredAfterListenerFence()
                    fixture.assertEglRetired()
                    fixture.assertProjectionRetiredOnce()
                    fixture.assertQuitRequestedOnce()
                }
            }
        }
    }

    @Test
    fun earlyCandidateDenialOrConfigurationFailurePreservesTheOriginalAvailableFrame() {
        val denied = Surface.OutOfResourcesException("candidate texture denied")
        val configuration = IllegalStateException("candidate buffer size failed")
        for (failure in listOf(denied, configuration)) {
            CaptureOwnerFixture().use { fixture ->
                val source = fixture.open().sourceIdentity
                fixture.deliverSourceFrame()
                val target = fixture.targetPlatform
                if (failure === denied) target.onCreateSurfaceTexture = { throw denied }
                else target.onConfigureBuffer = { throw configuration }

                val result = fixture.applyPlan(fixture.replacementPlan)
                if (failure === denied) {
                    assertSame(failure, assertIs<CaptureApplyResult.ResourceDenied>(result).cause)
                    assertTrue(target.surfaceTextureReleaseAttempts.isEmpty())
                } else {
                    val failed = assertIs<CaptureApplyResult.Failed>(result)
                    assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
                    assertSame(CaptureFailureScope.OperationLocal, failed.scope)
                    assertSame(failure, failed.cause)
                    assertEquals(listOf(fixture.candidateSurfaceTexture), target.releasedSurfaceTextures)
                }
                assertEquals(listOf(target.candidate.textureName), fixture.gles.textureDeletionAttempts)
                assertEquals(listOf(fixture.initialSurface), fixture.projectionPlatform.offeredSurfaces)
                assertTrue(fixture.projectionPlatform.surfacesAtResize.isEmpty())
                val carrier = sentinelCarrier(fixture.initialPlan.rgbaLayout.byteCount)
                assertIs<CaptureReadResult.Filled>(fixture.read(fixture.initialPlan, source, carrier))
                assertReadback(fixture.initialPlan, carrier)
                assertEquals(listOf(fixture.initialSurfaceTexture), target.latchAttempts)
                fixture.retire()
                fixture.assertEglRetired()
            }
        }
    }

    @Test
    fun cleanCandidateRollbackPreservesTheInstalledTargetAndReadablePlan() {
        val denial = Surface.OutOfResourcesException("candidate Surface denied")
        val ordinary = IllegalStateException("candidate Surface creation failed")
        for (failure in listOf(denial, ordinary)) {
            CaptureOwnerFixture().use { fixture ->
                val opened = fixture.open()
                fixture.targetPlatform.candidate.surfaceCreationFailure = failure

                val result = fixture.applyPlan(fixture.replacementPlan)
                if (failure === denial) {
                    assertSame(denial, assertIs<CaptureApplyResult.ResourceDenied>(result).cause)
                } else {
                    val failed = assertIs<CaptureApplyResult.Failed>(result)
                    assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
                    assertSame(ordinary, failed.cause)
                    assertSame(CaptureFailureScope.OperationLocal, failed.scope)
                }
                assertEquals(listOf(fixture.candidateSurfaceTexture), fixture.targetPlatform.releasedSurfaceTextures)
                assertTrue(fixture.targetPlatform.releasedSurfaces.isEmpty())
                assertEquals(listOf(fixture.targetPlatform.candidate.textureName), fixture.gles.textureDeletionAttempts)
                assertEquals(0, fixture.projectionPlatform.resizeCount)
                assertEquals(0, fixture.projectionPlatform.replacementSurfaceCount)
                assertSame(fixture.initialSurface, fixture.projectionPlatform.attachedSurface)

                fixture.assertOldTargetStillReadable(opened.sourceIdentity)

                fixture.retire()

                assertEquals(listOf(fixture.initialSurface), fixture.targetPlatform.releasedSurfaces)
                assertEquals(
                    listOf(fixture.candidateSurfaceTexture, fixture.initialSurfaceTexture),
                    fixture.targetPlatform.releasedSurfaceTextures,
                )
                assertEquals(1, fixture.gles.textureDeletionAttempts.count { it == fixture.targetPlatform.initial.textureName })
                assertEquals(1, fixture.gles.textureDeletionAttempts.count { it == fixture.targetPlatform.candidate.textureName })
                assertEquals(1, fixture.projectionPlatform.releaseAttempts)
                assertEquals(1, fixture.retirementEvents.count { it == RetirementEvent.InitializationReleased })
            }
        }
    }

    @Test
    fun failedCandidateTextureRollbackInvalidatesCaptureAndPreventsReuse() {
        CaptureOwnerFixture().use { fixture ->
            val source = fixture.open().sourceIdentity
            val denial = Surface.OutOfResourcesException("candidate Surface denied")
            val releaseFailure = IllegalStateException("candidate SurfaceTexture release failed")
            fixture.targetPlatform.candidate.surfaceCreationFailure = denial
            fixture.targetPlatform.candidate.textureReleaseFailure = releaseFailure

            assertInvalidatingFailure(fixture.applyPlan(fixture.replacementPlan), denial)
            assertSame(
                fixture.candidateSurfaceTexture,
                fixture.targetPlatform.surfaceTextureReleaseAttempts.single(),
            )
            assertFalse(fixture.targetPlatform.releasedSurfaceTextures.contains(fixture.candidateSurfaceTexture))
            assertFalse(fixture.gles.textureDeletionAttempts.contains(fixture.targetPlatform.candidate.textureName))
            assertSame(fixture.initialSurface, fixture.projectionPlatform.attachedSurface)
            fixture.deliverSourceFrame()
            assertTrue(fixture.factPort.sourceIdentities.isEmpty())
            assertInvalidatedRead(fixture, fixture.initialPlan, source)
            assertInvalidatedApply(fixture, fixture.replacementPlan)

            fixture.retire()

            assertEquals(1, fixture.targetPlatform.surfaceTextureReleaseAttempts.count { it === fixture.candidateSurfaceTexture })
            assertEquals(listOf(fixture.initialSurface), fixture.targetPlatform.releasedSurfaces)
            assertEquals(listOf(fixture.initialSurfaceTexture), fixture.targetPlatform.releasedSurfaceTextures)
            assertFalse(fixture.gles.textureDeletionAttempts.contains(fixture.targetPlatform.candidate.textureName))
            assertHealthyEglRetirementBlocked(fixture)
            fixture.assertQuitRequestedOnce()
        }
    }

    @Test
    fun candidateGlesOutOfMemoryIsResourceExhaustionWithOrWithoutATextureName() {
        for (generatesName in listOf(true, false)) {
            CaptureOwnerFixture().use { fixture ->
                val opened = fixture.open()
                fixture.gles.nextAllocationError = GLES20.GL_OUT_OF_MEMORY
                fixture.gles.nextAllocationReturnsName = generatesName

                val failed = assertIs<CaptureApplyResult.Failed>(fixture.applyPlan(fixture.replacementPlan))
                assertSame(ScreenCaptureProblem.ResourceExhausted, failed.problem)
                assertSame(CaptureFailureScope.OwnerInvalidated, failed.scope)
                assertInvalidatedRead(fixture, fixture.initialPlan, opened.sourceIdentity)
                assertTrue(fixture.factPort.sourceIdentities.isEmpty())

                fixture.retire()
                assertTrue(fixture.gles.textureDeletionAttempts.isEmpty())
                assertEquals(1, fixture.retirementEvents.count { it == RetirementEvent.ContextDestroyed })
                assertEquals(1, fixture.retirementEvents.count { it == RetirementEvent.PbufferDestroyed })
                assertEquals(1, fixture.retirementEvents.count { it == RetirementEvent.ThreadReleased })
                assertTrue(fixture.factPort.captureFailures.isEmpty())
            }
        }
    }

    @Test
    fun androidCapacityDenialFollowedByRollbackGlesOutOfMemoryRemainsInternalFailure() {
        CaptureOwnerFixture().use { fixture ->
            val source = fixture.open().sourceIdentity
            val denial = Surface.OutOfResourcesException("candidate Surface denied")
            fixture.targetPlatform.candidate.surfaceCreationFailure = denial
            // Arm the fault at deletion of the exact candidate name, after successful creation and Android denial.
            fixture.gles.deletionError = { name ->
                if (name == fixture.targetPlatform.candidate.textureName) GLES20.GL_OUT_OF_MEMORY else GLES20.GL_NO_ERROR
            }

            assertInvalidatingFailure(fixture.applyPlan(fixture.replacementPlan), denial)
            assertInvalidatedRead(fixture, fixture.initialPlan, source)
            assertEquals(listOf(fixture.candidateSurfaceTexture), fixture.targetPlatform.releasedSurfaceTextures)
            fixture.retire()
            assertEquals(listOf(fixture.targetPlatform.candidate.textureName), fixture.gles.textureDeletionAttempts)
            assertEquals(1, fixture.retirementEvents.count { it == RetirementEvent.ContextDestroyed })
            assertEquals(1, fixture.retirementEvents.count { it == RetirementEvent.ThreadReleased })
        }
    }

    @Test
    fun outputDeletionErrorOrInsufficientReplacementColorDepthInvalidatesTheInstalledOwner() {
        for (failDeletion in listOf(false, true)) {
            CaptureOwnerFixture(replacementPlan = capturePlan(sourceWidthPx = 6, sourceHeightPx = 4, outputWidthPx = 3)).use { fixture ->
                val opened = fixture.open()
                fixture.deliverSourceFrame()
                val oldOutput = fixture.gles.outputTextures.single()
                val expectedProblem = if (failDeletion) {
                    // The replacement allocation succeeds before the group checks the old output's deletion error.
                    fixture.gles.deletionError = { name ->
                        if (name == oldOutput) GLES20.GL_INVALID_OPERATION else GLES20.GL_NO_ERROR
                    }
                    ScreenCaptureProblem.InternalFailure
                } else {
                    fixture.gles.graphics.outputRedBits = 6
                    ScreenCaptureProblem.CaptureUnavailable
                }

                val failure = assertIs<CaptureApplyResult.Failed>(fixture.applyPlan(fixture.replacementPlan))
                assertSame(expectedProblem, failure.problem)
                assertSame(CaptureFailureScope.OwnerInvalidated, failure.scope)
                assertEquals(0, fixture.projectionPlatform.replacementSurfaceCount)
                assertEquals(listOf(oldOutput), fixture.gles.textureDeletionAttempts)
                assertInvalidatedRead(fixture, fixture.initialPlan, opened.sourceIdentity)

                fixture.retire()
                assertEquals(listOf(oldOutput), fixture.gles.textureDeletionAttempts)
                fixture.assertProjectionRetiredOnce()
                fixture.assertEglRetired()
            }
        }
    }
}
