package io.screenstream.capture.internal.session

import android.os.Handler
import io.mockk.mockk
import io.screenstream.capture.sink.RecordingRgbaSession
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

internal class SessionHarnessTest {
    @Test
    fun unknownHandlerEscapesBootstrapExceptionHandling() = runTest {
        val poster = ManualHandlerTaskPoster(SessionHarness.DelayedControlOutcome.FailFast)
        val unknown = mockk<Handler>()
        SessionHarness(bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics).useForShutdownTest { harness ->
            // Exercise the guard inside Bootstrap's platform exception boundary.
            var attempted = false
            harness.onBootstrapPlatformCall {
                attempted = true
                poster.post(unknown, Runnable {})
            }
            val start = beginBootstrapStart(harness)
            assertFailsWith<AssertionError> { harness.enterNextWorkerSuccessfully() }
            check(attempted)
            requestStopAndDrainSession(harness)
            assertBootstrapStopped(harness, start)
        }
    }

    @Test
    fun failedScenarioPreservesBothCleanupFailuresInOrder() = runTest {
        val scenario = AssertionError("Scenario")
        val stop = AssertionError("Stop")
        val drain = AssertionError("Drain")
        val sink = RecordingRgbaSession(onCutoff = { throw stop })
        val failure = assertFailsWith<AssertionError> {
            withSessionBeforeBootstrap(sink) { harness ->
                check(harness.workerDispatcher.tryDispatch { throw drain })
                throw scenario
            }
        }
        assertSame(scenario, failure)
        assertEquals(listOf(stop, drain), failure.suppressedExceptions)
    }

    @Test
    fun workerDrainLeavesExcessWorkQueuedAndAcceptsTheLastAllowedEntry() {
        SessionHarness().useForShutdownTest { harness ->
            val entries = mutableListOf<Int>()
            repeat(2) { index -> check(harness.workerDispatcher.tryDispatch { entries += index }) }
            assertFailsWith<IllegalStateException> { harness.drainWorkerTasks(limit = 1) }
            assertEquals(listOf(0), entries)
            harness.drainWorkerTasks(limit = 1)
            assertEquals(listOf(0, 1), entries)
        }
    }

    @Test
    fun immediateDrainChecksOnlyEligibleWorkAndHonorsThePredicate() {
        SessionHarness().useForShutdownTest { harness ->
            val entries = mutableListOf<Int>()
            repeat(2) { index -> check(harness.workerDispatcher.tryDispatch { entries += index }) }
            check(harness.delayedEntryScheduler.trySchedule({ entries += 2 }, 1L))

            harness.driveImmediateWork(limit = 0, includeWorker = false)
            assertFailsWith<IllegalStateException> { harness.driveImmediateWork(limit = 1) }
            assertEquals(listOf(0), entries)
            harness.driveImmediateWork(limit = 0, until = { entries.size == 1 })
            harness.driveImmediateWork(limit = 1)
            assertEquals(listOf(0, 1), entries)
            assertFailsWith<IllegalStateException> { harness.driveImmediateWork(limit = 0, until = { false }) }
            checkNotNull(harness.enterNextDelayedEntry()).awaitSuccessfulCompletion()
            assertEquals(listOf(0, 1, 2), entries)
        }
    }
}
