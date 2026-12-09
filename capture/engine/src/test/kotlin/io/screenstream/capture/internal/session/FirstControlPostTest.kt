package io.screenstream.capture.internal.session

import android.os.Build
import io.mockk.every
import io.mockk.verify
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.internal.capture.UnopenedCapturePlatform
import io.screenstream.capture.internal.runtime.ControlledNonInlineDispatcher
import io.screenstream.capture.internal.session.SessionHarness.BootstrapFault
import io.screenstream.capture.internal.session.SessionHarness.BootstrapPlatformCall
import io.screenstream.capture.internal.session.SessionHarness.HeldFirstControlPost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
@LooperMode(LooperMode.Mode.PAUSED)
internal class FirstControlPostTest {
    @Test
    fun projectionCallbackHandlerFailureRetiresBothLanesBeforePosting() = runTest {
        val fixture = BootstrapFixture(UnopenedCapturePlatform())
        val fault = BootstrapFault.ProjectionCallbackHandlerConstructionThrows
        fixture.harness(bootstrapFault = fault).use { harness ->
            val initialStats = harness.session.stats.value
            harness.scriptFirstControlPost { throw AssertionError("Control post without a callback handler") }
            val start = beginBootstrapStart(harness)
            assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
            assertFalse(start.isCompleted)
            fixture.assertNoCaptureSetup()
            assertEquals(0, fixture.platform.projectionStopCount())

            harness.drainAcceptedWork()
            val injected = checkNotNull(harness.injectedLaneFault)
            check(injected.point == fault)
            assertBootstrapFailed(harness, start, checkNotNull(injected.cause))
            assertEquals(initialStats, harness.session.stats.value)
            assertEquals(0, harness.metricsSubscriptionCount())
            fixture.assertNoCaptureSetup()
            fixture.assertRetired()
            harness.verifyLaneQuitRequests(controlCreated = true, captureCreated = true)
        }
    }

    @Test
    fun stopDuringProjectionCallbackHandlerConstructionRetiresBothLanesWithoutPosting() = runTest {
        val fixture = BootstrapFixture(UnopenedCapturePlatform())
        fixture.harness().useForShutdownTest { harness ->
            harness.onBootstrapPlatformCall { call ->
                if (call == BootstrapPlatformCall.ConstructProjectionCallbackHandler) harness.session.requestStop()
            }
            harness.scriptFirstControlPost { throw AssertionError("First Control post after cutoff") }
            val start = beginBootstrapStart(harness)

            // Only the returning Bootstrap worker can retire the lanes while the retirement worker is queued.
            check(harness.enterNextWorkerSuccessfully())
            assertEquals(1, fixture.platform.projectionStopCount())
            assertEquals(1, fixture.platform.projectionStopReturnCount())
            harness.verifyLaneQuitRequests(controlCreated = true, captureCreated = true)
            val stopped = assertBootstrapStopped(harness, start)

            harness.drainAcceptedWork()
            assertEquals(stopped, harness.session.state.value)
            assertEquals(0, harness.metricsSubscriptionCount())
            fixture.assertNoCaptureSetup()
            fixture.assertRetired()
            harness.verifyLaneQuitRequests(controlCreated = true, captureCreated = true)
        }
    }

    @Test
    fun throwingCaptureQuitCannotSuppressControlQuitOrChangeTheShutdownReceipt() = runTest {
        val fixture = BootstrapFixture(UnopenedCapturePlatform())
        fixture.harness().use { harness ->
            val capture = harness.captureThread()
            every { capture.quitSafely() } throws IllegalStateException("Capture quit failure")
            val failed = rejectFirstPostAndAwaitFailure(harness)
            harness.verifyLaneQuitRequests(controlCreated = true, captureCreated = true)
            assertEquals(failed, withTimeout(1.seconds) { harness.session.awaitStopped() })
            assertEquals(0, harness.metricsSubscriptionCount())
            fixture.assertNoCaptureSetup()
            fixture.assertRetired()
        }
    }

    @Test
    fun rejectedFirstPostFailsWithoutOpeningCapture() = runTest {
        val fixture = BootstrapFixture(UnopenedCapturePlatform())
        fixture.harness().use { harness ->
            rejectFirstPostAndAwaitFailure(harness)
            assertEquals(0, harness.metricsSubscriptionCount())
            fixture.assertNoCaptureSetup()
            fixture.assertRetired()
        }
    }

    private suspend fun CoroutineScope.rejectFirstPostAndAwaitFailure(harness: SessionHarness): ScreenCaptureState.Failed {
        val rejected = AtomicBoolean()
        harness.scriptFirstControlPost {
            harness.runBeforeNextControlPost { throw AssertionError("Control was posted again after first-post rejection") }
            rejected.set(true)
            false
        }
        val start = beginBootstrapStart(harness)
        harness.drainAcceptedWork()
        check(rejected.get()) { "Bootstrap failed before the scripted first Control post" }
        return assertBootstrapFailed(harness, start)
    }

