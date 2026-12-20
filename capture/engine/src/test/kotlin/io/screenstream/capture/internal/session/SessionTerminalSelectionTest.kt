package io.screenstream.capture.internal.session

import android.media.projection.MediaProjection
import android.os.Build
import io.mockk.every
import io.mockk.mockkConstructor
import io.mockk.slot
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureSession
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.internal.capture.CaptureOwner
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.internal.runtime.ControlledNonInlineDispatcher
import io.screenstream.capture.sink.CaptureInputChange
import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.sink.RecordingRgbaSession
import kotlinx.coroutines.CoroutineStart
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.N])
@LooperMode(LooperMode.Mode.PAUSED)
internal class SessionTerminalSelectionTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    fun projectionStopAfterClaimLeavesTheClaimedOutcomeUnchanged() = runTest {
        val platform = CapturePlatformFixture()
        shutdownHarness(platform).useForShutdownTest { harness ->
            val session = harness.session
            startReadySession(harness, FULL_SIZE_PARAMETERS)
            session.requestStop()
            driveControlOnlyUntilTerminal(harness)
            val terminal = assertIs<ScreenCaptureState.Stopped>(session.state.value)
            val finalStats = session.stats.value
            assertEquals(ScreenCaptureStopReason.Requested, terminal.reason)

            // The registered callback can arrive after the run's claim and before Capture retirement enters.
            platform.deliverProjectionStopped()
            harness.drainAcceptedWork()
            session.assertPublishedShutdown()

            assertEquals(terminal, session.state.value)
            assertEquals(finalStats, session.stats.value)
            assertEquals(1, platform.projectionStopCount())
        }
    }

    @Test
    fun projectionStopAdmittedBeforeOpenFailureCanWinBeforeClaim() = runTest {
        checkAdmittedStopDuringFailedOpen(releaseBeforeClaim = true)
    }

    @Test
    fun projectionStopAdmittedBeforeOpenFailureCannotReplaceAClaimedFailure() = runTest {
        checkAdmittedStopDuringFailedOpen(releaseBeforeClaim = false)
    }

    private suspend fun TestScope.checkAdmittedStopDuringFailedOpen(releaseBeforeClaim: Boolean) {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        val callback = slot<MediaProjection.Callback>()
        val admitted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val openFailure = SecurityException("Virtual display creation denied")
        every { platform.projectionPlatform.registerCallback(refEq(platform.projection), capture(callback), any()) } returns Unit
        ControlledNonInlineDispatcher().use { callbackWorker ->
            var callbackTask: ControlledNonInlineDispatcher.TaskHandle? = null
            every { platform.projectionPlatform.createVirtualDisplay(refEq(platform.projection), any(), any(), any()) } answers {
                check(callbackWorker.tryDispatch { callback.captured.onStop() })
                callbackTask = checkNotNull(callbackWorker.enterNext())
                assertTrue(admitted.await(5, TimeUnit.SECONDS), "The registered callback did not reach Capture")
                throw openFailure
            }

            // The Session constructs Capture internally. Intercept the handoff after ProjectionOwner admits
            // the callback and before its offer reaches Session arbitration, then resume the real handler.
            mockkConstructor(CaptureOwner::class) {
                every { anyConstructed<CaptureOwner>().onProjectionStopped(any()) } answers {
                    admitted.countDown()
                    assertTrue(release.await(5, TimeUnit.SECONDS), "The admitted callback was not released")
                    callOriginal()
                }
                shutdownHarness(platform, sink = sink).useForShutdownTest { harness ->
                    try {
                        val start = async(start = CoroutineStart.UNDISPATCHED) {
                            runCatching { harness.session.start(FULL_SIZE_PARAMETERS) }
                        }
                        harness.driveUntil { platform.projectionStopCount() > 0 }
                        assertEquals(1, platform.projectionStopCount())
                        assertEquals(1, platform.projectionStopReturnCount())
                        assertIs<ScreenCaptureState.Starting>(harness.session.state.value)
                        testScheduler.runCurrent()
                        assertFalse(start.isCompleted)

                        if (!releaseBeforeClaim) driveControlOnlyUntilTerminal(harness)
                        val claimedState = harness.session.state.value
                        val claimedStats = harness.session.stats.value

                        release.countDown()
                        checkNotNull(callbackTask).awaitSuccessfulCompletion()
                        harness.drainAcceptedWork()
                        val result = withTimeout(1.seconds) { start.await() }
                        if (releaseBeforeClaim) {
                            val stopped = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
                            assertEquals(ScreenCaptureStopReason.ProjectionStopped, stopped.reason)
                            assertEquals(ScreenCaptureStart.Stopped, result.getOrThrow())
                        } else {
                            assertEquals(ScreenCaptureProblem.CaptureUnavailable, assertIs<ScreenCaptureState.Failed>(claimedState).problem)
                            val failure = assertIs<ScreenCaptureException>(result.exceptionOrNull())
                            assertEquals(ScreenCaptureProblem.CaptureUnavailable, failure.problem)
                            assertSame(openFailure, failure.cause)
                            assertEquals(claimedState, harness.session.state.value)
                            assertEquals(claimedStats, harness.session.stats.value)
                        }
                        harness.session.assertPublishedShutdown()
                        assertEquals(1, platform.projectionStopCount())
                        assertTrue(sink.preparedLayouts.isEmpty())
                        assertTrue(sink.borrowed.isEmpty())
                        assertTrue(sink.submissions.isEmpty())
                    } finally {
                        release.countDown()
                        callbackTask?.awaitSuccessfulCompletion()
                    }
                }
            }
        }
    }

    @Test
    fun cutoffCanUpgradeTheFirstFailureButLateStopsCannotChangeTheClaim() = runTest {
        for (upgrade in listOf(null, ScreenCaptureStopReason.Requested, ScreenCaptureStopReason.ProjectionStopped)) {
            val platform = CapturePlatformFixture()
            lateinit var session: ScreenCaptureSession
            val sink = RecordingRgbaSession(onCutoff = {
                assertIs<ScreenCaptureState.Active>(session.state.value)
                if (upgrade != null) session.requestStop()
                if (upgrade == ScreenCaptureStopReason.ProjectionStopped) platform.deliverProjectionStopped()
            })
            shutdownHarness(platform, sink = sink).useForShutdownTest { harness ->
                session = harness.session
                startReadySession(harness, FULL_SIZE_PARAMETERS)
                harness.drainAcceptedWork()
                val revision = assertIs<CaptureInputChange.Active>(sink.inputChanges.single()).revision
                revision.reportSessionFailure(ScreenCaptureProblem.ResourceExhausted)
                revision.reportSessionFailure(ScreenCaptureProblem.InternalFailure)
                assertFalse(session.tryUpdate(FULL_SIZE_PARAMETERS))
                assertFalse(session.tryRetrySuspended(FULL_SIZE_PARAMETERS))
                assertEquals(CaptureRevision.Status.Closed, revision.status)
                driveControlOnlyUntilTerminal(harness)
                val terminal = assertIs<ScreenCaptureState.Terminal>(session.state.value)
                if (upgrade == null) {
                    assertEquals(ScreenCaptureProblem.ResourceExhausted, assertIs<ScreenCaptureState.Failed>(terminal).problem)
                } else {
                    assertEquals(upgrade, assertIs<ScreenCaptureState.Stopped>(terminal).reason)
                }
                assertEquals(revision.outputInfo, terminal.lastOutputInfo)
                assertEquals(FULL_SIZE_PARAMETERS, terminal.requestedParameters)
                val finalStats = session.stats.value
                session.requestStop()
                platform.deliverProjectionStopped()
                harness.drainAcceptedWork()
                assertEquals(terminal, session.assertPublishedShutdown())
                assertEquals(finalStats, session.stats.value)
                assertEquals(1, platform.projectionStopCount())
                assertEquals(1, sink.cutoffRequestCount)
                assertEquals(1, sink.closeRequestCount)
            }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.TIRAMISU])
    fun projectionStopWhileReconfiguringKeepsTheLastAppliedOutput() = runTest {
        checkProjectionStopWhilePaused(loseMetrics = false)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.TIRAMISU])
    fun projectionStopDuringMetricsLossKeepsTheLastAppliedOutput() = runTest {
        checkProjectionStopWhilePaused(loseMetrics = true)
    }

    private suspend fun TestScope.checkProjectionStopWhilePaused(loseMetrics: Boolean) {
        val initial = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        val changed = initial.copy(outputSize = OutputSize.ScaleFactor(0.5))
        val platform = CapturePlatformFixture()
        shutdownHarness(platform).useForShutdownTest { harness ->
            val session = harness.session
            startReadySession(harness, initial)
            val active = assertIs<ScreenCaptureState.Active>(session.state.value)
            harness.drainAcceptedWork()

            assertTrue(session.tryUpdate(changed))
            if (loseMetrics) {
                harness.emitMetrics(null)
                harness.drainAcceptedWork()
                val suspended = assertIs<ScreenCaptureState.Suspended>(session.state.value)
                assertEquals(changed, suspended.requestedParameters)
                assertEquals(active.outputInfo, suspended.lastOutputInfo)
            } else {
                // Leave the successor work queued after the Control turn publishes the pause.
                check(harness.enterNextControlTask())
                val reconfiguring = assertIs<ScreenCaptureState.Reconfiguring>(session.state.value)
                assertEquals(changed, reconfiguring.requestedParameters)
                assertEquals(active.outputInfo, reconfiguring.lastOutputInfo)
            }

            platform.deliverProjectionStopped()
            harness.drainAcceptedWork()
            val stopped = assertIs<ScreenCaptureState.Stopped>(session.state.value)
            assertEquals(ScreenCaptureStopReason.ProjectionStopped, stopped.reason)
            assertEquals(changed, stopped.requestedParameters)
            assertEquals(active.outputInfo, stopped.lastOutputInfo)
            assertEquals(stopped, session.assertPublishedShutdown())
            assertEquals(1, platform.projectionStopCount())
        }
    }
}
