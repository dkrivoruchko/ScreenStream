package io.screenstream.capture.internal.session

import android.media.projection.MediaProjection
import android.os.Build
import io.mockk.mockk
import io.mockk.verify
import io.screenstream.capture.Rotation
import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.N])
@LooperMode(LooperMode.Mode.PAUSED)
internal class SessionPublicationFailureTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    @Config(sdk = [Build.VERSION_CODES.CINNAMON_BUN])
    fun terminalStateFaultAtFirstControlExpiryPreservesStartupFailureAndFailsShutdown() = runTest {
        val projection = mockk<MediaProjection>(relaxed = true)
        SessionHarness(bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics, projection = projection).useForShutdownTest { harness ->
            val session = harness.session
            val startup = async(start = CoroutineStart.UNDISPATCHED) { runCatching { session.start() } }
            check(harness.enterNextWorkerSuccessfully())
            harness.clock.setDefaultNanos(10.seconds.inWholeNanoseconds)
            val fault = IllegalStateException("Could not dispatch the startup failure to the state collector")
            withStateCollectorDispatchFailure(session.state, matchesPublication = { it is ScreenCaptureState.Failed }, failure = fault) {
                check(harness.enterNextControlTask())
                val failure = assertIs<ScreenCaptureException>(withTimeout(1.seconds) { startup.await() }.exceptionOrNull())
                assertEquals(ScreenCaptureProblem.CaptureUnavailable, failure.problem)
                val terminal = assertIs<ScreenCaptureState.Failed>(session.state.value)
                assertEquals(failure.problem, terminal.problem)
                assertNull(terminal.lastOutputInfo)
                session.assertShutdownFailure(terminal, fault)

                harness.drainWorkerTasks()
                verify(exactly = 1) { projection.stop() }
            }
        }
    }

    @Test
    fun reconfiguringCollectorDispatchFailureFailsRunAfterStart() = runTest {
        checkReconfiguringDispatchFailure(requestStopBeforeThrow = false)
    }

    @Test
    fun reconfiguringCollectorDispatchFailurePreservesReentrantStop() = runTest {
        checkReconfiguringDispatchFailure(requestStopBeforeThrow = true)
    }

    private suspend fun TestScope.checkReconfiguringDispatchFailure(requestStopBeforeThrow: Boolean) {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        val updated = FULL_SIZE_PARAMETERS.copy(rotation = Rotation.Degrees90)
        shutdownHarness(platform, sink = sink).useForShutdownTest { harness ->
            val session = harness.session
            startReadySession(harness, FULL_SIZE_PARAMETERS)
            val output = assertIs<ScreenCaptureState.Active>(session.state.value).outputInfo
            val stats = session.stats.value
            val establishedPreparation = sink.preparations.single()
            val establishedActive = sink.inputChanges.single()
            withStateCollectorDispatchFailure(
                session.state,
                matchesPublication = { it is ScreenCaptureState.Reconfiguring },
                beforeThrow = { if (requestStopBeforeThrow) session.requestStop() },
            ) {
                assertTrue(session.tryUpdate(updated))
                // Leave projection retirement queued to observe the selected outcome independently.
                driveControlOnlyUntilTerminal(harness)
                val terminal = session.state.value
                if (requestStopBeforeThrow) {
                    val stopped = assertIs<ScreenCaptureState.Stopped>(terminal)
                    assertSame(ScreenCaptureStopReason.Requested, stopped.reason)
                    assertEquals(updated, stopped.requestedParameters)
                    assertEquals(output, stopped.lastOutputInfo)
                } else {
                    val failed = assertIs<ScreenCaptureState.Failed>(terminal)
                    assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
                    assertEquals(updated, failed.requestedParameters)
                    assertEquals(output, failed.lastOutputInfo)
                }
                assertEquals(stats, session.stats.value)
                assertSame(establishedPreparation, sink.preparations.single())
                assertTrue(sink.borrowed.isEmpty())

                val stop = async(start = CoroutineStart.UNDISPATCHED) { session.awaitStopped() }
                assertFalse(stop.isCompleted)
                harness.drainAcceptedWork()
                assertEquals(terminal, withTimeout(1.seconds) { stop.await() })
                assertEquals(listOf(establishedActive), sink.inputChanges)
                assertEquals(1, platform.projectionStopCount())
            }
        }
    }

    @Test
    fun terminalStateCollectorFaultFailsShutdownAndStillRetiresOwners() = runTest {
        checkTerminalCollectorFault(failFinalStats = false)
    }

    @Test
    fun finalStatsCollectorFaultFailsShutdownAndStillPublishesStateAndRetiresOwners() = runTest {
        checkTerminalCollectorFault(failFinalStats = true)
    }

    private suspend fun TestScope.checkTerminalCollectorFault(failFinalStats: Boolean) {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        val fault = IllegalStateException("Terminal collector resume failed")
        shutdownHarness(platform, sink = sink).useForShutdownTest { harness ->
            val session = harness.session
            startReadySession(harness, FULL_SIZE_PARAMETERS)
            if (failFinalStats) {
                // One completed fill is pending for the freeze, below the ordinary Stats interval.
                platform.deliverSourceFrame(rgbaSeed = 119)
                harness.driveUntil { sink.submissions.isNotEmpty() }
                harness.drainAcceptedWork()
                assertEquals(0L, session.stats.value.capturedFrameCount)
            }
            val quit = observeControlQuit(harness)
            val checkShutdown: suspend () -> Unit = {
                val waiter = async(start = CoroutineStart.UNDISPATCHED) { runCatching { session.awaitStopped() } }
                session.requestStop()
                check(harness.enterNextControlTask())
                // Keep projection retirement queued. A publication failure settles shutdown independently.
                val terminal = assertIs<ScreenCaptureState.Stopped>(session.state.value)
                val failure = assertFailedShutdownResult(withTimeout(1.seconds) { waiter.await() }, terminal)
                assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { it === fault })
                assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
                assertEquals(0, platform.projectionStopCount())
                withTimeout(1.seconds) { quit.await() }
                harness.drainAcceptedWork()
                assertEquals(1, platform.projectionStopCount())
                assertEquals(1, platform.projectionStopReturnCount())
                assertEquals(1, sink.closeRequestCount)
                assertEquals(1, harness.metricsHandleCloseCount())
                assertEquals(if (failFinalStats) 1L else 0L, session.stats.value.capturedFrameCount)
                session.assertShutdownFailure(terminal, fault, failure)
            }
            if (failFinalStats) {
                withStateCollectorDispatchFailure(
                    session.stats,
                    matchesPublication = { it.capturedFrameCount == 1L },
                    failure = fault,
                    test = checkShutdown,
                )
            } else {
                withStateCollectorDispatchFailure(
                    session.state,
                    matchesPublication = { it is ScreenCaptureState.Stopped },
                    failure = fault,
                    test = checkShutdown,
                )
            }
        }
    }

    @Test
    fun ordinaryStatsCollectorFaultFailsTheRunAndAllowsNormalStop() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        shutdownHarness(platform, sink = sink).useForShutdownTest { harness ->
            val session = harness.session
            startReadySession(harness, FULL_SIZE_PARAMETERS)
            val previousOutput = assertIs<ScreenCaptureState.Active>(session.state.value).outputInfo
            withStateCollectorDispatchFailure(session.stats, matchesPublication = { it.capturedFrameCount == 1L }) {
                harness.clock.setDefaultNanos(1_000_000_000L)
                platform.deliverSourceFrame(rgbaSeed = 147)
                harness.driveUntil { session.state.value is ScreenCaptureState.Failed }
                val failed = assertIs<ScreenCaptureState.Failed>(session.state.value)
                assertEquals(ScreenCaptureProblem.InternalFailure, failed.problem)
                assertEquals(previousOutput, failed.lastOutputInfo)
                assertEquals(1L, session.stats.value.capturedFrameCount)
                harness.drainAcceptedWork()
                session.assertPublishedShutdown()
                assertEquals(1, platform.projectionStopCount())
            }
        }
    }
}