    @Test
    fun firstPostExceptionRevokesLateEntry() = runTest {
        val fixture = BootstrapFixture(UnopenedCapturePlatform())
        val retirement = HeldCall("Bootstrap retirement dispatch")
        val holdNextDispatch = AtomicBoolean()
        fixture.harness(afterWorkerDispatch = { accepted ->
            if (accepted && holdNextDispatch.compareAndSet(true, false)) retirement.hold()
        }).useForShutdownTest { harness ->
            lateinit var retainedTask: Runnable
            val failure = IllegalStateException("First Control post failed before entry")
            harness.scriptFirstControlPost { task ->
                retainedTask = task
                holdNextDispatch.set(true)
                throw failure
            }
            val start = beginBootstrapStart(harness)
            val bootstrap = checkNotNull(harness.enterNextWorker())
            val (failed, finalStats) = try {
                // Cutoff alone would let an unrevoked task retire the projection and lanes here.
                retirement.awaitEntered()
                val beforeEntry = harness.session.state.value to harness.session.stats.value
                harness.clock.enqueueValue(0L) { throw AssertionError("Revoked Control entry read the clock") }
                retainedTask.run()

                assertEquals(0, fixture.platform.projectionStopCount())
                verify(exactly = 0) {
                    harness.controlThread().quitSafely()
                    harness.captureThread().quitSafely()
                }
                beforeEntry
            } finally {
                retirement.release()
                bootstrap.awaitSuccessfulCompletion()
            }

            harness.drainAcceptedWork()
            assertEquals(failed, assertBootstrapFailed(harness, start, failure))
            assertEquals(finalStats, harness.session.stats.value)
            assertEquals(0, harness.metricsSubscriptionCount())
            fixture.assertNoCaptureSetup()
            fixture.assertRetired()
            harness.verifyLaneQuitRequests(controlCreated = true, captureCreated = true)
        }
    }

    @Test
    fun postExceptionDuringEntryRetiresBootstrapBeforeTheClockReadReturns() = runTest {
        val fixture = BootstrapFixture(UnopenedCapturePlatform())
        fixture.harness().use { harness ->
            val sawActive = observeBootstrapActive(harness)
            val firstPost = HeldFirstControlPost()
            harness.scriptFirstControlPost(firstPost::post)
            val start = beginBootstrapStart(harness)
            val bootstrap = checkNotNull(harness.enterNextWorker())
            val clockRead = HeldCall("First Control clock read")
            ControlledNonInlineDispatcher(threadName = "First-Control-Driver").use { controlDriver ->
                try {
                    harness.clock.enqueueValue(0L, afterRead = clockRead::hold)
                    check(controlDriver.tryDispatch(firstPost.awaitSubmittedTask()))
                    val control = checkNotNull(controlDriver.enterNext())
                    clockRead.awaitEntered()
                    val failure = IllegalStateException("First Control post failed before transfer")
                    firstPost.release(failure)
                    bootstrap.awaitSuccessfulCompletion()
                    harness.drainAcceptedWork()

                    // Retirement must finish while the already-entered Control task is still in its clock read.
                    val failed = assertBootstrapFailed(harness, start, failure)
                    fixture.assertRetired()
                    clockRead.release()
                    control.awaitSuccessfulCompletion()
                    harness.drainAcceptedWork()

                    assertEquals(0, harness.metricsSubscriptionCount())
                    fixture.assertNoCaptureSetup()
                    assertEquals(failed, harness.session.state.value)
                    assertFalse(sawActive.get())
                    harness.verifyLaneQuitRequests(controlCreated = true, captureCreated = true)
                    fixture.assertRetired()
                } finally {
                    firstPost.release()
                    clockRead.release()
                }
            }
        }
    }

    @Test
    fun fatalPostFailureBeforeEntryFencesLateEntryUntilExplicitStop() = runTest {
        assertFatalFirstPost(UnopenedCapturePlatform())
    }

    @Test
    fun cutoffWhileFirstPostIsReturningFencesLateAcceptedEntry() = runTest {
        val fixture = BootstrapFixture(UnopenedCapturePlatform())
        fixture.harness(workerThreadCount = 2).use { harness ->
            val firstPost = HeldFirstControlPost()
            harness.scriptFirstControlPost(firstPost::post)
            val start = beginBootstrapStart(harness)
            val bootstrap = checkNotNull(harness.enterNextWorker())
            val retained: Runnable
            val stopped: ScreenCaptureState.Stopped
            try {
                retained = firstPost.awaitSubmittedTask()
                requestStopAndDrainSession(harness)
                stopped = assertBootstrapStopped(harness, start)
                fixture.assertRetired()
            } finally {
                firstPost.release()
                bootstrap.awaitSuccessfulCompletion()
            }
            retained.run()
            harness.drainAcceptedWork()

            assertEquals(stopped, harness.session.state.value)
            assertEquals(stopped, withTimeout(1.seconds) { harness.session.awaitStopped() })
            assertEquals(0, harness.metricsSubscriptionCount())
            fixture.assertNoCaptureSetup()
            fixture.assertRetired()
            harness.verifyLaneQuitRequests(controlCreated = true, captureCreated = true)
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.observeBootstrapActive(harness: SessionHarness): AtomicBoolean {
    val sawActive = AtomicBoolean(false)
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
        harness.session.state.collect { if (it is ScreenCaptureState.Active) sawActive.set(true) }
    }
    return sawActive
}
