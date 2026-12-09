package io.screenstream.capture.internal.capture

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Surface
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.mockk.verifyOrder
import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureProblem
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
@LooperMode(LooperMode.Mode.PAUSED)
internal class ProjectionOwnerLifecycleTest {
    // Verification: CAP-01
    @Test
    fun adapterRegistersExactCallbackThenCreatesDisplayBeforeAttachingSurface() {
        val projection = mockk<MediaProjection>()
        val surface = mockk<Surface>()
        val display = mockk<VirtualDisplay>()
        val callbackHandler = Handler(Looper.getMainLooper())
        val callback = slot<MediaProjection.Callback>()
        every { projection.registerCallback(capture(callback), refEq(callbackHandler)) } just Runs
        every {
            projection.createVirtualDisplay(
                any(), 1080, 1920, 420, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, null, null, null,
            )
        } returns display
        every { display.surface = refEq(surface) } just Runs
        every { display.resize(720, 1280, 320) } just Runs
        every { display.surface = null } just Runs
        every { display.release() } just Runs
        every { projection.stop() } just Runs
        every { projection.unregisterCallback(any()) } just Runs
        val owner = ProjectionOwner(
            projection = projection,
            projectionCallbackHandler = callbackHandler,
            callbackSink = RecordingCallbackSink(),
            callbackBoundary = RecordingCallbackBoundary(),
            stopCompletion = ProjectionStopCompletion(),
        )

        assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.registerCallback())
        assertSame(ProjectionOwner.VirtualDisplayCreationResult.Created, owner.createVirtualDisplay(1080, 1920, 420))
        assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.attachInitialSurface(surface))
        assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.configureDisplayIfChanged(720, 1280, 320))
        assertFailsWith<IllegalStateException> { owner.createVirtualDisplay(1080, 1920, 420) }
        owner.fenceCallbacks()
        val projectionRetirement = owner.stopProjectionAndUnregisterCallback()
        val displayRetirement = owner.retireDisplay(surface)

        assertNull(projectionRetirement.cleanupFailure)
        assertNull(projectionRetirement.residue)
        assertTrue(checkNotNull(displayRetirement.detachProof).matches(surface))
        assertTrue(checkNotNull(displayRetirement.releaseProof).matches(owner.token))
        assertNull(displayRetirement.cleanupFailure)
        assertNull(displayRetirement.residue)
        verifyOrder {
            projection.registerCallback(refEq(callback.captured), refEq(callbackHandler))
            projection.createVirtualDisplay(
                any(), 1080, 1920, 420, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, null, null, null,
            )
            display.surface = refEq(surface)
            display.resize(720, 1280, 320)
        }
        verify(exactly = 1) {
            projection.createVirtualDisplay(any(), any(), any(), any(), any(), any(), any(), any())
            projection.stop()
            projection.unregisterCallback(refEq(callback.captured))
            display.surface = refEq(surface)
            display.resize(720, 1280, 320)
            display.surface = null
            display.release()
        }
    }

    // Verification: CAP-01
    @Test
    fun onlySuccessfulDisplayConfigurationIsDeduplicated() {
        val display = mockk<VirtualDisplay>()
        val platform = RecordingProjectionPlatform().apply { creationResult = display }
        val callbacks = RecordingCallbackSink()
        val surface = mockk<Surface>()
        val owner = owner(mockk(), platform, callbackSink = callbacks)
        assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.registerCallback())
        assertSame(ProjectionOwner.VirtualDisplayCreationResult.Created, owner.createVirtualDisplay(540, 1200, 420))
        assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.attachInitialSurface(surface))

        for ((width, height, density) in listOf(
            Triple(540, 1200, 420),
            Triple(540, 1200, 480),
            Triple(810, 1200, 480),
            Triple(810, 1800, 480),
        )) {
            assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.configureDisplayIfChanged(width, height, density))
        }
        val failure = IllegalStateException("resize did not return normally")
        platform.resizeFailure = failure
        val failed = owner.configureDisplayIfChanged(600, 1800, 480) as ProjectionOwner.ProjectionOperationResult.Failure
        assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
        assertSame(failure, failed.cause)

        // ProjectionOwner can retry its own tuple. An entered failure still invalidates the composed Capture graph.
        platform.resizeFailure = null
        repeat(2) {
            assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.configureDisplayIfChanged(600, 1800, 480))
        }
        platform.registeredCallbacks.single().onCapturedContentResize(1080, 2400)

        assertEquals(listOf(Triple(540, 1200, 420)), platform.creationConfigurations)
        assertEquals(
            listOf(
                Triple(540, 1200, 480),
                Triple(810, 1200, 480),
                Triple(810, 1800, 480),
                Triple(600, 1800, 480),
                Triple(600, 1800, 480),
            ),
            platform.resizeConfigurations,
        )
        assertEquals(listOf(Triple(owner.token, 1080, 2400)), callbacks.resizes)
        owner.fenceCallbacks()
        assertNull(owner.stopProjectionAndUnregisterCallback().residue)
        assertNull(owner.retireDisplay(surface).residue)
        assertEquals(listOf(display), platform.releaseAttempts)
    }

    // Verification: CAP-01
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun ambiguousRegistrationStillUnregistersExactCallbackAfterStopCompletes() = runTest {
        val projection = mockk<MediaProjection>()
        val stopCompletion = ProjectionStopCompletion()
        val stopped = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) { stopCompletion.await() }
        val registrationFailure = IllegalStateException("callback registered before registration threw")
        val unregisterFailure = IllegalStateException("unregister failed")
        val platform = RecordingProjectionPlatform().apply {
            this.registrationFailure = registrationFailure
            this.unregisterFailure = unregisterFailure
            onUnregister = {
                assertEquals(listOf(projection), stopAttempts)
                assertTrue(stopped.isCompleted, "Projection stop must complete before unregister enters")
            }
        }
        val owner = owner(projection, platform, stopCompletion = stopCompletion)

        val failed = owner.registerCallback() as ProjectionOwner.ProjectionOperationResult.Failure
        assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
        assertSame(registrationFailure, failed.cause)
        assertFalse(stopped.isCompleted)
        owner.fenceCallbacks()
        val first = owner.stopProjectionAndUnregisterCallback()
        stopped.await()
        val repeated = owner.stopProjectionAndUnregisterCallback()

        assertSame(unregisterFailure, first.cleanupFailure)
        assertSame(unregisterFailure, first.residue)
        assertSame(unregisterFailure, repeated.cleanupFailure)
        assertSame(unregisterFailure, repeated.residue)
        assertEquals(listOf(projection), platform.stopAttempts)
        val (unregisteredProjection, unregisteredCallback) = platform.unregisterAttempts.single()
        assertSame(projection, unregisteredProjection)
        assertSame(platform.registeredCallbacks.single(), unregisteredCallback)
    }

    // Verification: CAP-01
    @Test
    fun sharedProjectionStopResultKeepsTheFirstCompletion() = runTest {
        for (rejectionFirst in listOf(true, false)) {
            val projection = mockk<MediaProjection>()
            val rejection = IllegalStateException("Retire post rejected")
            val completion = ProjectionStopCompletion()
            val platform = RecordingProjectionPlatform()
            val owner = owner(projection, platform, stopCompletion = completion)
            assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.registerCallback())
            owner.fenceCallbacks()

            if (rejectionFirst) completion.completeExceptionally(rejection)
            val retirement = owner.stopProjectionAndUnregisterCallback()
            assertTrue(completion.isCompleted)
            if (!rejectionFirst) completion.completeExceptionally(rejection)

            if (rejectionFirst) {
                val failure = assertFailsWith<ScreenCaptureException> { completion.await() }
                assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
                assertSame(rejection, failure.cause)
            } else {
                completion.await()
            }
            assertNull(retirement.cleanupFailure)
            assertNull(retirement.residue)
            assertEquals(listOf(projection), platform.stopAttempts)
            assertEquals(listOf(projection to platform.registeredCallbacks.single()), platform.unregisterAttempts)
        }
    }

    // Verification: CAP-01
    @Test
    fun stopExceptionFailsTheSharedResultAndStillUnregistersOnce() = runTest {
        val projection = mockk<MediaProjection>()
        val stopFailure = IllegalStateException("Projection stop failed")
        val completion = ProjectionStopCompletion()
        val platform = RecordingProjectionPlatform().apply { this.stopFailure = stopFailure }
        val owner = owner(projection, platform, stopCompletion = completion)
        assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.registerCallback())
        owner.fenceCallbacks()

        val retirement = owner.stopProjectionAndUnregisterCallback()
        assertSame(stopFailure, retirement.cleanupFailure)
        assertSame(stopFailure, retirement.residue)
        assertTrue(completion.isCompleted)
        val failedStop = assertFailsWith<ScreenCaptureException> { completion.await() }
        assertSame(ScreenCaptureProblem.InternalFailure, failedStop.problem)
        assertSame(stopFailure, failedStop.cause)

        val repeatedRetirement = owner.stopProjectionAndUnregisterCallback()
        assertSame(stopFailure, repeatedRetirement.cleanupFailure)
        assertSame(stopFailure, repeatedRetirement.residue)
        assertEquals(listOf(projection), platform.stopAttempts)
        assertEquals(listOf(projection to platform.registeredCallbacks.single()), platform.unregisterAttempts)
    }

    // Verification: CAP-01
    @Test
    fun rawStopFailureEscapesAndRepeatCanUnregisterWithoutRetryingStop() {
        val projection = mockk<MediaProjection>()
        val stopFailure = OutOfMemoryError("Projection stop was interrupted")
        val completion = ProjectionStopCompletion()
        val platform = RecordingProjectionPlatform().apply { this.stopFailure = stopFailure }
        val owner = owner(projection, platform, stopCompletion = completion)
        assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.registerCallback())
        owner.fenceCallbacks()

        val escaped = assertFailsWith<OutOfMemoryError> { owner.stopProjectionAndUnregisterCallback() }
        assertSame(stopFailure, escaped)
        assertTrue(platform.unregisterAttempts.isEmpty())
        assertFalse(completion.isCompleted)

        val retirement = owner.stopProjectionAndUnregisterCallback()
        assertNotNull(retirement.cleanupFailure)
        assertEquals(listOf(projection), platform.stopAttempts)
        assertEquals(listOf(projection to platform.registeredCallbacks.single()), platform.unregisterAttempts)
        assertFalse(completion.isCompleted)
    }

    // Verification: CAP-01
    @Test
    fun completedCreationWithoutHandleSuppliesNoDisplayRetirementEvidence() {
        val surface = mockk<Surface>()
        val denied = SecurityException("projection denied")
        val ordinary = IllegalStateException("display creation threw")
        for (failure in listOf(null, denied, ordinary)) {
            val platform = RecordingProjectionPlatform().apply { creationFailure = failure }
            val owner = owner(mockk(), platform)
            assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.registerCallback())

            val result = owner.createVirtualDisplay(1080, 1920, 420)
            if (failure == null) {
                assertSame(ProjectionOwner.VirtualDisplayCreationResult.ReturnedNull, result)
            } else {
                val failed = result as ProjectionOwner.VirtualDisplayCreationResult.Failed
                assertSame(
                    if (failure === denied) ScreenCaptureProblem.CaptureUnavailable else ScreenCaptureProblem.InternalFailure,
                    failed.problem,
                )
                assertSame(failure, failed.cause)
            }
            assertFailsWith<IllegalStateException> { owner.createVirtualDisplay(1080, 1920, 420) }
            val retirement = owner.retireDisplay(surface)

            assertEquals(listOf(Triple(1080, 1920, 420)), platform.creationConfigurations)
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

    // Verification: CAP-01
    @Test
    fun interruptedCreationPropagatesRawFailureAndLeavesDisplayOwnershipUnproved() {
        val raw = OutOfMemoryError("display creation interrupted")
        val platform = RecordingProjectionPlatform().apply { creationFailure = raw }
        val owner = owner(mockk(), platform)
        assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.registerCallback())

        val escaped = assertFailsWith<OutOfMemoryError> { owner.createVirtualDisplay(1080, 1920, 420) }
        assertSame(raw, escaped)
        assertTrue(platform.stopAttempts.isEmpty())
        assertTrue(platform.unregisterAttempts.isEmpty())
        assertFailsWith<IllegalStateException> { owner.createVirtualDisplay(1080, 1920, 420) }

        val retirement = owner.retireDisplay(mockk())

        assertEquals(listOf(Triple(1080, 1920, 420)), platform.creationConfigurations)
        assertTrue(platform.surfaceChanges.isEmpty())
        assertTrue(platform.releaseAttempts.isEmpty())
        assertNull(retirement.detachProof)
        assertNull(retirement.releaseProof)
        assertNotNull(retirement.residue)
        assertSame(retirement.cleanupFailure, retirement.residue)
        owner.fenceCallbacks()
        assertNull(owner.stopProjectionAndUnregisterCallback().residue)
    }

    // Verification: CAP-01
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
            val owner = owner(mockk(), platform)
            assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.registerCallback())
            assertSame(ProjectionOwner.VirtualDisplayCreationResult.Created, owner.createVirtualDisplay(1080, 1920, 420))

            val failed = owner.attachInitialSurface(surface) as ProjectionOwner.ProjectionOperationResult.Failure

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

    // Verification: CAP-01
    @Test
    fun rawInitialAttachmentFailureEscapesAndRequiresReturnedDisplayRelease() {
        for (releaseFailure in listOf(null, IllegalStateException("Display release failed"))) {
            val display = mockk<VirtualDisplay>()
            val surface = mockk<Surface>()
            val attachFailure = OutOfMemoryError("Initial attachment was interrupted")
            val platform = RecordingProjectionPlatform().apply {
                creationResult = display
                this.attachFailure = attachFailure
                this.releaseFailure = releaseFailure
            }
            val owner = owner(mockk(), platform)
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

    // Verification: TGT-02
    @Test
    fun sameSurfaceReplacementIsRejectedAndDifferentSurfaceStillWorks() {
        val display = mockk<VirtualDisplay>()
        val initial = mockk<Surface>()
        val replacement = mockk<Surface>()
        val platform = RecordingProjectionPlatform().apply { creationResult = display }
        val owner = owner(mockk(), platform)
        assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.registerCallback())
        assertSame(ProjectionOwner.VirtualDisplayCreationResult.Created, owner.createVirtualDisplay(1080, 1920, 420))
        assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.attachInitialSurface(initial))

        val rejected = owner.replaceSurface(initial, initial)
        assertNotNull(rejected.failure)
        assertNull(rejected.proof)
        assertEquals(listOf<Pair<VirtualDisplay, Surface?>>(display to initial), platform.surfaceChanges)

        // SessionCaptureOwnerTargetReplacementTest.fullReplacementSelectsTheNewSurfaceBeforeDisplayResize
        // checks that a normal replacement receipt lets the old Target retire while the display stays live.
        val accepted = owner.replaceSurface(initial, replacement)
        assertNull(accepted.failure)
        val proof = assertNotNull(accepted.proof)
        assertTrue(proof.namesOld(initial))
        assertTrue(proof.namesNew(replacement))
        assertEquals(listOf<Pair<VirtualDisplay, Surface?>>(display to initial, display to replacement), platform.surfaceChanges)
        owner.fenceCallbacks()
        assertNull(owner.stopProjectionAndUnregisterCallback().residue)
        assertNull(owner.retireDisplay(replacement).residue)
    }

    // Verification: CAP-01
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
            val owner = owner(mockk(), platform)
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
                assertNotNull(retired.releaseProof)
                assertNull(retired.residue)
            } else {
                assertNull(retired.releaseProof)
                assertSame(failure, retired.residue)
            }

            val repeated = owner.retireDisplay(surface)
            assertTrue(checkNotNull(repeated.detachProof).matches(surface))
            if (releaseReturns) {
                assertNotNull(repeated.releaseProof)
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

    // Verification: CAP-01
    // Verification: CAP-06
    @Test
    fun registeredCallbackReportsExactFactsAndFailureUntilFenced() {
        val platform = RecordingProjectionPlatform()
        val callbackSink = RecordingCallbackSink()
        val callbackBoundary = RecordingCallbackBoundary()
        val owner = owner(mockk(), platform, callbackSink, callbackBoundary)
        assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.registerCallback())
        val callback = platform.registeredCallbacks.single()

        callback.onCapturedContentResize(1080, 2400)
        callback.onCapturedContentVisibilityChanged(true)
        val failure = IllegalStateException("resize sink failed")
        callbackSink.resizeFailure = failure
        callback.onCapturedContentResize(480, 640)
        val (identity, reported) = callbackBoundary.failures.single()
        assertSame(owner.token, (identity as CaptureCallbackIdentity.Projection).projectionToken)
        assertSame(failure, reported)

        callback.onStop()
        owner.fenceCallbacks()
        callback.onCapturedContentResize(640, 480)
        callback.onCapturedContentVisibilityChanged(false)
        callback.onStop()

        assertEquals(listOf(Triple(owner.token, 1080, 2400)), callbackSink.resizes)
        assertEquals(listOf(owner.token to true), callbackSink.visibilityChanges)
        assertSame(owner.token, callbackSink.stopped.single())
        assertEquals(1, callbackBoundary.failures.size)
        assertNull(owner.stopProjectionAndUnregisterCallback().residue)
        assertSame(callback, platform.unregisterAttempts.single().second)
    }

    private fun owner(
        projection: MediaProjection,
        platform: ProjectionPlatform,
        callbackSink: RecordingCallbackSink = RecordingCallbackSink(),
        callbackBoundary: RecordingCallbackBoundary = RecordingCallbackBoundary(),
        stopCompletion: ProjectionStopCompletion = ProjectionStopCompletion(),
    ): ProjectionOwner = ProjectionOwner(
        projection = projection,
        projectionCallbackHandler = Handler(Looper.getMainLooper()),
        callbackSink = callbackSink,
        callbackBoundary = callbackBoundary,
        platform = platform,
        stopCompletion = stopCompletion,
    )

    private class RecordingCallbackSink : ProjectionOwner.CallbackSink {
        val stopped = mutableListOf<ProjectionOwner.Token>()
        val resizes = mutableListOf<Triple<ProjectionOwner.Token, Int, Int>>()
        val visibilityChanges = mutableListOf<Pair<ProjectionOwner.Token, Boolean>>()
        var resizeFailure: Exception? = null

        override fun onProjectionStopped(token: ProjectionOwner.Token) {
            stopped += token
        }

        override fun onCapturedContentResize(token: ProjectionOwner.Token, widthPx: Int, heightPx: Int) {
            resizeFailure?.let { throw it }
            resizes += Triple(token, widthPx, heightPx)
        }

        override fun onCapturedContentVisibilityChanged(token: ProjectionOwner.Token, isVisible: Boolean) {
            visibilityChanges += token to isVisible
        }
    }

    private class RecordingCallbackBoundary : CaptureCallbackBoundary {
        val failures = mutableListOf<Pair<CaptureCallbackIdentity, Exception>>()

        override fun onCallbackException(identity: CaptureCallbackIdentity, failure: Exception) {
            failures += identity to failure
        }
    }

    private class RecordingProjectionPlatform : ProjectionPlatform {
        val registeredCallbacks = mutableListOf<MediaProjection.Callback>()
        val creationConfigurations = mutableListOf<Triple<Int, Int, Int>>()
        val resizeConfigurations = mutableListOf<Triple<Int, Int, Int>>()
        val surfaceChanges = mutableListOf<Pair<VirtualDisplay, Surface?>>()
        val releaseAttempts = mutableListOf<VirtualDisplay>()
        val stopAttempts = mutableListOf<MediaProjection>()
        val unregisterAttempts = mutableListOf<Pair<MediaProjection, MediaProjection.Callback>>()
        var creationResult: VirtualDisplay? = null
        var creationFailure: Throwable? = null
        var registrationFailure: Exception? = null
        var resizeFailure: Exception? = null
        var attachFailure: Throwable? = null
        var detachFailure: Exception? = null
        var releaseFailure: Exception? = null
        var unregisterFailure: Exception? = null
        var stopFailure: Throwable? = null
        var onUnregister: (() -> Unit)? = null

        override fun registerCallback(projection: MediaProjection, callback: MediaProjection.Callback, handler: Handler) {
            registeredCallbacks += callback
            registrationFailure?.let { throw it }
        }

        override fun createVirtualDisplay(
            projection: MediaProjection,
            widthPx: Int,
            heightPx: Int,
            densityDpi: Int,
        ): VirtualDisplay? {
            creationConfigurations += Triple(widthPx, heightPx, densityDpi)
            creationFailure?.let { throw it }
            return creationResult
        }

        override fun resize(display: VirtualDisplay, widthPx: Int, heightPx: Int, densityDpi: Int) {
            assertSame(creationResult, display)
            resizeConfigurations += Triple(widthPx, heightPx, densityDpi)
            resizeFailure?.let { throw it }
        }

        override fun setSurface(display: VirtualDisplay, surface: Surface?) {
            surfaceChanges += display to surface
            val failure = if (surface == null) detachFailure else attachFailure
            failure?.let { throw it }
        }

        override fun release(display: VirtualDisplay) {
            releaseAttempts += display
            releaseFailure?.let { throw it }
        }

        override fun unregisterCallback(projection: MediaProjection, callback: MediaProjection.Callback) {
            unregisterAttempts += projection to callback
            onUnregister?.invoke()
            unregisterFailure?.let { throw it }
        }

        override fun stop(projection: MediaProjection) {
            stopAttempts += projection
            stopFailure?.let { throw it }
        }
    }
}
