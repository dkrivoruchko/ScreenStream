package io.screenstream.capture.internal.capture

import android.opengl.EGL14
import android.os.Build
import io.screenstream.capture.ScreenCaptureProblem
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.TIRAMISU])
@LooperMode(LooperMode.Mode.PAUSED)
internal class CaptureOwnerRetirementTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    fun displayReleaseFailureStillPermitsStopOnBothSidesOfTheApi34Boundary() = runTest {
        val displayEvents = listOf(RetirementEvent.DisplayDetached, RetirementEvent.DisplayReleaseAttempted)
        val projectionEvents = listOf(RetirementEvent.ProjectionStopped, RetirementEvent.Unregistered)
        val observedEvents = (displayEvents + projectionEvents).toSet()

        for (sdk in listOf(Build.VERSION_CODES.TIRAMISU, Build.VERSION_CODES.UPSIDE_DOWN_CAKE)) {
            val fixture = CaptureOwnerFixture(platformSdkInt = sdk)
            fixture.projectionPlatform.releaseFailure = IllegalStateException("display release failed")
            try {
                fixture.open()
            } finally {
                fixture.retire()
            }

            val expected = if (sdk == Build.VERSION_CODES.TIRAMISU) {
                displayEvents + projectionEvents
            } else {
                projectionEvents + displayEvents
            }
            assertEquals(expected, fixture.retirementEvents.filter { it in observedEvents }, "modeled device API $sdk")
            fixture.projectionStopCompletion.await()
            fixture.assertProjectionRetiredOnce()
            assertEquals(listOf(fixture.initialSurface), fixture.projectionPlatform.explicitlyDetachedSurfaces)
            assertFalse(RetirementEvent.DisplayReleased in fixture.retirementEvents)
            fixture.assertTargetRetiredAfterListenerFence()
            fixture.assertEglRetired()
            fixture.assertQuitRequestedOnce()
        }
    }

    @Test
    fun retireRejectionDuringOpenKeepsTheFirstStopResultAndAllowsQuit() = runTest {
        CaptureOwnerFixture().use { fixture ->
            val postFailure = IllegalStateException("Retire post rejected during Open setup")
            fixture.targetPlatform.initial.onListenerInstalled = {
                fixture.nextPost = { _, _ -> throw postFailure }
                fixture.owner.requestRetirement()
            }
            fixture.factPort.onOpenResult = { fixture.assertQuitNotRequested() }

            fixture.owner.adoptProjection(fixture.projection)
            // Reaching cutoff also proves requestRetirement returned normally to setup.
            assertSame(CaptureOpenResult.CutoffInert, fixture.postAndEnterOpen())
            fixture.assertProjectionRetiredOnce()
            assertRejectedStop(fixture, postFailure)
            fixture.assertQuitRequestedOnce()
        }
    }

    @Test
    fun inlineCleanupDefersQuitUntilRetirementIsRequestedAndOpenResultDelivered() = runTest {
        for (requestDuringResult in listOf(true, false)) {
            val fixture = CaptureOwnerFixture()
            val denial = SecurityException("Display creation denied")
            fixture.projectionPlatform.createDisplay = { throw denial }
            fixture.factPort.onOpenResult = {
                fixture.assertProjectionRetiredOnce()
                fixture.assertTargetRetiredAfterListenerFence()
                assertTrue(fixture.projectionStopCompletion.isCompleted)
                if (requestDuringResult) fixture.owner.requestRetirement()
                fixture.assertQuitNotRequested()
            }

            fixture.owner.adoptProjection(fixture.projection)
            try {
                val result = assertIs<CaptureOpenResult.Failed>(fixture.postAndEnterOpen())
                assertSame(ScreenCaptureProblem.CaptureUnavailable, result.problem)
                assertSame(denial, result.cause)
                assertNull(result.retirementFailure)
                fixture.projectionStopCompletion.await()
                if (!requestDuringResult) {
                    fixture.assertQuitNotRequested()
                    fixture.retire()
                }
                fixture.assertTargetRetiredAfterListenerFence()
                fixture.assertProjectionRetiredOnce()
                fixture.assertQuitRequestedOnce()
            } finally {
                fixture.retire()
            }
        }
    }

    @Test
    fun retirementRejectedBeforeEntryFailsStopAndIgnoresLateDelivery() = runTest {
        for (postFailure in listOf(null, IllegalStateException("Retire post threw after enqueue"))) {
            // The fake owns disposable resources because a definitely rejected Retire cannot run cleanup.
            val fixture = CaptureOwnerFixture()
            fixture.open()
            fixture.nextPost = { handler, task ->
                if (postFailure == null) {
                    false
                } else {
                    check(handler.post(task))
                    throw postFailure
                }
            }
            fixture.owner.requestRetirement()
            assertRejectedStop(fixture, postFailure)
            fixture.drain()

            fixture.nextPost = { _, _ -> fail("Repeated retirement posted again") }
            fixture.retire()
            assertTrue(fixture.retirementEvents.isEmpty())
        }
    }

    @Test
    fun retirePostExceptionAfterEntryPreservesTheLocalStopResult() = runTest {
        CaptureOwnerFixture().use { fixture ->
            fixture.open()
            fixture.nextPost = { handler, task ->
                check(handler.post(task))
                fixture.drain()
                throw IllegalStateException("Retire post threw after entry")
            }
            fixture.retire()

            fixture.projectionStopCompletion.await()
            fixture.assertProjectionRetiredOnce()
            fixture.assertTargetRetiredAfterListenerFence()
            fixture.assertQuitRequestedOnce()
        }
    }

    @Test
    fun retirementDeletesGlNamesOnlyIfTheStopWaiterLeavesTheBindingIntact() = runTest {
        for (disturb in listOf(false, true)) {
            CaptureOwnerFixture(platformSdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE).use { fixture ->
                fixture.open()
                val binding = fixture.egl.binding
                var waiterReturned = false
                val waiter = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                    fixture.projectionStopCompletion.await()
                    if (disturb) binding.currentDrawSurface = EGL14.EGL_NO_SURFACE
                    waiterReturned = true
                }
                fixture.projectionPlatform.onUnregister = {
                    assertTrue(waiterReturned, "Stop result must be visible before callback removal")
                    fixture.assertQuitNotRequested()
                }
                if (disturb) {
                    fixture.gles.graphics.beforeNameDeletion = { fail("Deleted a name with a foreign EGL binding") }
                }
                fixture.retire()
                assertTrue(waiterReturned)
                waiter.join()
                fixture.projectionStopCompletion.await()
                fixture.assertProjectionRetiredOnce()
                fixture.assertTargetRetiredAfterListenerFence()
                fixture.assertEglRetired()
                fixture.assertQuitRequestedOnce()
                if (disturb) {
                    assertTrue(fixture.gles.textureDeletionAttempts.isEmpty())
                } else {
                    assertEquals(
                        listOf(fixture.gles.outputTextures.single(), fixture.targetPlatform.initial.textureName),
                        fixture.gles.textureDeletionAttempts,
                    )
                }
            }
        }
    }
}
