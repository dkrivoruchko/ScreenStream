package io.screenstream.capture.internal.capture

import android.hardware.display.VirtualDisplay
import android.view.Surface
import io.mockk.mockk
import io.screenstream.capture.ScreenCaptureProblem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class ProjectionOwnerDisplayTest {
    @Test
    fun resizeSkipsOnlyTheLastSuccessfulConfiguration() {
        val display = mockk<VirtualDisplay>()
        val platform = RecordingProjectionPlatform().apply { creationResult = display }
        val callbacks = RecordingProjectionCallbacks()
        val surface = mockk<Surface>()
        val owner = projectionOwner(mockk(), platform, callbackSink = callbacks)
        assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.registerCallback())
        assertSame(ProjectionOwner.VirtualDisplayCreationResult.Created, owner.createVirtualDisplay(540, 1200, 420))
        assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.attachInitialSurface(surface))

        for ((width, height, density) in listOf(
            DisplayConfiguration(540, 1200, 420),
            DisplayConfiguration(540, 1200, 480),
            DisplayConfiguration(810, 1200, 480),
            DisplayConfiguration(810, 1800, 480),
        )) {
            assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.resizeDisplayIfNeeded(width, height, density))
        }
        val failure = IllegalStateException("resize did not return normally")
        platform.resizeFailure = failure
        val failed = assertIs<ProjectionOwner.ProjectionOperationResult.Failure>(owner.resizeDisplayIfNeeded(600, 1800, 480))
        assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
        assertSame(failure, failed.cause)

        // ProjectionOwner can retry its own tuple. An entered failure still invalidates the composed Capture graph.
        platform.resizeFailure = null
        repeat(2) {
            assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.resizeDisplayIfNeeded(600, 1800, 480))
        }
        platform.registeredCallbacks.single().onCapturedContentResize(1080, 2400)

        assertEquals(listOf(DisplayConfiguration(540, 1200, 420)), platform.creationConfigurations)
        assertEquals(
            listOf(
                DisplayConfiguration(540, 1200, 480),
                DisplayConfiguration(810, 1200, 480),
                DisplayConfiguration(810, 1800, 480),
                DisplayConfiguration(600, 1800, 480),
                DisplayConfiguration(600, 1800, 480),
            ),
            platform.resizeConfigurations,
        )
        assertEquals(listOf(ProjectionResizeCallback(owner.token, 1080, 2400)), callbacks.resizes)
        owner.fenceCallbacks()
        assertNull(owner.stopProjectionAndUnregisterCallback().residue)
        assertNull(owner.retireDisplay(surface).residue)
        assertEquals(listOf(display), platform.releaseAttempts)
    }

    @Test
    fun completedCreationWithoutHandleSuppliesNoDisplayRetirementEvidence() {
        val surface = mockk<Surface>()
        val denied = SecurityException("projection denied")
        val ordinary = IllegalStateException("display creation threw")
        for (failure in listOf(null, denied, ordinary)) {
            val platform = RecordingProjectionPlatform().apply { creationFailure = failure }
            val owner = projectionOwner(mockk(), platform)
            assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.registerCallback())

            val result = owner.createVirtualDisplay(1080, 1920, 420)
            if (failure == null) {
                assertSame(ProjectionOwner.VirtualDisplayCreationResult.ReturnedNull, result)
            } else {
                val failed = assertIs<ProjectionOwner.VirtualDisplayCreationResult.Failed>(result)
                assertSame(
                    if (failure === denied) ScreenCaptureProblem.CaptureUnavailable else ScreenCaptureProblem.InternalFailure,
                    failed.problem,
                )
                assertSame(failure, failed.cause)
            }
            assertFailsWith<IllegalStateException> { owner.createVirtualDisplay(1080, 1920, 420) }
            val retirement = owner.retireDisplay(surface)

            assertEquals(listOf(DisplayConfiguration(1080, 1920, 420)), platform.creationConfigurations)
            assertTrue(platform.surfaceChanges.isEmpty())
            assertTrue(platform.releaseAttempts.isEmpty())
            assertNull(retirement.detachProof)
            assertNull(retirement.releaseProof)
            assertNull(retirement.cleanupFailure)
            assertNull(retirement.residue)
            owner.fenceCallbacks()
            assertNull(owner.stopProjectionAndUnregisterCallback().residue)
        }
    }

    @Test
    fun interruptedCreationPropagatesTheErrorWithoutDisplayProof() {
        val raw = OutOfMemoryError("display creation interrupted")
        val platform = RecordingProjectionPlatform().apply { creationFailure = raw }
        val owner = projectionOwner(mockk(), platform)
        assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.registerCallback())

        val escaped = assertFailsWith<OutOfMemoryError> { owner.createVirtualDisplay(1080, 1920, 420) }
        assertSame(raw, escaped)
        assertTrue(platform.stopAttempts.isEmpty())
        assertTrue(platform.unregisterAttempts.isEmpty())
        assertFailsWith<IllegalStateException> { owner.createVirtualDisplay(1080, 1920, 420) }

        val retirement = owner.retireDisplay(mockk())

        assertEquals(listOf(DisplayConfiguration(1080, 1920, 420)), platform.creationConfigurations)
        assertTrue(platform.surfaceChanges.isEmpty())
        assertTrue(platform.releaseAttempts.isEmpty())
        assertNull(retirement.detachProof)
        assertNull(retirement.releaseProof)
        assertNotNull(retirement.residue)
        assertSame(retirement.cleanupFailure, retirement.residue)
        owner.fenceCallbacks()
        assertNull(owner.stopProjectionAndUnregisterCallback().residue)
    }

    @Test
    fun failedInitialAttachmentNeedsDisplayReleaseAndPreservesDistinctReleaseFailure() {
        for (releaseFailure in listOf(null, IllegalStateException("display release failed"))) {
            val display = mockk<VirtualDisplay>()
            val surface = mockk<Surface>()
            val attachFailure = IllegalStateException("initial attachment failed")
            val platform = RecordingProjectionPlatform().apply {
                creationResult = display
                this.attachFailure = attachFailure
                this.releaseFailure = releaseFailure
            }
            val owner = projectionOwner(mockk(), platform)
            assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.registerCallback())
            assertSame(ProjectionOwner.VirtualDisplayCreationResult.Created, owner.createVirtualDisplay(1080, 1920, 420))

            val failed = assertIs<ProjectionOwner.ProjectionOperationResult.Failure>(owner.attachInitialSurface(surface))

            assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
            assertSame(attachFailure, failed.cause)
            val retirement = owner.retireDisplay(surface)

            if (releaseFailure == null) {
                assertTrue(checkNotNull(retirement.detachProof).matches(surface))
                assertTrue(checkNotNull(retirement.releaseProof).matches(owner.token))
                assertNull(retirement.cleanupFailure)
                assertNull(retirement.residue)
            } else {
                assertNull(retirement.detachProof)
                assertNull(retirement.releaseProof)
                assertSame(releaseFailure, retirement.cleanupFailure)
                assertSame(releaseFailure, retirement.residue)
            }
            assertEquals(listOf<Pair<VirtualDisplay, Surface?>>(display to surface), platform.surfaceChanges)
            assertEquals(listOf(display), platform.releaseAttempts)
            owner.fenceCallbacks()
            assertNull(owner.stopProjectionAndUnregisterCallback().residue)
        }
    }

    @Test
    fun interruptedAttachmentRequiresDisplayReleaseBeforeDetachIsProved() {
        for (releaseFailure in listOf(null, IllegalStateException("Display release failed"))) {
            val display = mockk<VirtualDisplay>()
            val surface = mockk<Surface>()
            val attachFailure = OutOfMemoryError("Initial attachment was interrupted")
            val platform = RecordingProjectionPlatform().apply {
                creationResult = display
                this.attachFailure = attachFailure
                this.releaseFailure = releaseFailure
            }
            val owner = projectionOwner(mockk(), platform)
            assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.registerCallback())
            assertSame(ProjectionOwner.VirtualDisplayCreationResult.Created, owner.createVirtualDisplay(1080, 1920, 420))

            val escaped = assertFailsWith<OutOfMemoryError> { owner.attachInitialSurface(surface) }
            assertSame(attachFailure, escaped)
            val initialRequest = listOf<Pair<VirtualDisplay, Surface?>>(display to surface)
            assertEquals(initialRequest, platform.surfaceChanges)
            assertTrue(platform.releaseAttempts.isEmpty())

            val retirement = owner.retireDisplay(surface)
            assertEquals(initialRequest, platform.surfaceChanges)
            assertEquals(listOf(display), platform.releaseAttempts)
            assertIs<CapturePhysicalException>(retirement.cleanupFailure)
            if (releaseFailure == null) {
                assertTrue(assertNotNull(retirement.detachProof).matches(surface))
                assertTrue(assertNotNull(retirement.releaseProof).matches(owner.token))
                assertNull(retirement.residue)
            } else {
                assertNull(retirement.detachProof)
                assertNull(retirement.releaseProof)
                assertSame(releaseFailure, retirement.residue)
            }
            owner.fenceCallbacks()
            assertNull(owner.stopProjectionAndUnregisterCallback().residue)
        }
    }

    @Test
    fun sameSurfaceReplacementIsRejectedAndDifferentSurfaceStillWorks() {
        val display = mockk<VirtualDisplay>()
        val initial = mockk<Surface>()
        val replacement = mockk<Surface>()
        val platform = RecordingProjectionPlatform().apply { creationResult = display }
        val owner = projectionOwner(mockk(), platform)
        assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.registerCallback())
        assertSame(ProjectionOwner.VirtualDisplayCreationResult.Created, owner.createVirtualDisplay(1080, 1920, 420))
        assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.attachInitialSurface(initial))

        for (rejected in listOf(owner.replaceSurface(initial, initial), owner.replaceSurface(mockk(), replacement))) {
            assertNotNull(rejected.failure)
            assertNull(rejected.proof)
        }
        assertEquals(listOf<Pair<VirtualDisplay, Surface?>>(display to initial), platform.surfaceChanges)

        val accepted = owner.replaceSurface(initial, replacement)
        assertNull(accepted.failure)
        val proof = assertNotNull(accepted.proof)
        assertTrue(proof.matchesOldSurface(initial))
        assertTrue(proof.matchesNewSurface(replacement))
        assertFalse(proof.matchesNewSurface(initial))
        assertFalse(proof.matchesOldSurface(replacement))
        assertEquals(listOf<Pair<VirtualDisplay, Surface?>>(display to initial, display to replacement), platform.surfaceChanges)
        owner.fenceCallbacks()
        assertNull(owner.stopProjectionAndUnregisterCallback().residue)
        assertNull(owner.retireDisplay(replacement).residue)
    }

    @Test
    fun displayDetachAndReleaseProvideIndependentProofs() {
        for (releaseReturns in listOf(true, false)) {
            val display = mockk<VirtualDisplay>()
            val surface = mockk<Surface>()
            val unrelatedSurface = mockk<Surface>()
            val failure = IllegalStateException(if (releaseReturns) "detach failed" else "release failed")
            val platform = RecordingProjectionPlatform().apply {
                creationResult = display
                if (releaseReturns) detachFailure = failure else releaseFailure = failure
            }
            val owner = projectionOwner(mockk(), platform)
            assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.registerCallback())
            assertSame(
                ProjectionOwner.VirtualDisplayCreationResult.Created,
                owner.createVirtualDisplay(1080, 1920, 420),
            )
            assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.attachInitialSurface(surface))

            val retired = owner.retireDisplay(surface)
            val proof = checkNotNull(retired.detachProof)
            assertTrue(proof.matches(surface))
            assertFalse(proof.matches(unrelatedSurface))
            assertSame(failure, retired.cleanupFailure)
            if (releaseReturns) {
                assertTrue(assertNotNull(retired.releaseProof).matches(owner.token))
                assertNull(retired.residue)
            } else {
                assertNull(retired.releaseProof)
                assertSame(failure, retired.residue)
            }

            val repeated = owner.retireDisplay(surface)
            assertTrue(checkNotNull(repeated.detachProof).matches(surface))
            if (releaseReturns) {
                assertTrue(assertNotNull(repeated.releaseProof).matches(owner.token))
            } else {
                assertNull(repeated.releaseProof)
                assertSame(failure, repeated.residue)
            }
            assertEquals(listOf(display to surface, display to null), platform.surfaceChanges)
            assertEquals(listOf(display), platform.releaseAttempts)
            owner.fenceCallbacks()
            assertNull(owner.stopProjectionAndUnregisterCallback().residue)
        }
    }

    @Test
    fun failedDetachAndReleaseKeepTheFirstFailureAndTheUnreleasedDisplaySeparate() {
        val surface = mockk<Surface>()
        val display = mockk<VirtualDisplay>()
        val detach = IllegalStateException("detach failed")
        val release = IllegalArgumentException("display release failed")
        val platform = RecordingProjectionPlatform().apply {
            creationResult = display
            detachFailure = detach
            releaseFailure = release
        }
        val owner = projectionOwner(mockk(), platform)
        assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.registerCallback())
        assertSame(ProjectionOwner.VirtualDisplayCreationResult.Created, owner.createVirtualDisplay(1080, 1920, 420))
        assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.attachInitialSurface(surface))
        repeat(2) {
            val result = owner.retireDisplay(surface)
            assertNull(result.detachProof)
            assertNull(result.releaseProof)
            assertSame(detach, result.cleanupFailure)
            assertSame(release, result.residue)
        }
        assertEquals(listOf(display to surface, display to null), platform.surfaceChanges)
        assertEquals(listOf(display), platform.releaseAttempts)
        owner.fenceCallbacks()
        assertNull(owner.stopProjectionAndUnregisterCallback().residue)
    }
}
