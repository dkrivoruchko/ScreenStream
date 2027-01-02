package io.screenstream.capture.internal.capture

import android.os.Build
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.screenstream.capture.ScreenCaptureProblem
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
@LooperMode(LooperMode.Mode.PAUSED)
internal class CaptureOwnerCallbackTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    fun resizeDuringInitialSurfaceOfferCarriesTheAdoptedProjectionIdentity() {
        CaptureOwnerFixture().use { fixture ->
            fixture.projectionPlatform.onInitialSurfaceOffered = {
                fixture.projectionPlatform.registeredCallback.onCapturedContentResize(320, 240)
            }
            var resizesAtOpen = emptyList<CaptureResizeFact>()
            fixture.factPort.onOpenResult = { resizesAtOpen = fixture.factPort.contentResizes.toList() }

            val opened = fixture.open()

            assertEquals(listOf(CaptureResizeFact(opened.projectionIdentity, 320, 240)), resizesAtOpen)
            assertSame(opened.projectionIdentity, fixture.factPort.contentResizes.single().projection)
            assertTrue(fixture.factPort.captureFailures.isEmpty())
        }
    }

    @Test
    fun projectionStopFencesQueuedNotificationsAndRetiresEvenIfQuitThrows() {
        CaptureOwnerFixture().use { fixture ->
            val identity = fixture.open().projectionIdentity
            val callback = fixture.projectionPlatform.registeredCallback
            fixture.quitFailure = IllegalStateException("quit did not return normally")
            callback.onCapturedContentVisibilityChanged(false)
            callback.onStop()
            callback.onCapturedContentVisibilityChanged(true)
            callback.onCapturedContentResize(6, 4)
            callback.onStop()
            fixture.drain()

            assertEquals(listOf(identity to false), fixture.factPort.visibility)
            assertTrue(fixture.factPort.contentResizes.isEmpty())
            assertSame(identity, fixture.factPort.projectionStops.single())
            fixture.assertProjectionRetiredOnce()
            fixture.assertQuitRequestedOnce()
            callback.onStop()
            fixture.retire()
            assertSame(identity, fixture.factPort.projectionStops.single())
            fixture.assertQuitRequestedOnce()
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.TIRAMISU])
    fun admittedStopStillForwardsAfterFailedOpenRetiresTheProjection() = runTest {
        CaptureOwnerFixture(spyOnOwner = true).use { fixture ->
            val enteredForwarding = CountDownLatch(1)
            val allowForwarding = CountDownLatch(1)
            // Pause after the registered callback passes its fence, before forwarding through the live owner.
            every { fixture.owner.onProjectionStopped(any()) } answers {
                enteredForwarding.countDown()
                assertTrue(allowForwarding.await(CALLBACK_TIMEOUT_SECONDS, TimeUnit.SECONDS), "Stop forwarding was not released")
                callOriginal()
            }
            fixture.projectionPlatform.createDisplay = { null }
            val identity = fixture.owner.adoptProjection(fixture.projection)
            val callbackExecutor = Executors.newSingleThreadExecutor()
            val stopExecutor = AutoCloseable {
                callbackExecutor.shutdownNow()
                assertTrue(callbackExecutor.awaitTermination(CALLBACK_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            }
            stopExecutor.use {
                var callback: Future<*>? = null
                var enteredDuringOpen = false
                fixture.targetPlatform.initial.onListenerInstalled = {
                    callback = callbackExecutor.submit { fixture.projectionPlatform.registeredCallback.onStop() }
                    // Assert after Open returns so a timeout cannot interrupt physical retirement.
                    enteredDuringOpen = enteredForwarding.await(CALLBACK_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                }
                val releaseCallback = AutoCloseable {
                    allowForwarding.countDown()
                    callback?.get(CALLBACK_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                }
                releaseCallback.use {
                    val result = fixture.postAndEnterOpen()
                    assertTrue(enteredDuringOpen, "Stop did not reach forwarding during Open")
                    val failure = assertIs<CaptureOpenResult.Failed>(result)
                    assertSame(ScreenCaptureProblem.VirtualDisplayUnavailable, failure.problem)
                    assertNull(failure.retirementFailure)
                    assertTrue(fixture.factPort.projectionStops.isEmpty())
                    fixture.assertProjectionRetiredOnce()
                    assertTrue(fixture.projectionStopCompletion.isCompleted)
                    fixture.projectionStopCompletion.await()
                }
            }
            fixture.drain()
            assertSame(identity, fixture.factPort.projectionStops.single())
            fixture.assertProjectionRetiredOnce()
            fixture.assertTargetRetiredAfterListenerFence()
            fixture.assertEglRetired()
            fixture.assertQuitRequestedOnce()
        }
    }

    @Test
    fun onlyCurrentProjectionAndTargetCallbackFailuresReachSession() {
        CaptureOwnerFixture(spyOnOwner = true).use { fixture ->
            val frameSources = mutableListOf<SourceAvailability>()
            val projectionTokens = mutableListOf<ProjectionOwner.Token>()
            every { fixture.owner.onFrameSignal(capture(frameSources)) } answers { callOriginal() }
            every { fixture.owner.onCapturedContentResize(capture(projectionTokens), any(), any()) } just Runs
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

            assertIs<CaptureApplyResult.Applied>(fixture.applyPlan(fixture.replacementPlan))
            fixture.owner.onCallbackException(initialTarget, failure)
            fixture.owner.onCallbackException(foreignProjection, failure)
            assertTrue(notifications.isEmpty())

            fixture.retire()
            fixture.owner.onCallbackException(projection, failure)
            assertTrue(notifications.isEmpty())
        }
    }

    private companion object {
        const val CALLBACK_TIMEOUT_SECONDS = 10L
    }
}
