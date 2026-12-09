package io.screenstream.capture.internal.capture

import android.graphics.SurfaceTexture
import android.hardware.DataSpace
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.spyk
import io.screenstream.capture.ColorMode
import io.screenstream.capture.ImageRect
import io.screenstream.capture.Mirror
import io.screenstream.capture.Rotation
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.internal.capture.SessionCaptureOwner.PostResult
import io.screenstream.capture.internal.runtime.HandlerTaskPoster
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
@LooperMode(LooperMode.Mode.PAUSED)
internal class SessionCaptureOwnerTargetReplacementTest {
    @get:Rule val eglSentinels = EglSentinelRule()

    // Verification: CAP-02
    // Verification: TGT-01
    @Test
    fun cleanCandidateRollbackPreservesTheInstalledTargetAndReadablePlan() {
        val denial = Surface.OutOfResourcesException("candidate Surface denied")
        val ordinary = IllegalStateException("candidate Surface creation failed")
        for (failure in listOf(denial, ordinary)) {
            val fixture = OwnerFixture()
            val opened = fixture.open()
            fixture.targetPlatform.candidateSurfaceCreationFailure = failure

            assertPostAccepted(fixture.owner.postApply(fixture.replacementPlan))
            fixture.awaitPostedCaptureWork()

            val result = fixture.factPort.applyResults.single()
            if (failure === denial) {
                assertSame(denial, (result as CaptureApplyResult.ResourceDenied).cause)
            } else {
                val failed = result as CaptureApplyResult.Failed
                assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
                assertSame(ordinary, failed.cause)
                assertSame(CaptureFailureScope.OperationLocal, failed.scope)
            }
            assertEquals(listOf(fixture.candidateSurfaceTexture), fixture.targetPlatform.releasedSurfaceTextures)
            assertTrue(fixture.targetPlatform.releasedSurfaces.isEmpty())
            assertEquals(listOf(CANDIDATE_OES_TEXTURE), fixture.gles.deletedTextures)
            assertEquals(0, fixture.projectionPlatform.resizeCount)
            assertEquals(0, fixture.projectionPlatform.replacementSurfaceCount)
            assertSame(fixture.initialSurface, fixture.projectionPlatform.platformAttachedSurface)

            fixture.assertOldTargetStillReadable(opened.sourceIdentity)

            fixture.owner.requestRetirement()
            fixture.awaitPostedCaptureWork()

            assertEquals(listOf(fixture.initialSurface), fixture.targetPlatform.releasedSurfaces)
            assertEquals(
                listOf(fixture.candidateSurfaceTexture, fixture.initialSurfaceTexture),
                fixture.targetPlatform.releasedSurfaceTextures,
            )
            assertEquals(1, fixture.gles.deletedTextures.count { it == INITIAL_OES_TEXTURE })
            assertEquals(1, fixture.gles.deletedTextures.count { it == CANDIDATE_OES_TEXTURE })
            assertEquals(1, fixture.projectionPlatform.releaseCount)
            assertEquals(1, fixture.egl.releaseInitializationCount)
        }
    }

    // Verification: TGT-04
    @Test
    fun rawOomeEscapesAtEachOpenSeamAndRetainsTheExactAcquiredPrefix() {
        for (seam in TargetOpenSeam.entries) {
            val failure = OutOfMemoryError("raw OOME at $seam")
            val fixture = RawTargetFixture(seam, failure)

            val thrown = assertFailsWith<OutOfMemoryError> {
                fixture.target.open(fixture.plan)
            }

            assertSame(failure, thrown)
            assertTrue(fixture.platform.releasedSurfaceTextures.isEmpty())
            assertTrue(fixture.gles.deletedTextures.isEmpty())

            val rollback = fixture.target.rollbackUnattached()
            assertNull(rollback.cleanupFailure)
            assertNull(rollback.residue)
            assertNull(fixture.target.rollbackUnattached().residue)
            assertEquals(listOf(INITIAL_OES_TEXTURE), fixture.gles.deletedTextures)
            val acquiredTextures = if (seam == TargetOpenSeam.CreateSurfaceTexture) emptyList() else listOf(fixture.surfaceTexture)
            assertEquals(acquiredTextures, fixture.platform.releasedSurfaceTextures)

            val eglRetirement = fixture.eglOwner.close(
                allowInitializationRelease = !fixture.target.blocksEglInitializationRelease,
            )
            assertNull(eglRetirement.cleanupFailure)
            assertNull(eglRetirement.residue)
        }
    }

    // Verification: TGT-01
    // Verification: TGT-02
    @Test
    fun candidateSurfaceDenialWithFailedTextureRollbackInvalidatesOwnerAndRetainsResidue() {
        val fixture = OwnerFixture()
        fixture.open()
        val denial = Surface.OutOfResourcesException("candidate Surface denied")
        val releaseFailure = IllegalStateException("candidate SurfaceTexture release failed")
        fixture.targetPlatform.candidateSurfaceCreationFailure = denial
        fixture.targetPlatform.candidateSurfaceTextureReleaseFailure = releaseFailure

        assertPostAccepted(fixture.owner.postApply(fixture.replacementPlan))
        fixture.awaitPostedCaptureWork()

        assertInvalidatingFailure(fixture.factPort.applyResults.single(), denial)
        assertSame(
            fixture.candidateSurfaceTexture,
            fixture.targetPlatform.surfaceTextureReleaseAttempts.single(),
        )
        assertFalse(fixture.targetPlatform.releasedSurfaceTextures.contains(fixture.candidateSurfaceTexture))
        assertFalse(fixture.gles.deletedTextures.contains(CANDIDATE_OES_TEXTURE))
        assertSame(fixture.initialSurface, fixture.projectionPlatform.platformAttachedSurface)

        fixture.owner.requestRetirement()
        fixture.awaitPostedCaptureWork()

        assertEquals(1, fixture.targetPlatform.surfaceTextureReleaseAttempts.count { it === fixture.candidateSurfaceTexture })
        assertEquals(listOf(fixture.initialSurface), fixture.targetPlatform.releasedSurfaces)
        assertEquals(listOf(fixture.initialSurfaceTexture), fixture.targetPlatform.releasedSurfaceTextures)
        assertFalse(fixture.gles.deletedTextures.contains(CANDIDATE_OES_TEXTURE))
        assertHealthyEglRetirementBlocked(fixture)
        assertEquals(1, fixture.captureThreadQuitCount)
    }

    // Verification: CAP-01
    // Verification: CAP-03
    // Verification: TGT-02
    @Test
    fun displayReleaseOrAbsenceMustBelongToTheTargetsProjection() {
        val handler = Handler(Looper.getMainLooper())

        fun projectionOwner(fixture: OwnerFixture): ProjectionOwner = ProjectionOwner(
            projection = fixture.projection,
            projectionCallbackHandler = handler,
            callbackSink = mockk(),
            callbackBoundary = mockk(),
            platform = fixture.projectionPlatform,
            stopCompletion = ProjectionStopCompletion(),
        )

        for (hasDisplay in listOf(false, true)) {
            val fixture = OwnerFixture()
            val foreignFixture = OwnerFixture()
            val projection = projectionOwner(fixture)
            val foreignProjection = projectionOwner(foreignFixture)
            val egl = EglOwner(fixture.egl.platform, fixture.gles.platform)
            egl.open()
            val target = TargetOwner(
                captureHandler = handler,
                eglOwner = egl,
                frameSignalSink = { error("Unexpected source callback") },
                callbackBoundary = mockk(),
                expectedProjectionToken = projection.token,
                platformSdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
                platform = fixture.targetPlatform,
            )
            val plan = fixture.initialPlan
            target.open(plan)
            target.installListener()

            for ((owner, surface) in listOf(projection to target.producerSurface, foreignProjection to foreignFixture.initialSurface)) {
                assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.registerCallback())
                if (hasDisplay) {
                    val result = owner.createVirtualDisplay(target.targetWidthPx, target.targetHeightPx, plan.densityDpi)
                    assertSame(ProjectionOwner.VirtualDisplayCreationResult.Created, result)
                    assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.attachInitialSurface(surface))
                }
            }

            val listenerRemoval = target.fenceAndRemoveListener()
            assertNull(listenerRemoval.failure)
            val foreignProof = checkNotNull(foreignProjection.retireDisplay(foreignFixture.initialSurface).releaseProof)
            val rejected = target.releaseAfterDisplayRelease(listenerRemoval.proof, foreignProof)
            assertIs<CapturePhysicalException>(rejected.cleanupFailure)
            assertSame(rejected.cleanupFailure, rejected.residue)
            assertTrue(fixture.targetPlatform.surfaceReleaseAttempts.isEmpty())
            assertTrue(fixture.targetPlatform.surfaceTextureReleaseAttempts.isEmpty())
            assertTrue(fixture.gles.deletedTextures.isEmpty())

