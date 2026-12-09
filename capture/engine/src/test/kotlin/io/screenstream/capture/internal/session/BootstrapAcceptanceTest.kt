package io.screenstream.capture.internal.session

import android.media.projection.MediaProjection
import android.os.Build
import io.mockk.slot
import io.mockk.verify
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.internal.capture.SessionCapturePlatform
import io.screenstream.capture.internal.capture.UnopenedCapturePlatform
import io.screenstream.capture.internal.capture.assertSyntheticRgba
import io.screenstream.capture.internal.session.SessionHarness.HeldFirstControlPost
import io.screenstream.capture.sink.CaptureInputChange
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
@LooperMode(LooperMode.Mode.PAUSED)
internal class BootstrapAcceptanceTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    fun activeAndFrameDeliveryWaitForWorkerAcceptance() = runTest {
        assertAcceptanceRequired(holdWorkerReturn = true)
    }

    @Test
    fun activeAndFrameDeliveryWaitForFirstControlPostAcceptance() = runTest {
        assertAcceptanceRequired(holdWorkerReturn = false)
    }

    private suspend fun TestScope.assertAcceptanceRequired(holdWorkerReturn: Boolean) {
        val fixture = BootstrapFixture(CapturePlatformFixture())
        val workerReturn = HeldCall("Bootstrap dispatch return")
        val firstWorkerDispatch = AtomicBoolean(true)
        fixture.harness(workerThreadCount = 2, afterWorkerDispatch = { accepted ->
            if (holdWorkerReturn && firstWorkerDispatch.getAndSet(false)) {
                check(accepted)
                workerReturn.hold()
            }
        }).use { harness ->
            val sawActive = observeBootstrapActive(harness)
            val firstPost = HeldFirstControlPost()
            if (!holdWorkerReturn) harness.scriptFirstControlPost(firstPost::post)
            val start = if (holdWorkerReturn) {
                async(Dispatchers.Default) { runCatching { harness.session.start(bootstrapParameters) } }
            } else {
                beginBootstrapStart(harness)
            }
            val acceptanceWake = CountDownLatch(1)
            try {
                if (holdWorkerReturn) workerReturn.awaitEntered()
                val bootstrap = checkNotNull(harness.enterNextWorker())
                try {
                    if (holdWorkerReturn) {
                        bootstrap.awaitSuccessfulCompletion()
                        check(harness.enterNextControlTask())
                    } else {
                        firstPost.awaitSubmittedTask().run()
                    }
                    harness.drainAcceptedWork()

                    // The display and input may be ready before both submissions have returned.
                    check(fixture.platform.initialVirtualDisplayReturned())
                    assertTrue(fixture.sink.preparations.isNotEmpty())
                    fixture.platform.deliverSourceFrame(rgbaSeed = 17)
                    harness.drainAcceptedWork()
                    testScheduler.runCurrent()
                    assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
                    assertFalse(sawActive.get())
                    assertFalse(start.isCompleted)
                    assertTrue(fixture.sink.inputChanges.none { it is CaptureInputChange.Active })
                    assertTrue(fixture.sink.borrowed.isEmpty())
                    assertTrue(fixture.sink.submissions.isEmpty())
                    if (holdWorkerReturn) harness.runAfterNextAcceptedControlPost { acceptanceWake.countDown() }
                } finally {
                    workerReturn.release()
                    firstPost.release()
                    bootstrap.awaitSuccessfulCompletion()
                }
                if (holdWorkerReturn) {
                    check(acceptanceWake.await(5L, TimeUnit.SECONDS)) { "Final acceptance did not post a Control wake" }
                }
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Active }
                // The held worker-return caller resumes on Default, outside runTest's virtual clock.
                assertEquals(ScreenCaptureStart.Ready, start.await().getOrThrow())
                assertTrue(sawActive.get())

                // Settle any retained opportunity, then advance the clock for a distinct fresh grant.
                harness.drainAcceptedWork()
                val priorSubmissions = fixture.sink.submissions.size
                harness.clock.setDefaultNanos(1_000_000_000L)
                fixture.platform.deliverSourceFrame(rgbaSeed = 53)
                harness.drainAcceptedWork()
                val submission = fixture.sink.submissions.drop(priorSubmissions).single()
                val output = assertIs<ScreenCaptureState.Active>(harness.session.state.value).outputInfo
                assertEquals(1_000_000_000L, submission.readGrantTimeNs)
                assertEquals(output, submission.revision.outputInfo)
                val size = output.finalImageSize
                val byteCount = size.widthPx * size.heightPx * 4
                assertEquals(0, submission.positionAtSubmit)
                assertEquals(byteCount, submission.limitAtSubmit)
                assertEquals(byteCount, submission.capacityAtSubmit)
                assertSyntheticRgba(submission.copyPixels(), size.widthPx, size.heightPx, 53)
            } finally {
                workerReturn.release()
                firstPost.release()
                requestStopAndDrainSession(harness)
            }
            val stopped = assertIs<ScreenCaptureState.Stopped>(withTimeout(1.seconds) { harness.session.awaitStopped() })
            assertEquals(ScreenCaptureStopReason.Requested, stopped.reason)
            fixture.platform.assertCallbackAndDisplayRetired()
            fixture.assertRetired()
        }
    }

    @Test
    fun postExceptionAfterTransferRetiresTheOpenedDisplayWithoutActivating() = runTest {
        val fixture = BootstrapFixture(CapturePlatformFixture())
        fixture.harness(workerThreadCount = 2).use { harness ->
            val sawActive = observeBootstrapActive(harness)
            val firstPost = HeldFirstControlPost()
            harness.scriptFirstControlPost(firstPost::post)
            val start = beginBootstrapStart(harness)
            val bootstrap = checkNotNull(harness.enterNextWorker())
            val failure = IllegalStateException("First Control post failed after Capture Open")
            try {
                firstPost.awaitSubmittedTask().run()
                harness.drainAcceptedWork()
                check(fixture.platform.initialVirtualDisplayReturned())
                assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
                firstPost.release(failure)
                bootstrap.awaitSuccessfulCompletion()
                harness.drainAcceptedWork()

                assertBootstrapFailed(harness, start, failure)
                assertFalse(sawActive.get())
                fixture.platform.assertCallbackAndDisplayRetired()
                fixture.assertRetired()
            } finally {
                firstPost.release()
            }
        }
    }

    @Test
    fun fatalPostFailureAfterTransferLeavesTheOpenDisplayForExplicitStop() = runTest {
        assertFatalFirstPost(CapturePlatformFixture())
    }
}

