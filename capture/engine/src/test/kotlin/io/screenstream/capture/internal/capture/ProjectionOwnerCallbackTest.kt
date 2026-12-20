package io.screenstream.capture.internal.capture

import android.media.projection.MediaProjection
import io.mockk.mockk
import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureProblem
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class ProjectionOwnerCallbackTest {
    @Test
    fun callbackForwardsTheOwnerTokenAndIgnoresEventsAfterFencing() {
        val platform = RecordingProjectionPlatform()
        val callbackSink = RecordingProjectionCallbacks()
        val callbackBoundary = ProjectionCallbackFailures()
        val owner = projectionOwner(mockk(), platform, callbackSink, callbackBoundary)
        assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.registerCallback())
        val callback = platform.registeredCallbacks.single()

        callback.onCapturedContentResize(1080, 2400)
        callback.onCapturedContentVisibilityChanged(true)
        val failure = IllegalStateException("resize sink failed")
        callbackSink.resizeFailure = failure
        callback.onCapturedContentResize(480, 640)
        val (identity, reported) = callbackBoundary.failures.single()
        assertSame(owner.token, assertIs<CaptureCallbackIdentity.Projection>(identity).projectionToken)
        assertSame(failure, reported)

        callback.onStop()
        owner.fenceCallbacks()
        callback.onCapturedContentResize(640, 480)
        callback.onCapturedContentVisibilityChanged(false)
        callback.onStop()

        assertEquals(listOf(ProjectionResizeCallback(owner.token, 1080, 2400)), callbackSink.resizes)
        assertEquals(listOf(owner.token to true), callbackSink.visibilityChanges)
        assertSame(owner.token, callbackSink.stopped.single())
        assertEquals(1, callbackBoundary.failures.size)
        assertNull(owner.stopProjectionAndUnregisterCallback().residue)
        assertSame(callback, platform.unregisterAttempts.single().second)
    }

    @Test
    fun ambiguousRegistrationStillUnregistersExactCallbackAfterStopCompletes() = runTest {
        val projection = mockk<MediaProjection>()
        val stopCompletion = ProjectionStopCompletion()
        val registrationFailure = IllegalStateException("callback registered before registration threw")
        val unregisterFailure = IllegalStateException("unregister failed")
        val platform = RecordingProjectionPlatform().apply {
            this.registrationFailure = registrationFailure
            this.unregisterFailure = unregisterFailure
            onUnregister = {
                assertEquals(listOf(projection), stopAttempts)
                assertTrue(stopCompletion.isCompleted, "Projection stop must complete before unregister enters")
            }
        }
        val owner = projectionOwner(projection, platform, stopCompletion = stopCompletion)

        val failed = assertIs<ProjectionOwner.ProjectionOperationResult.Failure>(owner.registerCallback())
        assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
        assertSame(registrationFailure, failed.cause)
        assertFalse(stopCompletion.isCompleted)
        owner.fenceCallbacks()
        val first = owner.stopProjectionAndUnregisterCallback()
        stopCompletion.await()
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

    @Test
    fun sharedProjectionStopResultKeepsTheFirstCompletion() = runTest {
        for (rejectionFirst in listOf(true, false)) {
            val projection = mockk<MediaProjection>()
            val rejection = IllegalStateException("Retire post rejected")
            val completion = ProjectionStopCompletion()
            val platform = RecordingProjectionPlatform()
            val owner = projectionOwner(projection, platform, stopCompletion = completion)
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

    @Test
    fun stopExceptionFailsTheSharedResultAndStillUnregistersOnce() = runTest {
        val projection = mockk<MediaProjection>()
        val stopFailure = IllegalStateException("Projection stop failed")
        val completion = ProjectionStopCompletion()
        val platform = RecordingProjectionPlatform().apply { this.stopFailure = stopFailure }
        val owner = projectionOwner(projection, platform, stopCompletion = completion)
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

    @Test
    fun stopFailureKeepsPriorityWhileFailedCallbackRemovalRetainsTheRegistration() = runTest {
        val projection = mockk<MediaProjection>()
        val completion = ProjectionStopCompletion()
        val stop = IllegalStateException("stop failed")
        val unregister = IllegalArgumentException("callback removal failed")
        val platform = RecordingProjectionPlatform().apply {
            stopFailure = stop
            unregisterFailure = unregister
        }
        val owner = projectionOwner(projection, platform, stopCompletion = completion)
        assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.registerCallback())
        owner.fenceCallbacks()
        repeat(2) {
            val result = owner.stopProjectionAndUnregisterCallback()
            assertSame(stop, result.cleanupFailure)
            assertSame(unregister, result.residue)
            val failure = assertFailsWith<ScreenCaptureException> { completion.await() }
            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            assertSame(stop, failure.cause)
        }
        assertSame(projection, platform.stopAttempts.single())
        assertEquals(projection to platform.registeredCallbacks.single(), platform.unregisterAttempts.single())
    }

    @Test
    fun interruptedStopLeavesCompletionPendingAndAllowsUnregisterWithoutRetry() {
        val projection = mockk<MediaProjection>()
        val stopFailure = OutOfMemoryError("Projection stop was interrupted")
        val completion = ProjectionStopCompletion()
        val platform = RecordingProjectionPlatform().apply { this.stopFailure = stopFailure }
        val owner = projectionOwner(projection, platform, stopCompletion = completion)
        assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.registerCallback())
        owner.fenceCallbacks()

        val escaped = assertFailsWith<OutOfMemoryError> { owner.stopProjectionAndUnregisterCallback() }
        assertSame(stopFailure, escaped)
        assertTrue(platform.unregisterAttempts.isEmpty())
        assertFalse(completion.isCompleted)

        val retirement = owner.stopProjectionAndUnregisterCallback()
        assertIs<CapturePhysicalException>(retirement.cleanupFailure)
        assertIs<CapturePhysicalException>(retirement.residue)
        assertEquals(listOf(projection), platform.stopAttempts)
        assertEquals(listOf(projection to platform.registeredCallbacks.single()), platform.unregisterAttempts)
        assertFalse(completion.isCompleted)
    }
}
