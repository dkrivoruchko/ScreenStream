package io.screenstream.capture.internal.capture

import android.os.Build
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
@LooperMode(LooperMode.Mode.PAUSED)
internal class CaptureOwnerTargetReplacementTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    fun fullReplacementSelectsTheNewSurfaceBeforeDisplayResize() {
        val replacement = capturePlan(6, 8)
        CaptureOwnerFixture(initialPlan = capturePlan(8, 6), replacementPlan = replacement).use { fixture ->
            val initial = fixture.open()
            val display = fixture.projectionPlatform
            display.onResizeEntered = {
                // Inject reentry on the Capture lane to observe consumer selection before resize returns.
                val texture = fixture.candidateSurfaceTexture
                fixture.targetPlatform.listenerFor(texture).onFrameAvailable(texture)
                assertTrue(fixture.factPort.applyResults.isEmpty())
                assertNotSame(initial.sourceIdentity, fixture.factPort.sourceIdentities.single())
                assertTrue(fixture.targetPlatform.surfaceReleaseAttempts.isEmpty())
            }
            val applied = assertIs<CaptureApplyResult.Applied>(fixture.applyPlan(replacement))
            assertSame(applied.sourceIdentity, fixture.factPort.sourceIdentities.single())
            assertSame(fixture.candidateSurface, display.surfacesAtResize.single())
            assertEquals(DisplayConfiguration(6, 8, 320), display.configuredDisplay)
            assertEquals(listOf(fixture.initialSurface), fixture.targetPlatform.releasedSurfaces)
            assertEquals(listOf(fixture.initialSurfaceTexture), fixture.targetPlatform.releasedSurfaceTextures)
            assertEquals(0, display.detachSurfaceCount)
            assertEquals(0, display.releaseAttempts)

            val carrier = sentinelCarrier(replacement.rgbaLayout.byteCount)
            assertIs<CaptureReadResult.Filled>(fixture.read(replacement, applied.sourceIdentity, carrier))
            assertSame(fixture.candidateSurfaceTexture, fixture.targetPlatform.latchAttempts.single())
            assertReadback(replacement, carrier)
        }
    }

    @Test
    fun failedOldListenerRemovalRetainsItsTargetDespiteProvedDisplayRelease() {
        CaptureOwnerFixture().use { fixture ->
            val opened = fixture.open()
            fixture.assertOldTargetStillReadable(opened.sourceIdentity)
            val oldTexture = fixture.initialSurfaceTexture
            val oldListener = fixture.targetPlatform.listenerFor(oldTexture)
            val failure = IllegalStateException("old listener removal may have taken effect")
            fixture.targetPlatform.initial.onClear = {
                // The prior read consumed the opportunity, so coalescing cannot mask a missing listener fence.
                oldListener.onFrameAvailable(oldTexture)
                assertEquals(listOf(opened.sourceIdentity), fixture.factPort.sourceIdentities)
                throw failure
            }

            assertInvalidatingFailure(fixture.applyPlan(fixture.replacementPlan), failure)
            assertEquals(0, fixture.projectionPlatform.replacementSurfaceCount)
            assertEquals(0, fixture.projectionPlatform.resizeCount)
            assertSame(fixture.initialSurface, fixture.projectionPlatform.attachedSurface)
            assertTrue(fixture.targetPlatform.surfaceReleaseAttempts.isEmpty())
            fixture.retire()

            assertEquals(1, fixture.projectionPlatform.releaseAttempts)
            assertEquals(listOf(fixture.initialSurface), fixture.projectionPlatform.explicitlyDetachedSurfaces)
            assertNull(fixture.projectionPlatform.attachedSurface)
            assertEquals(1, fixture.targetPlatform.initial.clearAttempts)
            assertEquals(0, fixture.targetPlatform.candidate.clearAttempts)
            assertEquals(listOf(fixture.candidateSurface), fixture.targetPlatform.surfaceReleaseAttempts)
            assertEquals(listOf(fixture.candidateSurface), fixture.targetPlatform.releasedSurfaces)
            assertEquals(listOf(fixture.candidateSurfaceTexture), fixture.targetPlatform.surfaceTextureReleaseAttempts)
            assertEquals(listOf(fixture.candidateSurfaceTexture), fixture.targetPlatform.releasedSurfaceTextures)
            assertEquals(1, fixture.gles.textureDeletionAttempts.count { it == fixture.targetPlatform.candidate.textureName })
            assertFalse(fixture.gles.textureDeletionAttempts.contains(fixture.targetPlatform.initial.textureName))
            assertHealthyEglRetirementBlocked(fixture)
            assertTrue(fixture.factPort.captureFailures.isEmpty())
        }
    }

    @Test
    fun partialCandidateRegistrationMustBeClearedBeforeItsUnattachedSurfaceCanRetire() {
        for (clearFails in listOf(true, false)) {
            CaptureOwnerFixture().use { fixture ->
                val opened = fixture.open()
                val registration = IllegalStateException("listener installed before failure")
                val target = fixture.targetPlatform
                target.candidate.onListenerInstalled = { throw registration }
                if (clearFails) target.candidate.onClear = { throw IllegalStateException("listener removal unproved") }
                assertInvalidatingFailure(fixture.applyPlan(fixture.replacementPlan), registration)
                assertEquals(listOf(fixture.initialSurface), fixture.projectionPlatform.offeredSurfaces)
                assertTrue(fixture.projectionPlatform.surfacesAtResize.isEmpty())
                fixture.deliverSourceFrame(fixture.candidateSurfaceTexture)
                assertTrue(fixture.factPort.sourceIdentities.isEmpty())
                assertInvalidatedRead(fixture, fixture.initialPlan, opened.sourceIdentity)
                fixture.retire()
                fixture.retire()
                assertEquals(1, target.candidate.clearAttempts)
                assertEquals(1, target.initial.clearAttempts)
                if (clearFails) {
                    assertEquals(listOf(fixture.initialSurface), target.surfaceReleaseAttempts)
                    assertEquals(listOf(fixture.initialSurfaceTexture), target.surfaceTextureReleaseAttempts)
                    assertFalse(target.candidate.textureName in fixture.gles.textureDeletionAttempts)
                    assertHealthyEglRetirementBlocked(fixture)
                } else {
                    assertEquals(listOf(fixture.initialSurface, fixture.candidateSurface), target.releasedSurfaces)
                    assertEquals(listOf(fixture.initialSurfaceTexture, fixture.candidateSurfaceTexture), target.releasedSurfaceTextures)
                    fixture.assertEglRetired()
                }
            }
        }
    }

    @Test
    fun ambiguousReplacementRequiresDisplayReleaseProofBeforeEitherTargetCanRetire() {
        for (releaseReturns in listOf(true, false)) {
            CaptureOwnerFixture().use { fixture ->
                val opened = fixture.open()
                // Keep a real old-source opportunity available across the failure.
                fixture.deliverSourceFrame(fixture.initialSurfaceTexture)
                val replacementFailure = IllegalStateException("setSurface effect then failure")
                fixture.projectionPlatform.replacementFailure = replacementFailure
                if (!releaseReturns) fixture.projectionPlatform.releaseFailure = IllegalStateException("display release unproved")
                fixture.projectionPlatform.onReleaseEntered = {
                    assertSame(fixture.candidateSurface, fixture.projectionPlatform.attachedSurface)
                    assertTrue(fixture.targetPlatform.surfaceReleaseAttempts.isEmpty())
                    assertTrue(fixture.targetPlatform.surfaceTextureReleaseAttempts.isEmpty())
                }

                assertInvalidatingFailure(fixture.applyPlan(fixture.replacementPlan), replacementFailure)
                assertSame(fixture.candidateSurface, fixture.projectionPlatform.attachedSurface)
                assertEquals(0, fixture.projectionPlatform.resizeCount)
                assertEquals(1, fixture.projectionPlatform.replacementSurfaceCount)
                fixture.deliverSourceFrame(fixture.initialSurfaceTexture)
                fixture.deliverSourceFrame(fixture.candidateSurfaceTexture)
                assertEquals(listOf(opened.sourceIdentity), fixture.factPort.sourceIdentities)
                assertInvalidatedRead(fixture, fixture.initialPlan, opened.sourceIdentity)
                assertInvalidatedApply(fixture, fixture.initialPlan)

                fixture.retire()
                fixture.retire()

                assertEquals(1, fixture.projectionPlatform.releaseAttempts)
                assertEquals(0, fixture.projectionPlatform.detachSurfaceCount)
                assertEquals(1, fixture.targetPlatform.initial.clearAttempts)
                assertEquals(1, fixture.targetPlatform.candidate.clearAttempts)
                assertEquals(1, fixture.projectionPlatform.unregisterAttempts)
                assertEquals(1, fixture.projectionPlatform.stopCount)
                fixture.assertQuitRequestedOnce()
                if (releaseReturns) {
                    assertNull(fixture.projectionPlatform.attachedSurface)
                    val releasedSurfaces = fixture.targetPlatform.releasedSurfaces
                    assertEquals(2, releasedSurfaces.size)
                    assertEquals(1, releasedSurfaces.count { it === fixture.initialSurface })
                    assertEquals(1, releasedSurfaces.count { it === fixture.candidateSurface })
                    val releasedTextures = fixture.targetPlatform.releasedSurfaceTextures
                    assertEquals(2, releasedTextures.size)
                    assertEquals(1, releasedTextures.count { it === fixture.initialSurfaceTexture })
                    assertEquals(1, releasedTextures.count { it === fixture.candidateSurfaceTexture })
                    assertEquals(1, fixture.retirementEvents.count { it == RetirementEvent.ContextDestroyed })
                    assertEquals(1, fixture.retirementEvents.count { it == RetirementEvent.InitializationReleased })
                } else {
                    assertSame(fixture.candidateSurface, fixture.projectionPlatform.attachedSurface)
                    assertTrue(fixture.targetPlatform.surfaceReleaseAttempts.isEmpty())
                    assertTrue(fixture.targetPlatform.surfaceTextureReleaseAttempts.isEmpty())
                    assertEquals(listOf(fixture.gles.outputTextures.first()), fixture.gles.textureDeletionAttempts)
                    assertHealthyEglRetirementBlocked(fixture)
                }

                fixture.deliverSourceFrame(fixture.initialSurfaceTexture)
                fixture.deliverSourceFrame(fixture.candidateSurfaceTexture)
                assertEquals(listOf(opened.sourceIdentity), fixture.factPort.sourceIdentities)
                assertTrue(fixture.factPort.captureFailures.isEmpty())
            }
        }
    }

    @Test
    fun retirementDuringSurfaceReplacementWaitsForDisplayRelease() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val failure = IllegalStateException("replacement threw after changing the surface")
        CaptureOwnerFixture(useRealCaptureThread = true).use { fixture ->
            fixture.open()
            val display = fixture.projectionPlatform
            display.onReplacementEntered = {
                entered.countDown()
                assertTrue(resume.await(5, TimeUnit.SECONDS), "Replacement remained blocked")
            }
            display.replacementFailure = failure
            display.onReleaseEntered = {
                assertTrue(fixture.targetPlatform.surfaceReleaseAttempts.isEmpty())
                assertTrue(fixture.targetPlatform.surfaceTextureReleaseAttempts.isEmpty())
            }
            try {
                assertPostAccepted(fixture.owner.postApply(fixture.replacementPlan))
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                fixture.owner.requestRetirement()
                assertSame(fixture.candidateSurface, display.attachedSurface)
                assertTrue(fixture.factPort.applyResults.isEmpty())
                assertTrue(fixture.targetPlatform.surfaceReleaseAttempts.isEmpty())
                assertTrue(fixture.targetPlatform.surfaceTextureReleaseAttempts.isEmpty())
                assertFalse(fixture.projectionStopCompletion.isCompleted)
                assertEquals(0, display.releaseAttempts)
            } finally {
                resume.countDown()
                fixture.retire()
            }
            assertInvalidatingFailure(fixture.factPort.applyResults.single(), failure)
            assertTrue(display.surfacesAtResize.isEmpty())
            assertTrue(display.explicitlyDetachedSurfaces.isEmpty())
            assertEquals(1, fixture.retirementEvents.count { it == RetirementEvent.DisplayReleased })
            assertEquals(listOf(fixture.initialSurface, fixture.candidateSurface), fixture.targetPlatform.releasedSurfaces)
            assertEquals(listOf(fixture.initialSurfaceTexture, fixture.candidateSurfaceTexture), fixture.targetPlatform.releasedSurfaceTextures)
            fixture.assertEglRetired()
        }
    }

    @Test
    fun retainedTargetKeepsItsExtentUntilADensityResizeFailureInvalidatesIt() {
        val initial = capturePlan(8, 8, CaptureTargetMode.Downscaled, 4, 4)
        CaptureOwnerFixture(initialPlan = initial).use { fixture ->
            val opened = fixture.open()
            val changed = capturePlan(8, 8, CaptureTargetMode.Downscaled, 2, 2, densityDpi = 480)

            val applied = assertIs<CaptureApplyResult.Applied>(fixture.applyPlan(changed))
            assertSame(changed, applied.plan)
            assertSame(opened.sourceIdentity, applied.sourceIdentity)
            assertSame(fixture.initialSurface, fixture.projectionPlatform.attachedSurface)
            assertEquals(DisplayConfiguration(4, 4, 480), fixture.projectionPlatform.configuredDisplay)
            assertEquals(1, fixture.projectionPlatform.resizeCount)
            assertEquals(0, fixture.projectionPlatform.replacementSurfaceCount)

            assertTrue(fixture.factPort.sourceIdentities.isEmpty())
            val failure = IllegalStateException("density resize failed after changing display configuration")
            fixture.projectionPlatform.resizeFailure = failure
            val newDensity = capturePlan(8, 8, CaptureTargetMode.Downscaled, 2, 2, densityDpi = 640)
            assertFirstFrameFencedDuringApplyPublication(fixture, fixture.initialSurfaceTexture)
            assertPostAccepted(fixture.owner.postApply(newDensity))
            fixture.drain()
            fixture.factPort.onApplyResult = null

            assertEquals(2, fixture.factPort.applyResults.size)
            assertInvalidatingFailure(fixture.factPort.applyResults.last(), failure)
            assertEquals(DisplayConfiguration(4, 4, 640), fixture.projectionPlatform.configuredDisplay)
            assertEquals(listOf(fixture.initialSurface, fixture.initialSurface), fixture.projectionPlatform.surfacesAtResize)
            assertEquals(0, fixture.projectionPlatform.replacementSurfaceCount)

            assertEquals(emptyList(), fixture.factPort.sourceIdentities, "Invalidated Target published a source opportunity")
            assertTrue(fixture.factPort.captureFailures.isEmpty())
            assertInvalidatedRead(fixture, changed, opened.sourceIdentity)
            // A healthy graph would deny this plan during capacity preflight.
            assertInvalidatedApply(fixture, planWithUnsupportedOutput(changed))
            assertTrue(fixture.targetPlatform.releasedSurfaces.isEmpty())

            fixture.retire()

            assertEquals(listOf(fixture.initialSurface), fixture.projectionPlatform.explicitlyDetachedSurfaces)
            assertEquals(1, fixture.projectionPlatform.releaseAttempts)
            assertEquals(listOf(fixture.initialSurface), fixture.targetPlatform.releasedSurfaces)
            assertEquals(listOf(fixture.initialSurfaceTexture), fixture.targetPlatform.releasedSurfaceTextures)
        }
    }

    @Test
    fun attachedCandidateResizeFailureRetainsCurrentAndRetiringRoots() {
        CaptureOwnerFixture(
            initialPlan = capturePlan(8, 8, CaptureTargetMode.Downscaled, 4, 4),
            replacementPlan = capturePlan(8, 8, CaptureTargetMode.Downscaled, 6, 6),
        ).use { fixture ->
            val opened = fixture.open()
            val failure = IllegalStateException("display resize failed after possible mutation")
            fixture.projectionPlatform.resizeFailure = failure
            assertFirstFrameFencedDuringApplyPublication(fixture, fixture.candidateSurfaceTexture)

            assertPostAccepted(fixture.owner.postApply(fixture.replacementPlan))
            fixture.drain()

            fixture.factPort.onApplyResult = null
            assertInvalidatingFailure(fixture.factPort.applyResults.single(), failure)
            assertTrue(fixture.factPort.sourceIdentities.isEmpty())
            assertEquals(DisplayConfiguration(6, 6, 320), fixture.projectionPlatform.configuredDisplay)
            assertEquals(1, fixture.projectionPlatform.replacementSurfaceCount)
            assertSame(fixture.candidateSurface, fixture.projectionPlatform.attachedSurface)
            assertTrue(fixture.targetPlatform.releasedSurfaces.isEmpty())
            assertInvalidatedRead(fixture, fixture.initialPlan, opened.sourceIdentity)
            fixture.projectionPlatform.resizeFailure = null
            assertInvalidatedApply(fixture, fixture.initialPlan)

            // The candidate has detach proof. The old Target still needs its retained replacement proof.
            fixture.projectionPlatform.releaseFailure = IllegalStateException("display release failed after detach")
            fixture.retire()
            assertEquals(listOf(fixture.candidateSurface), fixture.projectionPlatform.explicitlyDetachedSurfaces)
            assertEquals(listOf(fixture.candidateSurface, fixture.initialSurface), fixture.targetPlatform.releasedSurfaces)
            assertEquals(listOf(fixture.candidateSurfaceTexture, fixture.initialSurfaceTexture), fixture.targetPlatform.releasedSurfaceTextures)
            assertTrue(fixture.factPort.captureFailures.isEmpty())
            assertEquals(1, fixture.projectionPlatform.releaseAttempts)
            assertEquals(1, fixture.projectionPlatform.resizeCount)
        }
    }

    @Test
    fun retirementDuringResizeWaitsForBothTargetsUntilResizeReturns() {
        val entered = CountDownLatch(1)
        val allowReturn = CountDownLatch(1)
        val failure = IllegalStateException("resize returned failure after blocked entry")
        CaptureOwnerFixture(
            initialPlan = capturePlan(8, 8, CaptureTargetMode.Downscaled, 4, 4),
            replacementPlan = capturePlan(8, 8, CaptureTargetMode.Downscaled, 6, 6),
            useRealCaptureThread = true,
        ).use { fixture ->
            try {
                fixture.open()
                fixture.projectionPlatform.resizeFailure = failure
                fixture.projectionPlatform.onResizeEntered = {
                    entered.countDown()
                    check(allowReturn.await(5, TimeUnit.SECONDS)) { "Test did not release the entered resize" }
                }
                assertPostAccepted(fixture.owner.postApply(fixture.replacementPlan))
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                assertSame(fixture.candidateSurface, fixture.projectionPlatform.attachedSurface)
                assertSame(fixture.candidateSurface, fixture.projectionPlatform.surfacesAtResize.single())
                assertTrue(fixture.factPort.applyResults.isEmpty())
                assertTrue(fixture.targetPlatform.releasedSurfaces.isEmpty())
                assertTrue(fixture.targetPlatform.releasedSurfaceTextures.isEmpty())
                assertEquals(0, fixture.projectionPlatform.releaseAttempts)
                // Request retirement while resize is still entered. The gate controls the actual return, so both
                // targets and the absent Apply result can be checked independently of the retirement request.
                fixture.owner.requestRetirement()
                assertTrue(fixture.factPort.applyResults.isEmpty())
                assertTrue(fixture.targetPlatform.releasedSurfaces.isEmpty())
                assertEquals(0, fixture.projectionPlatform.releaseAttempts)
            } finally {
                allowReturn.countDown()
                fixture.retire()
            }

            assertInvalidatingFailure(fixture.factPort.applyResults.single(), failure)
            assertEquals(listOf(fixture.candidateSurface), fixture.projectionPlatform.explicitlyDetachedSurfaces)
            assertEquals(listOf(fixture.candidateSurface, fixture.initialSurface), fixture.targetPlatform.releasedSurfaces)
            assertEquals(listOf(fixture.candidateSurfaceTexture, fixture.initialSurfaceTexture), fixture.targetPlatform.releasedSurfaceTextures)
            assertEquals(1, fixture.projectionPlatform.releaseAttempts)
            assertEquals(1, fixture.projectionPlatform.resizeCount)
            assertTrue(fixture.factPort.captureFailures.isEmpty())
        }
    }

    @Test
    fun oldSurfaceReleaseFailureInvalidatesCaptureAndBlocksItsTextureRelease() {
        CaptureOwnerFixture().use { fixture ->
            val opened = fixture.open()
            val oldSurfaceReleaseFailure = IllegalStateException("old Surface release failed")
            fixture.targetPlatform.initial.surfaceReleaseFailure = oldSurfaceReleaseFailure

            assertInvalidatingFailure(fixture.applyPlan(fixture.replacementPlan), oldSurfaceReleaseFailure)
            assertSame(fixture.candidateSurface, fixture.projectionPlatform.attachedSurface)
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

            fixture.retire()

            assertEquals(
                listOf(fixture.initialSurface, fixture.candidateSurface),
                fixture.targetPlatform.surfaceReleaseAttempts,
            )
            assertEquals(listOf(fixture.candidateSurface), fixture.targetPlatform.releasedSurfaces)
            assertEquals(listOf(fixture.candidateSurfaceTexture), fixture.targetPlatform.releasedSurfaceTextures)
            assertFalse(fixture.targetPlatform.releasedSurfaceTextures.contains(fixture.initialSurfaceTexture))
            assertEquals(
                listOf(fixture.gles.outputTextures.first(), fixture.targetPlatform.candidate.textureName),
                fixture.gles.textureDeletionAttempts,
            )
            assertFalse(fixture.gles.textureDeletionAttempts.contains(fixture.targetPlatform.initial.textureName))
            assertEquals(1, fixture.projectionPlatform.detachSurfaceCount)
            assertEquals(1, fixture.projectionPlatform.releaseAttempts)
            assertEquals(1, fixture.projectionPlatform.unregisterAttempts)
            assertEquals(1, fixture.projectionPlatform.stopCount)
            assertHealthyEglRetirementBlocked(fixture)

            val initialBytes = ByteArray(fixture.initialPlan.rgbaLayout.byteCount) { (it + 1).toByte() }
            val carrier = carrierContaining(initialBytes)
            val readResults = mutableListOf<CaptureReadResult>()
            assertClosedAdmission(fixture.owner.postRead(fixture.initialPlan, opened.sourceIdentity, carrier) { readResults += it })
            assertClosedAdmission(fixture.owner.postApply(fixture.replacementPlan))
            fixture.retire()
            assertTrue(readResults.isEmpty())
            assertCarrierUnchanged(initialBytes, carrier)
            assertInvalidatingFailure(fixture.factPort.applyResults.single(), oldSurfaceReleaseFailure)
            assertEquals(
                listOf(fixture.initialSurface, fixture.candidateSurface),
                fixture.targetPlatform.surfaceReleaseAttempts,
            )
        }
    }

    @Test
    fun failedOldTextureReleaseRetainsOnlyThatTextureAndBlocksHealthyEglRetirement() {
        CaptureOwnerFixture().use { fixture ->
            val source = fixture.open().sourceIdentity
            val target = fixture.targetPlatform
            val failure = IllegalStateException("old consumer release unproved")
            target.initial.textureReleaseFailure = failure
            assertInvalidatingFailure(fixture.applyPlan(fixture.replacementPlan), failure)
            assertEquals(listOf(fixture.initialSurface), target.releasedSurfaces)
            assertEquals(listOf(fixture.initialSurfaceTexture), target.surfaceTextureReleaseAttempts)
            assertInvalidatedRead(fixture, fixture.initialPlan, source)
            fixture.retire()
            assertEquals(listOf(fixture.initialSurface, fixture.candidateSurface), target.releasedSurfaces)
            assertEquals(listOf(fixture.initialSurfaceTexture, fixture.candidateSurfaceTexture), target.surfaceTextureReleaseAttempts)
            assertEquals(listOf(fixture.candidateSurfaceTexture), target.releasedSurfaceTextures)
            assertFalse(target.initial.textureName in fixture.gles.textureDeletionAttempts)
            assertTrue(target.candidate.textureName in fixture.gles.textureDeletionAttempts)
            assertHealthyEglRetirementBlocked(fixture)
        }
    }
}