internal suspend fun TestScope.assertFatalFirstPost(platform: SessionCapturePlatform) {
    val fixture = BootstrapFixture(platform)
    fixture.harness(workerThreadCount = 2).use { harness ->
        val firstPost = HeldFirstControlPost()
        harness.scriptFirstControlPost(firstPost::post)
        val start = beginBootstrapStart(harness)
        val bootstrap = checkNotNull(harness.enterNextWorker())
        val fatal = AssertionError("Fatal first Control post failure")
        try {
            val retainedTask = firstPost.awaitSubmittedTask()
            if (platform is CapturePlatformFixture) {
                retainedTask.run()
                harness.drainAcceptedWork()
                check(platform.initialVirtualDisplayReturned())
            }
            firstPost.release(fatal)
            assertSame(fatal, bootstrap.awaitCompletion())
            if (platform is UnopenedCapturePlatform) {
                retainedTask.run()
                harness.drainAcceptedWork()
                fixture.assertNoCaptureSetup()
            }
            testScheduler.runCurrent()
            assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
            assertFalse(start.isCompleted)
            assertEquals(0, fixture.platform.projectionStopCount())

            requestStopAndDrainSession(harness)
            assertBootstrapStopped(harness, start)
            if (platform is CapturePlatformFixture) platform.assertCallbackAndDisplayRetired()
            fixture.assertRetired()
        } finally {
            firstPost.release()
        }
    }
}

private fun CapturePlatformFixture.assertCallbackAndDisplayRetired() {
    val callback = slot<MediaProjection.Callback>()
    verify(exactly = 1) {
        projectionPlatform.registerCallback(refEq(projection), capture(callback), any())
    }
    verify(exactly = 1) {
        projectionPlatform.unregisterCallback(refEq(projection), refEq(callback.captured))
        projectionPlatform.release(refEq(virtualDisplay))
    }
}