            val ownProof = checkNotNull(projection.retireDisplay(target.retirementSurface).releaseProof)
            val released = target.releaseAfterDisplayRelease(listenerRemoval.proof, ownProof)
            assertNull(released.cleanupFailure)
            assertNull(released.residue)
            assertEquals(listOf(fixture.initialSurface), fixture.targetPlatform.releasedSurfaces)
            assertEquals(listOf(fixture.initialSurfaceTexture), fixture.targetPlatform.releasedSurfaceTextures)
            assertEquals(listOf(INITIAL_OES_TEXTURE), fixture.gles.deletedTextures)
            assertNull(egl.close(allowInitializationRelease = !target.blocksEglInitializationRelease).residue)
        }
    }

    // Verification: TGT-02
    @Test
    fun ambiguousReplacementRequiresDisplayReleaseProofBeforeEitherTargetCanRetire() {
        for (releaseReturns in listOf(true, false)) {
            val fixture = OwnerFixture()
            val opened = fixture.open()
            // Keep a real old-source opportunity available across the failure.
            fixture.deliverSourceFrame(fixture.initialSurfaceTexture)
            val replacementFailure = IllegalStateException("setSurface effect then failure")
            fixture.projectionPlatform.replacementFailure = replacementFailure
            if (!releaseReturns) fixture.projectionPlatform.releaseFailure = IllegalStateException("display release unproved")
            fixture.projectionPlatform.onReleaseEntered = {
                assertSame(fixture.candidateSurface, fixture.projectionPlatform.platformAttachedSurface)
                assertTrue(fixture.targetPlatform.surfaceReleaseAttempts.isEmpty())
                assertTrue(fixture.targetPlatform.surfaceTextureReleaseAttempts.isEmpty())
            }

            assertPostAccepted(fixture.owner.postApply(fixture.replacementPlan))
            fixture.awaitPostedCaptureWork()

            assertInvalidatingFailure(fixture.factPort.applyResults.single(), replacementFailure)
            assertSame(fixture.candidateSurface, fixture.projectionPlatform.platformAttachedSurface)
            assertEquals(0, fixture.projectionPlatform.resizeCount)
            assertEquals(1, fixture.projectionPlatform.replacementSurfaceCount)
            fixture.deliverSourceFrame(fixture.initialSurfaceTexture)
            fixture.deliverSourceFrame(fixture.candidateSurfaceTexture)
            assertEquals(listOf(opened.sourceIdentity), fixture.factPort.sourceIdentities)
            assertInvalidatedRead(fixture, fixture.initialPlan, opened.sourceIdentity)
            assertInvalidatedApply(fixture, fixture.initialPlan)

            fixture.owner.requestRetirement()
            fixture.awaitPostedCaptureWork()
            fixture.owner.requestRetirement()
            fixture.awaitPostedCaptureWork()

            assertEquals(1, fixture.projectionPlatform.releaseCount)
            assertEquals(0, fixture.projectionPlatform.detachSurfaceCount)
            assertEquals(1, fixture.targetPlatform.initialListenerRemovalCount)
            assertEquals(1, fixture.targetPlatform.candidateListenerRemovalCount)
            assertEquals(1, fixture.projectionPlatform.unregisterCount)
            assertEquals(1, fixture.projectionPlatform.stopCount)
            assertEquals(1, fixture.captureThreadQuitCount)
            if (releaseReturns) {
                assertNull(fixture.projectionPlatform.platformAttachedSurface)
                val releasedSurfaces = fixture.targetPlatform.releasedSurfaces
                assertEquals(2, releasedSurfaces.size)
                assertEquals(1, releasedSurfaces.count { it === fixture.initialSurface })
                assertEquals(1, releasedSurfaces.count { it === fixture.candidateSurface })
                val releasedTextures = fixture.targetPlatform.releasedSurfaceTextures
                assertEquals(2, releasedTextures.size)
                assertEquals(1, releasedTextures.count { it === fixture.initialSurfaceTexture })
                assertEquals(1, releasedTextures.count { it === fixture.candidateSurfaceTexture })
                assertEquals(1, fixture.egl.destroyContextCount)
                assertEquals(1, fixture.egl.releaseInitializationCount)
            } else {
                assertSame(fixture.candidateSurface, fixture.projectionPlatform.platformAttachedSurface)
                assertTrue(fixture.targetPlatform.surfaceReleaseAttempts.isEmpty())
                assertTrue(fixture.targetPlatform.surfaceTextureReleaseAttempts.isEmpty())
                assertEquals(listOf(OUTPUT_TEXTURE), fixture.gles.deletedTextures)
                assertHealthyEglRetirementBlocked(fixture)
            }

            fixture.deliverSourceFrame(fixture.initialSurfaceTexture)
            fixture.deliverSourceFrame(fixture.candidateSurfaceTexture)
            assertEquals(listOf(opened.sourceIdentity), fixture.factPort.sourceIdentities)
            assertTrue(fixture.factPort.captureFailures.isEmpty())
        }
    }

    // Verification: TGT-02
    @Test
    fun failedOldListenerRemovalRetainsItsTargetDespiteProvedDisplayRelease() {
        val fixture = OwnerFixture()
        val opened = fixture.open()
        fixture.assertOldTargetStillReadable(opened.sourceIdentity)
        val oldTexture = fixture.initialSurfaceTexture
        val oldListener = fixture.targetPlatform.listenerFor(oldTexture)
        val failure = IllegalStateException("old listener removal may have taken effect")
        fixture.targetPlatform.onInitialListenerRemoval = {
            // The prior read consumed the opportunity, so coalescing cannot mask a missing listener fence.
            oldListener.onFrameAvailable(oldTexture)
            assertEquals(listOf(opened.sourceIdentity), fixture.factPort.sourceIdentities)
            throw failure
        }

        assertPostAccepted(fixture.owner.postApply(fixture.replacementPlan))
        fixture.awaitPostedCaptureWork()

        assertInvalidatingFailure(fixture.factPort.applyResults.single(), failure)
        assertEquals(0, fixture.projectionPlatform.replacementSurfaceCount)
        assertEquals(0, fixture.projectionPlatform.resizeCount)
        assertSame(fixture.initialSurface, fixture.projectionPlatform.platformAttachedSurface)
        assertTrue(fixture.targetPlatform.surfaceReleaseAttempts.isEmpty())
        fixture.owner.requestRetirement()
        fixture.awaitPostedCaptureWork()

        assertEquals(1, fixture.projectionPlatform.releaseCount)
        assertEquals(listOf(fixture.initialSurface), fixture.projectionPlatform.explicitlyDetachedSurfaces)
        assertNull(fixture.projectionPlatform.platformAttachedSurface)
        assertEquals(1, fixture.targetPlatform.initialListenerRemovalCount)
        assertEquals(0, fixture.targetPlatform.candidateListenerRemovalCount)
        assertEquals(listOf(fixture.candidateSurface), fixture.targetPlatform.surfaceReleaseAttempts)
        assertEquals(listOf(fixture.candidateSurface), fixture.targetPlatform.releasedSurfaces)
        assertEquals(listOf(fixture.candidateSurfaceTexture), fixture.targetPlatform.surfaceTextureReleaseAttempts)
        assertEquals(listOf(fixture.candidateSurfaceTexture), fixture.targetPlatform.releasedSurfaceTextures)
        assertEquals(1, fixture.gles.deletedTextures.count { it == CANDIDATE_OES_TEXTURE })
        assertFalse(fixture.gles.deletedTextures.contains(INITIAL_OES_TEXTURE))
        assertHealthyEglRetirementBlocked(fixture)
        assertTrue(fixture.factPort.captureFailures.isEmpty())
    }

    // Verification: TGT-03
    @Test
    fun fullCompatibleApplyReusesExactTargetAndSource() {
        val fixture = OwnerFixture()
        val opened = fixture.open()
        val compatiblePlan = capturePlan(
            sourceWidthPx = 4,
            sourceHeightPx = 4,
            rotation = Rotation.Degrees180,
        )

        assertPostAccepted(fixture.owner.postApply(compatiblePlan))
        fixture.awaitPostedCaptureWork()

        val applied = (fixture.factPort.applyResults.single() as? CaptureApplyResult.Applied)
            ?: error("Full-compatible apply did not succeed")
        assertSame(compatiblePlan, applied.plan)
        assertSame(opened.sourceIdentity, applied.sourceIdentity)
        assertSame(fixture.initialSurface, fixture.projectionPlatform.platformAttachedSurface)
        assertEquals(0, fixture.projectionPlatform.replacementSurfaceCount)

        fixture.deliverSourceFrame(fixture.initialSurfaceTexture)
        assertSame(opened.sourceIdentity, fixture.factPort.sourceIdentities.single())

        fixture.owner.requestRetirement()
        fixture.awaitPostedCaptureWork()
    }

    // Verification: CAP-02
    // Verification: TGT-03
    @Test
    fun downscaledShrinkReusesThenGrowthReplacesTargetAndSourceIdentity() {
        val initialPlan = capturePlan(
            sourceWidthPx = 8,
            sourceHeightPx = 8,
            targetMode = CaptureTargetMode.Downscaled,
            targetWidthPx = 4,
            targetHeightPx = 4,
        )
        val fixture = OwnerFixture(initialPlan = initialPlan)
        val opened = fixture.open()
        assertEquals(Triple(4, 4, 320), fixture.projectionPlatform.configuredDisplay)
        val shrinkPlan = capturePlan(
            sourceWidthPx = 8,
            sourceHeightPx = 8,
            targetMode = CaptureTargetMode.Downscaled,
            targetWidthPx = 2,
            targetHeightPx = 2,
        )

        assertPostAccepted(fixture.owner.postApply(shrinkPlan))
        fixture.awaitPostedCaptureWork()

        val shrink = fixture.factPort.applyResults.single() as? CaptureApplyResult.Applied
            ?: error("Downscaled shrink did not succeed")
        assertSame(shrinkPlan, shrink.plan)
        assertSame(opened.sourceIdentity, shrink.sourceIdentity)
        assertSame(fixture.initialSurface, fixture.projectionPlatform.platformAttachedSurface)
        assertEquals(Triple(4, 4, 320), fixture.projectionPlatform.configuredDisplay)
        assertEquals(0, fixture.projectionPlatform.resizeCount)

        val regrowthPlan = capturePlan(
            sourceWidthPx = 8,
            sourceHeightPx = 8,
            targetMode = CaptureTargetMode.Downscaled,
            targetWidthPx = 3,
            targetHeightPx = 3,
        )
        assertPostAccepted(fixture.owner.postApply(regrowthPlan))
        fixture.awaitPostedCaptureWork()
        val regrowth = fixture.factPort.applyResults.last() as CaptureApplyResult.Applied
        assertSame(opened.sourceIdentity, regrowth.sourceIdentity)
        assertSame(fixture.initialSurface, fixture.projectionPlatform.platformAttachedSurface)
        assertEquals(Triple(4, 4, 320), fixture.projectionPlatform.configuredDisplay)
        assertEquals(0, fixture.projectionPlatform.resizeCount)

        val growthPlan = capturePlan(
            sourceWidthPx = 8,
            sourceHeightPx = 8,
            targetMode = CaptureTargetMode.Downscaled,
            targetWidthPx = 6,
            targetHeightPx = 6,
        )
        assertPostAccepted(fixture.owner.postApply(growthPlan))
        fixture.awaitPostedCaptureWork()

        val growth = fixture.factPort.applyResults.last() as? CaptureApplyResult.Applied
            ?: error("Downscaled growth replacement did not succeed")
        assertSame(growthPlan, growth.plan)
        assertEquals(Triple(6, 6, 320), fixture.projectionPlatform.configuredDisplay)
        assertEquals(1, fixture.projectionPlatform.resizeCount)
        assertNotSame(opened.sourceIdentity, growth.sourceIdentity)
        assertSame(fixture.candidateSurface, fixture.projectionPlatform.platformAttachedSurface)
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

        val initialBytes = ByteArray(growthPlan.rgbaCarrierByteCount) { (it + 1).toByte() }
        val staleCarrier = carrierContaining(initialBytes)
        val rejected = fixture.read(growthPlan, opened.sourceIdentity, staleCarrier) as CaptureReadResult.Failed
        assertSame(ScreenCaptureProblem.InternalFailure, rejected.problem)
        assertSame(CaptureFailureScope.OperationLocal, rejected.scope)
        assertFalse(rejected.sourceMayHaveBeenConsumed)
        assertFalse(rejected.sourceOpportunityAvailable)
        assertCarrierUnchanged(initialBytes, staleCarrier)
        assertTrue(fixture.targetPlatform.frameAccessSurfaceTextures.isEmpty())
        assertEquals(0, fixture.gles.readPixelsCount)

        // No successor callback: the previous Read must have left this exact opportunity available.
        val currentCarrier = ByteBuffer.allocateDirect(growthPlan.rgbaCarrierByteCount)
        assertTrue(fixture.read(growthPlan, growth.sourceIdentity, currentCarrier) is CaptureReadResult.Filled)
        assertEquals(listOf(fixture.candidateSurfaceTexture), fixture.targetPlatform.updatedSurfaceTextures)
        assertTrue(fixture.targetPlatform.frameAccessSurfaceTextures.all { it === fixture.candidateSurfaceTexture })
        assertEquals(1, fixture.gles.readPixelsCount)
        assertContentEquals(ByteArray(currentCarrier.capacity()) { READBACK_BYTE }, carrierBytes(currentCarrier))

        fixture.owner.requestRetirement()
        fixture.awaitPostedCaptureWork()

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
        assertEquals(1, fixture.projectionPlatform.releaseCount)
        assertEquals(1, fixture.projectionPlatform.unregisterCount)
        assertEquals(1, fixture.projectionPlatform.stopCount)
    }

    // Verification: TGT-02
    // Verification: TGT-03
    @Test
    fun fullReplacementSelectsTheNewSurfaceBeforeDisplayResize() {
        val replacement = capturePlan(6, 8)
        val fixture = OwnerFixture(initialPlan = capturePlan(8, 6), replacementPlan = replacement)
        fixture.open()
        try {
            assertPostAccepted(fixture.owner.postApply(replacement))
            fixture.awaitPostedCaptureWork()
            assertTrue(fixture.factPort.applyResults.single() is CaptureApplyResult.Applied)
            // This is the consumer selected at resize entry. Producer convergence is asynchronous.
            assertSame(fixture.candidateSurface, fixture.projectionPlatform.surfacesAtResize.single())
            assertEquals(Triple(6, 8, 320), fixture.projectionPlatform.configuredDisplay)
            assertEquals(listOf(fixture.initialSurface), fixture.targetPlatform.releasedSurfaces)
            assertEquals(listOf(fixture.initialSurfaceTexture), fixture.targetPlatform.releasedSurfaceTextures)
            assertEquals(0, fixture.projectionPlatform.detachSurfaceCount)
            assertEquals(0, fixture.projectionPlatform.releaseCount)
        } finally {
            fixture.owner.requestRetirement()
            fixture.awaitPostedCaptureWork()
        }
    }

    // Verification: CAP-06
    @Test
    fun onlyCurrentProjectionAndTargetCallbackFailuresReachSession() {
        val fixture = OwnerFixture(spyOnOwner = true)
        val frameSources = mutableListOf<SourceAvailability>()
        val projectionTokens = mutableListOf<ProjectionOwner.Token>()
        every { fixture.owner.onFrameSignal(capture(frameSources)) } answers { callOriginal() }
        every { fixture.owner.onCapturedContentResize(capture(projectionTokens), any(), any()) } just Runs
        try {
            fixture.open()
            fixture.deliverSourceFrame(fixture.initialSurfaceTexture)
            fixture.projectionPlatform.registeredCallback.onCapturedContentResize(4, 4)
            val initialTarget = CaptureCallbackIdentity.Target(frameSources.single().token)
            val projection = CaptureCallbackIdentity.Projection(projectionTokens.single())
            val foreignProjection = CaptureCallbackIdentity.Projection(ProjectionOwner.Token())
            val failure = IllegalStateException("Capture callback failed")
            val notifications = fixture.factPort.captureFailures

            for (current in listOf(initialTarget, projection)) {
                fixture.owner.onCallbackException(current, failure)
                assertSame(failure, notifications.single())
                notifications.clear()
            }

            assertPostAccepted(fixture.owner.postApply(fixture.replacementPlan))
            fixture.awaitPostedCaptureWork()
            assertIs<CaptureApplyResult.Applied>(fixture.factPort.applyResults.single())
            fixture.owner.onCallbackException(initialTarget, failure)
            fixture.owner.onCallbackException(foreignProjection, failure)
            assertTrue(notifications.isEmpty())

            fixture.owner.requestRetirement()
            fixture.awaitPostedCaptureWork()
            fixture.owner.onCallbackException(projection, failure)
            assertTrue(notifications.isEmpty())
        } finally {
            fixture.owner.requestRetirement()
            fixture.awaitPostedCaptureWork()
        }
    }

    // Verification: TGT-03
    @Test
    fun changedSourceDimensionsReplaceTargetDespiteRetainedCapacity() {
        val initial = capturePlan(8, 8, CaptureTargetMode.Downscaled, 4, 4)
        val shrunk = capturePlan(2, 4, CaptureTargetMode.Downscaled, 1, 2)
        val fixture = OwnerFixture(initialPlan = initial)
        val opened = fixture.open()

        assertPostAccepted(fixture.owner.postApply(shrunk))
        fixture.awaitPostedCaptureWork()

        val applied = fixture.factPort.applyResults.single() as CaptureApplyResult.Applied
        assertSame(shrunk, applied.plan)
        assertNotSame(opened.sourceIdentity, applied.sourceIdentity)
        assertEquals(Triple(1, 2, 320), fixture.projectionPlatform.configuredDisplay)
        assertSame(fixture.candidateSurface, fixture.projectionPlatform.platformAttachedSurface)
        assertEquals(listOf(fixture.initialSurface), fixture.targetPlatform.releasedSurfaces)
        fixture.deliverSourceFrame(fixture.initialSurfaceTexture)
        assertTrue(fixture.factPort.sourceIdentities.isEmpty())
        fixture.deliverSourceFrame(fixture.candidateSurfaceTexture)
        assertSame(applied.sourceIdentity, fixture.factPort.sourceIdentities.single())

        fixture.owner.requestRetirement()
        fixture.awaitPostedCaptureWork()
        assertEquals(listOf(fixture.initialSurface, fixture.candidateSurface), fixture.targetPlatform.releasedSurfaces)
        assertEquals(1, fixture.projectionPlatform.releaseCount)
    }

    // Verification: TGT-02
    // Verification: TGT-03
    @Test
    fun retainedTargetKeepsItsExtentUntilADensityResizeFailureInvalidatesIt() {
        val initial = capturePlan(8, 8, CaptureTargetMode.Downscaled, 4, 4)
        val fixture = OwnerFixture(initialPlan = initial)
        val opened = fixture.open()
        val changed = capturePlan(8, 8, CaptureTargetMode.Downscaled, 2, 2, densityDpi = 480)

        assertPostAccepted(fixture.owner.postApply(changed))
        fixture.awaitPostedCaptureWork()

        val applied = fixture.factPort.applyResults.single() as CaptureApplyResult.Applied
        assertSame(changed, applied.plan)
        assertSame(opened.sourceIdentity, applied.sourceIdentity)
        assertSame(fixture.initialSurface, fixture.projectionPlatform.platformAttachedSurface)
        assertEquals(Triple(4, 4, 480), fixture.projectionPlatform.configuredDisplay)
        assertEquals(1, fixture.projectionPlatform.resizeCount)
        assertEquals(0, fixture.projectionPlatform.replacementSurfaceCount)

        assertTrue(fixture.factPort.sourceIdentities.isEmpty())
        val failure = IllegalStateException("density resize failed after changing display configuration")
        fixture.projectionPlatform.resizeFailure = failure
        val newDensity = capturePlan(8, 8, CaptureTargetMode.Downscaled, 2, 2, densityDpi = 640)
        assertFirstFrameFencedDuringApplyPublication(fixture, fixture.initialSurfaceTexture)
        assertPostAccepted(fixture.owner.postApply(newDensity))
        fixture.awaitPostedCaptureWork()
        fixture.factPort.onApplyResult = null

        assertEquals(2, fixture.factPort.applyResults.size)
        assertInvalidatingFailure(fixture.factPort.applyResults.last(), failure)
        assertEquals(Triple(4, 4, 640), fixture.projectionPlatform.configuredDisplay)
        assertEquals(listOf(fixture.initialSurface, fixture.initialSurface), fixture.projectionPlatform.surfacesAtResize)
        assertEquals(0, fixture.projectionPlatform.replacementSurfaceCount)

        assertEquals(emptyList(), fixture.factPort.sourceIdentities, "Invalidated Target published a source opportunity")
        assertTrue(fixture.factPort.captureFailures.isEmpty())
        assertInvalidatedRead(fixture, changed, opened.sourceIdentity)
        // A healthy graph would deny this plan during capacity preflight.
        assertInvalidatedApply(fixture, planWithUnsupportedOutput(changed))
        assertTrue(fixture.targetPlatform.releasedSurfaces.isEmpty())

        fixture.owner.requestRetirement()
        fixture.awaitPostedCaptureWork()

        assertEquals(listOf(fixture.initialSurface), fixture.projectionPlatform.explicitlyDetachedSurfaces)
        assertEquals(1, fixture.projectionPlatform.releaseCount)
        assertEquals(listOf(fixture.initialSurface), fixture.targetPlatform.releasedSurfaces)
        assertEquals(listOf(fixture.initialSurfaceTexture), fixture.targetPlatform.releasedSurfaceTextures)
    }

    // Verification: TGT-02
    @Test
    fun attachedCandidateResizeFailureRetainsCurrentAndRetiringRoots() {
        val fixture = OwnerFixture(
            initialPlan = capturePlan(8, 8, CaptureTargetMode.Downscaled, 4, 4),
            replacementPlan = capturePlan(8, 8, CaptureTargetMode.Downscaled, 6, 6),
        )
        val opened = fixture.open()
        val failure = IllegalStateException("display resize failed after possible mutation")
        fixture.projectionPlatform.resizeFailure = failure
        assertFirstFrameFencedDuringApplyPublication(fixture, fixture.candidateSurfaceTexture)

        assertPostAccepted(fixture.owner.postApply(fixture.replacementPlan))
        fixture.awaitPostedCaptureWork()

        fixture.factPort.onApplyResult = null
        assertInvalidatingFailure(fixture.factPort.applyResults.single(), failure)
        assertTrue(fixture.factPort.sourceIdentities.isEmpty())
        assertEquals(Triple(6, 6, 320), fixture.projectionPlatform.configuredDisplay)
        assertEquals(1, fixture.projectionPlatform.replacementSurfaceCount)
        assertSame(fixture.candidateSurface, fixture.projectionPlatform.platformAttachedSurface)
        assertTrue(fixture.targetPlatform.releasedSurfaces.isEmpty())
        assertInvalidatedRead(fixture, fixture.initialPlan, opened.sourceIdentity)
        fixture.projectionPlatform.resizeFailure = null
        assertInvalidatedApply(fixture, fixture.initialPlan)

        // The candidate has detach proof. The old Target still needs its retained replacement proof.
        fixture.projectionPlatform.releaseFailure = IllegalStateException("display release failed after detach")
        fixture.owner.requestRetirement()
        fixture.awaitPostedCaptureWork()
        assertEquals(listOf(fixture.candidateSurface), fixture.projectionPlatform.explicitlyDetachedSurfaces)
        assertEquals(listOf(fixture.candidateSurface, fixture.initialSurface), fixture.targetPlatform.releasedSurfaces)
        assertEquals(listOf(fixture.candidateSurfaceTexture, fixture.initialSurfaceTexture), fixture.targetPlatform.releasedSurfaceTextures)
        assertTrue(fixture.factPort.captureFailures.isEmpty())
        assertEquals(1, fixture.projectionPlatform.releaseCount)
        assertEquals(1, fixture.projectionPlatform.resizeCount)
    }

    // Verification: TGT-02
    @Test
    fun enteredResizeRetainsAttachedAndRetiringTargetsUntilRealReturn() {
        val entered = CountDownLatch(1)
        val allowReturn = CountDownLatch(1)
        val failure = IllegalStateException("resize returned failure after blocked entry")
        val fixture = OwnerFixture(
            initialPlan = capturePlan(8, 8, CaptureTargetMode.Downscaled, 4, 4),
            replacementPlan = capturePlan(8, 8, CaptureTargetMode.Downscaled, 6, 6),
            useRealCaptureThread = true,
        )
        try {
            fixture.open()
            fixture.projectionPlatform.resizeFailure = failure
            fixture.projectionPlatform.onResizeEntered = {
                entered.countDown()
                check(allowReturn.await(5, TimeUnit.SECONDS)) { "Test did not release the entered resize" }
            }
            assertPostAccepted(fixture.owner.postApply(fixture.replacementPlan))
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertSame(fixture.candidateSurface, fixture.projectionPlatform.platformAttachedSurface)
            assertSame(fixture.candidateSurface, fixture.projectionPlatform.surfacesAtResize.single())
            assertTrue(fixture.factPort.applyResults.isEmpty())
            assertTrue(fixture.targetPlatform.releasedSurfaces.isEmpty())
            assertTrue(fixture.targetPlatform.releasedSurfaceTextures.isEmpty())
            assertEquals(0, fixture.projectionPlatform.releaseCount)
            // Request retirement while resize is still entered. The gate controls the actual return, so both
            // targets and the absent Apply result can be checked independently of the retirement request.
            fixture.owner.requestRetirement()
            assertTrue(fixture.factPort.applyResults.isEmpty())
            assertTrue(fixture.targetPlatform.releasedSurfaces.isEmpty())
            assertEquals(0, fixture.projectionPlatform.releaseCount)
        } finally {
            allowReturn.countDown()
            fixture.owner.requestRetirement()
            fixture.awaitCaptureThreadExit()
        }

        assertInvalidatingFailure(fixture.factPort.applyResults.single(), failure)
        assertEquals(listOf(fixture.candidateSurface), fixture.projectionPlatform.explicitlyDetachedSurfaces)
        assertEquals(listOf(fixture.candidateSurface, fixture.initialSurface), fixture.targetPlatform.releasedSurfaces)
        assertEquals(listOf(fixture.candidateSurfaceTexture, fixture.initialSurfaceTexture), fixture.targetPlatform.releasedSurfaceTextures)
        assertEquals(1, fixture.projectionPlatform.releaseCount)
        assertEquals(1, fixture.projectionPlatform.resizeCount)
        assertTrue(fixture.factPort.captureFailures.isEmpty())
    }

    // Verification: TGT-02
    @Test
    fun committedReplacementOldSurfaceReleaseFailureInvalidatesOwnerAndRetainsOldRoots() {
        val fixture = OwnerFixture()
        val opened = fixture.open()
        val oldSurfaceReleaseFailure = IllegalStateException("old Surface release failed")
        fixture.targetPlatform.initialSurfaceReleaseFailure = oldSurfaceReleaseFailure

        assertPostAccepted(fixture.owner.postApply(fixture.replacementPlan))
        fixture.awaitPostedCaptureWork()

        assertInvalidatingFailure(fixture.factPort.applyResults.single(), oldSurfaceReleaseFailure)
        assertSame(fixture.candidateSurface, fixture.projectionPlatform.platformAttachedSurface)
        assertEquals(1, fixture.projectionPlatform.replacementSurfaceCount)
        assertEquals(
            listOf(fixture.initialSurface),
            fixture.targetPlatform.surfaceReleaseAttempts,
        )
        assertTrue(fixture.targetPlatform.releasedSurfaces.isEmpty())
        assertTrue(fixture.targetPlatform.releasedSurfaceTextures.isEmpty())
        assertTrue(fixture.targetPlatform.surfaceTextureReleaseAttempts.isEmpty())

        fixture.deliverSourceFrame(fixture.candidateSurfaceTexture)
        assertTrue(fixture.factPort.sourceIdentities.isEmpty())
        assertInvalidatedRead(fixture, fixture.initialPlan, opened.sourceIdentity)

        fixture.owner.requestRetirement()
        fixture.awaitPostedCaptureWork()

        assertEquals(
            listOf(fixture.initialSurface, fixture.candidateSurface),
            fixture.targetPlatform.surfaceReleaseAttempts,
        )
        assertEquals(listOf(fixture.candidateSurface), fixture.targetPlatform.releasedSurfaces)
        assertEquals(listOf(fixture.candidateSurfaceTexture), fixture.targetPlatform.releasedSurfaceTextures)
        assertFalse(fixture.targetPlatform.releasedSurfaceTextures.contains(fixture.initialSurfaceTexture))
        assertEquals(listOf(OUTPUT_TEXTURE, CANDIDATE_OES_TEXTURE), fixture.gles.deletedTextures)
        assertFalse(fixture.gles.deletedTextures.contains(INITIAL_OES_TEXTURE))
        assertEquals(1, fixture.projectionPlatform.detachSurfaceCount)
        assertEquals(1, fixture.projectionPlatform.releaseCount)
        assertEquals(1, fixture.projectionPlatform.unregisterCount)
        assertEquals(1, fixture.projectionPlatform.stopCount)
        assertHealthyEglRetirementBlocked(fixture)

        val initialBytes = ByteArray(fixture.initialPlan.rgbaCarrierByteCount) { (it + 1).toByte() }
        val carrier = carrierContaining(initialBytes)
        val readResults = mutableListOf<CaptureReadResult>()
        assertClosedAdmission(fixture.owner.postRead(fixture.initialPlan, opened.sourceIdentity, carrier) { readResults += it })
        assertClosedAdmission(fixture.owner.postApply(fixture.replacementPlan))
        fixture.owner.requestRetirement()
        fixture.awaitPostedCaptureWork()
        assertTrue(readResults.isEmpty())
        assertCarrierUnchanged(initialBytes, carrier)
        assertInvalidatingFailure(fixture.factPort.applyResults.single(), oldSurfaceReleaseFailure)
        assertEquals(
            listOf(fixture.initialSurface, fixture.candidateSurface),
            fixture.targetPlatform.surfaceReleaseAttempts,
        )
    }

    // Verification: TGT-01
    @Test
    fun glCapacityDenialPreservesTheInstalledTargetAndReadablePlan() {
        val fixture = OwnerFixture()
        val opened = fixture.open()
        val denied = planWithUnsupportedOutput(fixture.initialPlan)

        assertPostAccepted(fixture.owner.postApply(denied))
        fixture.awaitPostedCaptureWork()

        assertTrue(fixture.factPort.applyResults.single() is CaptureApplyResult.ResourceDenied)
        assertEquals(0, fixture.projectionPlatform.resizeCount)
        assertEquals(0, fixture.projectionPlatform.replacementSurfaceCount)
        fixture.assertOldTargetStillReadable(opened.sourceIdentity)
        fixture.owner.requestRetirement()
        fixture.awaitPostedCaptureWork()
        assertEquals(1, fixture.egl.destroyContextCount)
    }

    // Verification: CAP-03
    // Verification: TGT-02
    @Test
    fun candidateGlesOutOfMemoryPreservesResourceClassificationWithOrWithoutAGeneratedName() {
        for (generatesName in listOf(true, false)) {
            val fixture = OwnerFixture()
            val opened = fixture.open()
            fixture.gles.candidateAllocationError = GLES20.GL_OUT_OF_MEMORY
            fixture.gles.candidateAllocationReturnsName = generatesName

            assertPostAccepted(fixture.owner.postApply(fixture.replacementPlan))
            fixture.awaitPostedCaptureWork()

            val failed = fixture.factPort.applyResults.single() as CaptureApplyResult.Failed
            assertSame(ScreenCaptureProblem.ResourceExhausted, failed.problem)
            assertSame(CaptureFailureScope.OwnerInvalidated, failed.scope)
            assertInvalidatedRead(fixture, fixture.initialPlan, opened.sourceIdentity)
            assertTrue(fixture.factPort.sourceIdentities.isEmpty())

            fixture.owner.requestRetirement()
            fixture.awaitPostedCaptureWork()
            assertTrue(fixture.gles.deletedTextures.isEmpty())
            assertEquals(1, fixture.egl.destroyContextCount)
            assertEquals(1, fixture.egl.destroySurfaceCount)
            assertEquals(1, fixture.egl.releaseThreadCount)
            assertTrue(fixture.factPort.captureFailures.isEmpty())
        }
    }

    // Verification: CAP-03
    // Verification: TGT-02
    @Test
    fun androidCapacityDenialFollowedByRollbackGlesOutOfMemoryRemainsInternalFailure() {
        val fixture = OwnerFixture()
        fixture.open()
        val denial = Surface.OutOfResourcesException("candidate Surface denied")
        fixture.targetPlatform.candidateSurfaceCreationFailure = denial
        // Arm the fault at deletion of the exact candidate name, after successful creation and Android denial.
        fixture.gles.candidateDeletionError = GLES20.GL_OUT_OF_MEMORY

        assertPostAccepted(fixture.owner.postApply(fixture.replacementPlan))
        fixture.awaitPostedCaptureWork()

        assertInvalidatingFailure(fixture.factPort.applyResults.single(), denial)
        assertEquals(listOf(fixture.candidateSurfaceTexture), fixture.targetPlatform.releasedSurfaceTextures)
        fixture.owner.requestRetirement()
        fixture.awaitPostedCaptureWork()
        assertEquals(listOf(CANDIDATE_OES_TEXTURE), fixture.gles.deletedTextures)
        assertEquals(1, fixture.egl.destroyContextCount)
        assertEquals(1, fixture.egl.releaseThreadCount)
    }

    // Verification: CAP-03
    @Test
    fun missingExternalImageExtensionFailsBeforeCreatingATarget() {
        val fixture = OwnerFixture()
        every { fixture.gles.platform.getExtensions() } returns "GL_OES_EGL_image_external_essl3"

        fixture.owner.adoptProjection(fixture.projection)
        assertPostAccepted(fixture.owner.postOpen(fixture.initialPlan))
        fixture.awaitPostedCaptureWork()

        val failure = assertIs<CaptureOpenResult.Failed>(fixture.factPort.openResult)
        assertSame(ScreenCaptureProblem.CaptureUnavailable, failure.problem)
        assertTrue(fixture.targetPlatform.createdSurfaceTextures.isEmpty())
        assertTrue(fixture.targetPlatform.configuredBufferSizes.isEmpty())
        assertNull(fixture.projectionPlatform.initialAttachment)
        assertEquals(1, fixture.egl.destroyContextCount)
        assertEquals(1, fixture.egl.releaseThreadCount)
        fixture.owner.requestRetirement()
        fixture.awaitPostedCaptureWork()
    }

    // Verification: CAP-03
    @Test
    fun insufficientReplacementColorDepthInvalidatesTheInstalledOwner() {
        val fixture = OwnerFixture(replacementPlan = capturePlan(sourceWidthPx = 6, sourceHeightPx = 4, outputWidthPx = 3))
        val opened = fixture.open()
        fixture.gles.outputRedBits = 6

        assertPostAccepted(fixture.owner.postApply(fixture.replacementPlan))
        fixture.awaitPostedCaptureWork()

        val failure = assertIs<CaptureApplyResult.Failed>(fixture.factPort.applyResults.single())
        assertSame(ScreenCaptureProblem.CaptureUnavailable, failure.problem)
        assertSame(CaptureFailureScope.OwnerInvalidated, failure.scope)
        assertEquals(0, fixture.projectionPlatform.replacementSurfaceCount)
        assertEquals(listOf(OUTPUT_TEXTURE), fixture.gles.deletedTextures)
        assertInvalidatedRead(fixture, fixture.initialPlan, opened.sourceIdentity)

        fixture.owner.requestRetirement()
        fixture.awaitPostedCaptureWork()
        assertEquals(listOf(OUTPUT_TEXTURE), fixture.gles.deletedTextures)
        assertEquals(1, fixture.egl.destroyContextCount)
    }

    private fun assertInvalidatingFailure(result: CaptureApplyResult, cause: Exception) {
        val failed = result as CaptureApplyResult.Failed
        assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
        assertSame(cause, failed.cause)
        assertSame(CaptureFailureScope.OwnerInvalidated, failed.scope)
    }

    private fun assertHealthyEglRetirementBlocked(fixture: OwnerFixture) {
        assertEquals(0, fixture.egl.unbindCount)
        assertEquals(0, fixture.egl.destroyContextCount)
        assertEquals(0, fixture.egl.destroySurfaceCount)
        assertEquals(0, fixture.egl.releaseInitializationCount)
        assertEquals(0, fixture.egl.releaseThreadCount)
    }

    private fun assertFirstFrameFencedDuringApplyPublication(fixture: OwnerFixture, texture: SurfaceTexture) {
        assertTrue(fixture.factPort.sourceIdentities.isEmpty())
        fixture.factPort.onApplyResult = {
            // Enter the first frame callback on the Capture lane while the invalidating result is published.
            fixture.targetPlatform.listenerFor(texture).onFrameAvailable(texture)
            assertEquals(emptyList(), fixture.factPort.sourceIdentities, "Invalidated Target published a source opportunity")
        }
    }

    private fun assertInvalidatedRead(fixture: OwnerFixture, plan: CapturePlan, sourceIdentity: CaptureSourceIdentity) {
        val initialBytes = ByteArray(plan.rgbaCarrierByteCount) { (it + 1).toByte() }
        val carrier = carrierContaining(initialBytes)
        val rejected = assertIs<CaptureReadResult.Failed>(fixture.read(plan, sourceIdentity, carrier))
        assertSame(ScreenCaptureProblem.InternalFailure, rejected.problem)
        assertSame(CaptureFailureScope.OwnerInvalidated, rejected.scope)
        assertFalse(rejected.sourceMayHaveBeenConsumed)
        assertFalse(rejected.sourceOpportunityAvailable)
        assertCarrierUnchanged(initialBytes, carrier)
        assertTrue(fixture.targetPlatform.frameAccessSurfaceTextures.isEmpty())
        assertEquals(0, fixture.gles.readPixelsCount)
    }

    private fun assertInvalidatedApply(fixture: OwnerFixture, plan: CapturePlan) {
        val resultCount = fixture.factPort.applyResults.size
        val resizeCount = fixture.projectionPlatform.resizeCount
        val replacementCount = fixture.projectionPlatform.replacementSurfaceCount
        val bufferSizes = fixture.targetPlatform.configuredBufferSizes.toList()
        assertPostAccepted(fixture.owner.postApply(plan))
        fixture.awaitPostedCaptureWork()

        val rejected = assertIs<CaptureApplyResult.Failed>(fixture.factPort.applyResults.drop(resultCount).single())
        assertSame(ScreenCaptureProblem.InternalFailure, rejected.problem)
        assertSame(CaptureFailureScope.OwnerInvalidated, rejected.scope)
        assertEquals(resizeCount, fixture.projectionPlatform.resizeCount)
        assertEquals(replacementCount, fixture.projectionPlatform.replacementSurfaceCount)
        assertEquals(bufferSizes, fixture.targetPlatform.configuredBufferSizes)
    }

    private fun assertClosedAdmission(result: PostResult) {
        val rejection = assertIs<PostResult.Rejected>(result)
        try {
            assertNull(rejection.cause)
        } finally {
            rejection.acknowledgeSettlement()
        }
    }

    private fun carrierContaining(bytes: ByteArray): ByteBuffer =
        ByteBuffer.allocateDirect(bytes.size).apply {
            put(bytes)
            rewind()
        }

    private fun assertCarrierUnchanged(bytes: ByteArray, carrier: ByteBuffer) {
        assertEquals(0, carrier.position())
        assertEquals(bytes.size, carrier.limit())
        assertContentEquals(bytes, carrierBytes(carrier))
    }

    private fun planWithUnsupportedOutput(plan: CapturePlan): CapturePlan = CapturePlan(
        appliedSourceRect = plan.appliedSourceRect,
        rotation = plan.rotation,
        mirror = plan.mirror,
        colorMode = plan.colorMode,
        sourceWidthPx = plan.sourceWidthPx,
        sourceHeightPx = plan.sourceHeightPx,
        densityDpi = plan.densityDpi,
        targetMode = plan.targetMode,
        minimumTargetWidthPx = plan.minimumTargetWidthPx,
        minimumTargetHeightPx = plan.minimumTargetHeightPx,
        rgbaLayout = Rgba8888Layout.create(widthPx = 4_097, heightPx = 1),
    )

    private enum class TargetOpenSeam {
        CreateSurfaceTexture,
        SetDefaultBufferSize,
        CreateSurface,
    }

    private class RawTargetFixture(
        seam: TargetOpenSeam,
        failure: OutOfMemoryError,
    ) {
        val plan: CapturePlan = capturePlan(sourceWidthPx = 4, sourceHeightPx = 4)
        val surfaceTexture: SurfaceTexture = mockk()
        val gles = RecordingGlesPlatform()
        private val egl = RecordingEglPlatform()
        val eglOwner = EglOwner(egl.platform, gles.platform)
        val platform = RawOomeTargetPlatform(seam, failure, surfaceTexture)
        val target: TargetOwner

        init {
            eglOwner.open()
            target = TargetOwner(
                captureHandler = Handler(Looper.getMainLooper()),
                eglOwner = eglOwner,
                frameSignalSink = { error("Unexpected source callback") },
                callbackBoundary = object : CaptureCallbackBoundary {
                    override fun onCallbackException(identity: CaptureCallbackIdentity, failure: Exception) {
                        error("Unexpected callback failure: $failure")
                    }
                },
                expectedProjectionToken = ProjectionOwner.Token(),
                platformSdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
                platform = platform,
            )
        }
    }

    private class RawOomeTargetPlatform(
        private val failingSeam: TargetOpenSeam,
        private val failure: OutOfMemoryError,
        private val surfaceTexture: SurfaceTexture,
    ) : TargetPlatform {
        private val surface: Surface = mockk()
        val releasedSurfaceTextures = mutableListOf<SurfaceTexture>()

        override fun createSurfaceTexture(oesTextureName: Int): SurfaceTexture {
            check(oesTextureName == INITIAL_OES_TEXTURE)
            enter(TargetOpenSeam.CreateSurfaceTexture)
            return surfaceTexture
        }

        override fun setDefaultBufferSize(surfaceTexture: SurfaceTexture, widthPx: Int, heightPx: Int) {
            check(surfaceTexture === this.surfaceTexture)
            enter(TargetOpenSeam.SetDefaultBufferSize)
        }

        override fun createSurface(surfaceTexture: SurfaceTexture): Surface {
            check(surfaceTexture === this.surfaceTexture)
            enter(TargetOpenSeam.CreateSurface)
            return surface
        }

        override fun setFrameListener(
            surfaceTexture: SurfaceTexture,
            listener: SurfaceTexture.OnFrameAvailableListener,
            handler: Handler,
        ) = error("Listener installation was not expected")

        override fun clearFrameListener(surfaceTexture: SurfaceTexture) =
            error("Listener removal was not expected")

        override fun updateTexImage(surfaceTexture: SurfaceTexture) =
            error("Frame update was not expected")

        override fun getTransformMatrix(surfaceTexture: SurfaceTexture, destination: FloatArray) =
            error("Transform read was not expected")

        override fun dataSpace(surfaceTexture: SurfaceTexture): Int =
            error("DataSpace read was not expected")

        override fun releaseSurface(surface: Surface) {
            error("No Surface was returned from the failing seam")
        }

        override fun releaseSurfaceTexture(surfaceTexture: SurfaceTexture) {
            check(surfaceTexture === this.surfaceTexture)
            releasedSurfaceTextures += surfaceTexture
        }

        private fun enter(seam: TargetOpenSeam) {
            if (seam == failingSeam) throw failure
        }
    }

    private class OwnerFixture(
        val initialPlan: CapturePlan = capturePlan(sourceWidthPx = 4, sourceHeightPx = 4),
        val replacementPlan: CapturePlan = capturePlan(sourceWidthPx = 6, sourceHeightPx = 4),
        private val useRealCaptureThread: Boolean = false,
        spyOnOwner: Boolean = false,
    ) {
        val projection: MediaProjection = mockk()
        val virtualDisplay: VirtualDisplay = mockk()
        val initialSurfaceTexture: SurfaceTexture = mockk()
        val candidateSurfaceTexture: SurfaceTexture = mockk()
        val initialSurface: Surface = mockk()
        val candidateSurface: Surface = mockk()
        val factPort = RecordingFactPort()
        val targetPlatform = RecordingTargetPlatform(
            initialSurfaceTexture = initialSurfaceTexture,
            candidateSurfaceTexture = candidateSurfaceTexture,
            initialSurface = initialSurface,
            candidateSurface = candidateSurface,
        )
        val projectionPlatform = RecordingProjectionPlatform(
            projection = projection,
            display = virtualDisplay,
            initialSurface = initialSurface,
            candidateSurface = candidateSurface,
        )
        val egl = RecordingEglPlatform()
        val gles = RecordingGlesPlatform()
        private val captureThread: HandlerThread = if (useRealCaptureThread) {
            HandlerThread("CaptureReplacementTest").apply { start() }
        } else {
            mockk()
        }
        private val captureHandler = Handler(if (useRealCaptureThread) captureThread.looper else Looper.getMainLooper())
        var captureThreadQuitCount = 0
            private set

        val owner: SessionCaptureOwner

        init {
            if (!useRealCaptureThread) {
                every { captureThread.quitSafely() } answers {
                    captureThreadQuitCount += 1
                    true
                }
            }
            val poster = object : HandlerTaskPoster {
                override fun post(handler: Handler, task: Runnable): Boolean = handler.post(task)
                override fun postDelayed(handler: Handler, task: Runnable, delayMillis: Long): Boolean =
                    handler.postDelayed(task, delayMillis)

                override fun removeCallbacks(handler: Handler, task: Runnable) = handler.removeCallbacks(task)
            }
            var nextReadbackSampleNanos = READBACK_START_NANOS
            val captureOwner = SessionCaptureOwner(
                captureThread = captureThread,
                captureHandler = captureHandler,
                projectionCallbackHandler = captureHandler,
                handlerTaskPoster = poster,
                factPort = factPort,
                readbackClock = {
                    nextReadbackSampleNanos.also { nextReadbackSampleNanos += READBACK_DURATION_NANOS }
                },
                platformSdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
                projectionPlatform = projectionPlatform,
                eglPlatform = egl.platform,
                glesPlatform = gles.platform,
                targetPlatform = targetPlatform,
                projectionStopCompletion = ProjectionStopCompletion(),
            )
            owner = if (spyOnOwner) spyk(captureOwner) else captureOwner
        }

        fun open(): CaptureOpenResult.Opened {
            owner.adoptProjection(projection)
            assertPostAccepted(owner.postOpen(initialPlan))
            awaitPostedCaptureWork()
            assertSame(initialSurface, projectionPlatform.initialAttachment)
            return factPort.openResult as? CaptureOpenResult.Opened
                ?: error("Capture owner did not open")
        }

        fun awaitPostedCaptureWork() {
            if (useRealCaptureThread) {
                val settled = CountDownLatch(1)
                check(captureHandler.post { settled.countDown() })
                check(settled.await(5, TimeUnit.SECONDS)) { "Capture commands did not return" }
            } else {
                shadowOf(Looper.getMainLooper()).idle()
            }
        }

        fun awaitCaptureThreadExit() {
            check(useRealCaptureThread)
            captureThread.join(5_000)
            check(!captureThread.isAlive) { "Test Capture thread did not finish after resize return" }
        }

        fun deliverSourceFrame(surfaceTexture: SurfaceTexture, callbackTexture: SurfaceTexture = surfaceTexture) {
            val listener = targetPlatform.listenerFor(surfaceTexture)
            check(captureHandler.post { listener.onFrameAvailable(callbackTexture) })
            awaitPostedCaptureWork()
        }

        fun read(plan: CapturePlan, source: CaptureSourceIdentity, carrier: ByteBuffer): CaptureReadResult {
            val results = mutableListOf<CaptureReadResult>()
            assertPostAccepted(owner.postRead(plan, source, carrier) { results += it })
            awaitPostedCaptureWork()
            return results.single()
        }

        fun assertOldTargetStillReadable(source: CaptureSourceIdentity) {
            deliverSourceFrame(initialSurfaceTexture)
            assertSame(source, factPort.sourceIdentities.single())
            val carrier = ByteBuffer.allocateDirect(initialPlan.rgbaCarrierByteCount)
            assertTrue(read(initialPlan, source, carrier) is CaptureReadResult.Filled)
            assertEquals(listOf(initialSurfaceTexture), targetPlatform.updatedSurfaceTextures)
            assertEquals(1, gles.readPixelsCount)
            assertContentEquals(ByteArray(carrier.capacity()) { READBACK_BYTE }, carrierBytes(carrier))
            assertTrue(factPort.captureFailures.isEmpty())
        }
    }

    private class RecordingFactPort : SessionCaptureFactPort {
        var openResult: CaptureOpenResult? = null
            private set
        var onApplyResult: ((CaptureApplyResult) -> Unit)? = null
        val applyResults = mutableListOf<CaptureApplyResult>()
        val sourceIdentities = mutableListOf<CaptureSourceIdentity>()
        val captureFailures = mutableListOf<Exception>()

        override fun onOpenReturned(result: CaptureOpenResult) {
            check(openResult == null)
            openResult = result
        }

        override fun onApplyReturned(result: CaptureApplyResult) {
            applyResults += result
            onApplyResult?.invoke(result)
        }

        override fun onSourceAvailable(sourceIdentity: CaptureSourceIdentity) {
            sourceIdentities += sourceIdentity
        }

        override fun onProjectionStopped(projectionIdentity: CaptureProjectionIdentity) =
            error("Unexpected projection stop")

        override fun onCapturedContentResize(projectionIdentity: CaptureProjectionIdentity, widthPx: Int, heightPx: Int) =
            error("Unexpected captured-content resize")

        override fun onCapturedContentVisibilityChanged(projectionIdentity: CaptureProjectionIdentity, isVisible: Boolean) =
            error("Unexpected captured-content visibility")

        override fun onCaptureNotificationException(failure: Exception) {
            captureFailures += failure
        }
    }

    private class RecordingProjectionPlatform(
        private val projection: MediaProjection,
        private val display: VirtualDisplay,
        private val initialSurface: Surface,
        private val candidateSurface: Surface,
    ) : ProjectionPlatform {
        val surfacesAtResize = mutableListOf<Surface>()
        val explicitlyDetachedSurfaces = mutableListOf<Surface>()
        var onResizeEntered: (() -> Unit)? = null
        var onReleaseEntered: (() -> Unit)? = null
        var resizeFailure: Exception? = null
        var configuredDisplay: Triple<Int, Int, Int>? = null
            private set
        var replacementFailure: Exception? = null
        var releaseFailure: Exception? = null
        var initialAttachment: Surface? = null
            private set
        var platformAttachedSurface: Surface? = null
            private set
        var resizeCount = 0
            private set
        var replacementSurfaceCount = 0
            private set
        var detachSurfaceCount = 0
            private set
        var releaseCount = 0
            private set
        var unregisterCount = 0
            private set
        var stopCount = 0
            private set
        lateinit var registeredCallback: MediaProjection.Callback
            private set

        override fun registerCallback(projection: MediaProjection, callback: MediaProjection.Callback, handler: Handler) {
            check(projection === this.projection)
            registeredCallback = callback
        }

        override fun createVirtualDisplay(
            projection: MediaProjection,
            widthPx: Int,
            heightPx: Int,
            densityDpi: Int,
        ): VirtualDisplay {
            check(projection === this.projection)
            configuredDisplay = Triple(widthPx, heightPx, densityDpi)
            return display
        }

        override fun resize(display: VirtualDisplay, widthPx: Int, heightPx: Int, densityDpi: Int) {
            check(display === this.display)
            resizeCount += 1
            surfacesAtResize += checkNotNull(platformAttachedSurface)
            // The platform may mutate before throwing; failure is not a rollback receipt.
            configuredDisplay = Triple(widthPx, heightPx, densityDpi)
            onResizeEntered?.invoke()
            resizeFailure?.let { throw it }
        }

        override fun setSurface(display: VirtualDisplay, surface: Surface?) {
            check(display === this.display)
            when {
                surface === initialSurface -> {
                    check(configuredDisplay != null)
                    check(initialAttachment == null && platformAttachedSurface == null)
                    initialAttachment = initialSurface
                    platformAttachedSurface = initialSurface
                }

                surface === candidateSurface -> {
                    replacementSurfaceCount += 1
                    platformAttachedSurface = candidateSurface
                    replacementFailure?.let { throw it }
                }

                surface == null -> {
                    detachSurfaceCount += 1
                    explicitlyDetachedSurfaces += checkNotNull(platformAttachedSurface)
                    platformAttachedSurface = null
                }

                else -> error("Unexpected VirtualDisplay Surface")
            }
        }

        override fun release(display: VirtualDisplay) {
            check(display === this.display)
            releaseCount += 1
            onReleaseEntered?.invoke()
            releaseFailure?.let { throw it }
            platformAttachedSurface = null
        }

        override fun unregisterCallback(projection: MediaProjection, callback: MediaProjection.Callback) {
            check(projection === this.projection)
            unregisterCount += 1
        }

        override fun stop(projection: MediaProjection) {
            check(projection === this.projection)
            stopCount += 1
        }
    }

    private data class BufferSize(val texture: SurfaceTexture, val widthPx: Int, val heightPx: Int)

    private class RecordingTargetPlatform(
        private val initialSurfaceTexture: SurfaceTexture,
        private val candidateSurfaceTexture: SurfaceTexture,
        private val initialSurface: Surface,
        private val candidateSurface: Surface,
    ) : TargetPlatform {
        var candidateSurfaceCreationFailure: Exception? = null
        var candidateSurfaceTextureReleaseFailure: Exception? = null
        val createdSurfaceTextures = mutableListOf<SurfaceTexture>()
        val configuredBufferSizes = mutableListOf<BufferSize>()
        val surfaceReleaseAttempts = mutableListOf<Surface>()
        val releasedSurfaces = mutableListOf<Surface>()
        val surfaceTextureReleaseAttempts = mutableListOf<SurfaceTexture>()
        val releasedSurfaceTextures = mutableListOf<SurfaceTexture>()
        val updatedSurfaceTextures = mutableListOf<SurfaceTexture>()
        val frameAccessSurfaceTextures = mutableListOf<SurfaceTexture>()
        var initialSurfaceReleaseFailure: Exception? = null
        var onInitialListenerRemoval: (() -> Unit)? = null
        var initialListenerRemovalCount = 0
            private set
        var candidateListenerRemovalCount = 0
            private set
        private var initialListener: SurfaceTexture.OnFrameAvailableListener? = null
        private var candidateListener: SurfaceTexture.OnFrameAvailableListener? = null

        override fun createSurfaceTexture(oesTextureName: Int): SurfaceTexture = when (oesTextureName) {
            INITIAL_OES_TEXTURE -> initialSurfaceTexture
            CANDIDATE_OES_TEXTURE -> candidateSurfaceTexture
            else -> error("Unexpected OES texture name")
        }.also { createdSurfaceTextures += it }

        override fun setDefaultBufferSize(surfaceTexture: SurfaceTexture, widthPx: Int, heightPx: Int) {
            configuredBufferSizes += BufferSize(surfaceTexture, widthPx, heightPx)
        }

        override fun createSurface(surfaceTexture: SurfaceTexture): Surface = when {
            surfaceTexture === initialSurfaceTexture -> initialSurface
            surfaceTexture === candidateSurfaceTexture -> {
                candidateSurfaceCreationFailure?.let { throw it }
                candidateSurface
            }

            else -> error("Unexpected SurfaceTexture")
        }

        override fun setFrameListener(
            surfaceTexture: SurfaceTexture,
            listener: SurfaceTexture.OnFrameAvailableListener,
            handler: Handler,
        ) {
            when {
                surfaceTexture === initialSurfaceTexture -> initialListener = listener
                surfaceTexture === candidateSurfaceTexture -> candidateListener = listener
                else -> error("Unexpected SurfaceTexture listener")
            }
        }

        override fun clearFrameListener(surfaceTexture: SurfaceTexture) {
            when {
                surfaceTexture === initialSurfaceTexture -> {
                    initialListenerRemovalCount += 1
                    onInitialListenerRemoval?.invoke()
                }

                surfaceTexture === candidateSurfaceTexture -> candidateListenerRemovalCount += 1
                else -> error("Unexpected SurfaceTexture listener removal")
            }
        }

        override fun updateTexImage(surfaceTexture: SurfaceTexture) {
            frameAccessSurfaceTextures += surfaceTexture
            updatedSurfaceTextures += surfaceTexture
        }

        override fun getTransformMatrix(surfaceTexture: SurfaceTexture, destination: FloatArray) {
            frameAccessSurfaceTextures += surfaceTexture
            destination.fill(0f)
            destination[0] = 1f
            destination[5] = 1f
            destination[10] = 1f
            destination[15] = 1f
        }

        override fun dataSpace(surfaceTexture: SurfaceTexture): Int {
            frameAccessSurfaceTextures += surfaceTexture
            return DataSpace.DATASPACE_UNKNOWN
        }

        override fun releaseSurface(surface: Surface) {
            surfaceReleaseAttempts += surface
            if (surface === initialSurface) initialSurfaceReleaseFailure?.let { throw it }
            releasedSurfaces += surface
        }

        override fun releaseSurfaceTexture(surfaceTexture: SurfaceTexture) {
            surfaceTextureReleaseAttempts += surfaceTexture
            if (surfaceTexture === candidateSurfaceTexture) {
                candidateSurfaceTextureReleaseFailure?.let { throw it }
            }
            releasedSurfaceTextures += surfaceTexture
        }

        fun listenerFor(surfaceTexture: SurfaceTexture): SurfaceTexture.OnFrameAvailableListener = when {
            surfaceTexture === initialSurfaceTexture -> checkNotNull(initialListener)
            surfaceTexture === candidateSurfaceTexture -> checkNotNull(candidateListener)
            else -> error("Unexpected SurfaceTexture listener lookup")
        }
    }

    private class RecordingEglPlatform {
        val platform: EglPlatform = mockk()
        private val display: EGLDisplay = mockk()
        private val config: EGLConfig = mockk()
        private val context: EGLContext = mockk()
        private val pbuffer: EGLSurface = mockk()
        private var currentDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var currentContext: EGLContext = EGL14.EGL_NO_CONTEXT
        private var currentSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        var unbindCount = 0
            private set
        var destroyContextCount = 0
            private set
        var destroySurfaceCount = 0
            private set
        var releaseThreadCount = 0
            private set
        var releaseInitializationCount = 0
            private set

        init {
            every { platform.currentDisplay } answers { currentDisplay }
            every { platform.currentContext } answers { currentContext }
            every { platform.currentReadSurface } answers { currentSurface }
            every { platform.currentDrawSurface } answers { currentSurface }
            every { platform.getDefaultDisplay() } returns display
            every { platform.initialize(display) } returns true
            every { platform.chooseConfig(display, any(), any(), any()) } answers {
                arg<Array<EGLConfig?>>(2)[0] = config
                arg<IntArray>(3)[0] = 1
                true
            }
            every { platform.createContext(display, config, any()) } returns context
            every { platform.createPbufferSurface(display, config, any()) } returns pbuffer
            every { platform.makeCurrent(display, any(), any()) } answers {
                val returnedContext = thirdArg<EGLContext>()
                if (returnedContext === EGL14.EGL_NO_CONTEXT) {
                    unbindCount += 1
                    currentDisplay = EGL14.EGL_NO_DISPLAY
                    currentContext = EGL14.EGL_NO_CONTEXT
                    currentSurface = EGL14.EGL_NO_SURFACE
                } else {
                    currentDisplay = display
                    currentContext = context
                    currentSurface = pbuffer
                }
                true
            }
            every { platform.destroyContext(display, context) } answers {
                destroyContextCount += 1
                true
            }
            every { platform.destroySurface(display, pbuffer) } answers {
                destroySurfaceCount += 1
                true
            }
            every { platform.releaseDisplayInitialization(display) } answers {
                releaseInitializationCount += 1
                true
            }
            every { platform.releaseThread() } answers {
                releaseThreadCount += 1
                true
            }
            every { platform.getError() } returns EGL14.EGL_SUCCESS
        }
    }

    private class RecordingGlesPlatform {
        val platform: GlesPlatform = mockk(relaxed = true)
        val deletedTextures = mutableListOf<Int>()
        var readPixelsCount = 0
            private set
        private val generatedTextureNames = intArrayOf(INITIAL_OES_TEXTURE, OUTPUT_TEXTURE, CANDIDATE_OES_TEXTURE, REPLACEMENT_OUTPUT_TEXTURE)
        private var nextTextureIndex = 0
        private var nextFramebufferName = FRAMEBUFFER_NAME
        private var nextShaderName = FIRST_SHADER_NAME
        private var nextProgramName = PROGRAM_NAME
        private var pendingGlError = GLES20.GL_NO_ERROR
        var candidateAllocationError = GLES20.GL_NO_ERROR
        var candidateAllocationReturnsName = true
        var candidateDeletionError = GLES20.GL_NO_ERROR
        var outputRedBits = 8

        init {
            every { platform.getError() } answers {
                val error = pendingGlError
                pendingGlError = GLES20.GL_NO_ERROR
                error
            }
            every { platform.getExtensions() } returns "GL_OES_EGL_image_external"
            every { platform.getInteger(any(), any()) } answers {
                when (firstArg<Int>()) {
                    GLES20.GL_MAX_TEXTURE_SIZE -> secondArg<IntArray>()[0] = 4_096
                    GLES20.GL_MAX_VIEWPORT_DIMS -> {
                        secondArg<IntArray>()[0] = 4_096
                        secondArg<IntArray>()[1] = 4_096
                    }

                    GLES20.GL_RED_BITS -> secondArg<IntArray>()[0] = outputRedBits
                    GLES20.GL_GREEN_BITS,
                    GLES20.GL_BLUE_BITS,
                        -> secondArg<IntArray>()[0] = 8

                    else -> error("Unexpected GLES integer query")
                }
            }
            every { platform.getFragmentHighFloatPrecisionFormat(any(), any()) } answers {
                firstArg<IntArray>().fill(0)
                secondArg<IntArray>().fill(0)
            }
            every { platform.genTextures(any()) } answers {
                val name = generatedTextureNames[nextTextureIndex++]
                val names = firstArg<IntArray>()
                if (name == CANDIDATE_OES_TEXTURE) {
                    pendingGlError = candidateAllocationError
                    names[0] = if (candidateAllocationReturnsName) name else 0
                } else {
                    names[0] = name
                }
            }
            every { platform.deleteTextures(any()) } answers {
                val name = firstArg<IntArray>()[0]
                deletedTextures += name
                if (name == CANDIDATE_OES_TEXTURE) pendingGlError = candidateDeletionError
            }
            every { platform.genFramebuffers(any()) } answers {
                firstArg<IntArray>()[0] = nextFramebufferName++
            }
            every { platform.createShader(any()) } answers { nextShaderName++ }
            every { platform.getShaderCompileStatus(any(), any()) } answers {
                secondArg<IntArray>()[0] = GLES20.GL_TRUE
            }
            every { platform.createProgram() } answers { nextProgramName++ }
            every { platform.getProgramLinkStatus(any(), any()) } answers {
                secondArg<IntArray>()[0] = GLES20.GL_TRUE
            }
            every { platform.getUniformLocation(any(), any()) } returns 1
            every { platform.checkFramebufferStatus() } returns GLES20.GL_FRAMEBUFFER_COMPLETE
            every { platform.readPixels(any(), any(), any()) } answers {
                val carrier = thirdArg<ByteBuffer>()
                for (index in 0 until carrier.limit()) carrier.put(index, READBACK_BYTE)
                readPixelsCount += 1
            }
        }
    }

    private companion object {
        private const val INITIAL_OES_TEXTURE = 101
        private const val OUTPUT_TEXTURE = 102
        private const val CANDIDATE_OES_TEXTURE = 103
        private const val REPLACEMENT_OUTPUT_TEXTURE = 104
        private const val FRAMEBUFFER_NAME = 201
        private const val FIRST_SHADER_NAME = 301
        private const val PROGRAM_NAME = 401
        private const val READBACK_START_NANOS = 10L
        private const val READBACK_DURATION_NANOS = 7L
        private const val READBACK_BYTE: Byte = 73

        private fun assertPostAccepted(result: PostResult) {
            when (result) {
                PostResult.Accepted -> Unit
                is PostResult.Rejected -> {
                    result.acknowledgeSettlement()
                    fail("Capture command was rejected", result.cause)
                }
            }
        }

        private fun carrierBytes(carrier: ByteBuffer): ByteArray =
            ByteArray(carrier.capacity()) { carrier[it] }

        private fun capturePlan(
            sourceWidthPx: Int,
            sourceHeightPx: Int,
            targetMode: CaptureTargetMode = CaptureTargetMode.Full,
            targetWidthPx: Int = sourceWidthPx,
            targetHeightPx: Int = sourceHeightPx,
            rotation: Rotation = Rotation.Degrees0,
            densityDpi: Int = 320,
            outputWidthPx: Int = 2,
        ): CapturePlan = CapturePlan(
            appliedSourceRect = ImageRect.create(0, 0, sourceWidthPx, sourceHeightPx),
            rotation = rotation,
            mirror = Mirror.None,
            colorMode = ColorMode.Color,
            sourceWidthPx = sourceWidthPx,
            sourceHeightPx = sourceHeightPx,
            densityDpi = densityDpi,
            targetMode = targetMode,
            minimumTargetWidthPx = targetWidthPx,
            minimumTargetHeightPx = targetHeightPx,
            rgbaLayout = Rgba8888Layout.create(widthPx = outputWidthPx, heightPx = 2),
        )
    }
}
