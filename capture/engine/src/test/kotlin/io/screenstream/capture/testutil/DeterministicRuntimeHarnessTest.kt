package io.screenstream.capture.testutil

import java.lang.management.ManagementFactory
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class DeterministicRuntimeHarnessTest {
    // Verification: TST-01
    @Test
    fun dispatcherHoldsAcceptedTaskUntilExplicitEntry() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val ran = AtomicBoolean(false)

            assertTrue(dispatcher.tryDispatch { ran.set(true) })
            assertFalse(ran.get())

            val handle = dispatcher.enterNext() ?: error("accepted task was not retained")
            handle.awaitSuccessfulCompletion()
            assertTrue(ran.get())
        }
    }

    // Verification: TST-01
    @Test
    fun dispatcherRecordsCompetingSubmissionsInScriptOrder() {
        val entries = ConcurrentLinkedQueue<String>()
        val first = Runnable { entries.add("first") }
        val rejected = Runnable { entries.add("rejected") }
        val throwing = Runnable { entries.add("throwing") }
        val second = Runnable { entries.add("second") }
        val failure = IllegalStateException("dispatch failure")
        val competition = CompetingSubmissions(first)

        val dispatcher = ControlledNonInlineDispatcher(
            initialOutcome = DispatchOutcome.Reject,
            afterOutcomeSelected = competition::afterOutcomeSelected,
        )
        competition.useHarness(dispatcher) {
            dispatcher.enqueue(DispatchOutcome.Accept)
            dispatcher.enqueueReject()
            dispatcher.enqueueThrow(failure)
            dispatcher.enqueue(DispatchOutcome.Accept)

            competition.run(
                firstSubmission = { assertTrue(dispatcher.tryDispatch(first)) },
            ) {
                assertFalse(dispatcher.tryDispatch(rejected))
                val thrown = assertFailsWith<IllegalStateException> { dispatcher.tryDispatch(throwing) }
                assertSame(failure, thrown)
                assertTrue(dispatcher.tryDispatch(second))
            }

            assertEquals(
                listOf(
                    DispatchAttemptKind.Accepted,
                    DispatchAttemptKind.Rejected,
                    DispatchAttemptKind.Thrown,
                    DispatchAttemptKind.Accepted,
                ),
                dispatcher.submissions().map { it.kind },
            )
            assertTrue(entries.isEmpty())

            checkNotNull(dispatcher.enterNext()).awaitSuccessfulCompletion()
            assertEquals(listOf("first"), entries.toList())

            checkNotNull(dispatcher.enterNext()).awaitSuccessfulCompletion()
            assertEquals(listOf("first", "second"), entries.toList())
            assertNull(dispatcher.enterNext())
        }
    }

    // Verification: TST-01
    @Test
    fun delayedSchedulerRetainsUnenteredTaskWhileAnotherTaskRuns() {
        ManualDelayedEntryScheduler().use { scheduler ->
            val firstRan = AtomicBoolean(false)
            assertTrue(scheduler.trySchedule({ firstRan.set(true) }, 7L))
            assertFalse(firstRan.get())

            val secondRan = AtomicBoolean(false)
            assertTrue(scheduler.trySchedule({ secondRan.set(true) }, 11L))
            val (first, later) = scheduler.scheduledTasks()
            assertFalse(secondRan.get())
            assertTrue(scheduler.enter(later))
            later.awaitSuccessfulCompletion()
            assertTrue(secondRan.get())
            assertFalse(firstRan.get())

            assertTrue(scheduler.enter(first))
            first.awaitSuccessfulCompletion()
            assertTrue(firstRan.get())
        }
    }

    // Verification: TST-01
    @Test
    fun delayedSchedulerRecordsCompetingSubmissionsInScriptOrder() {
        val entries = ConcurrentLinkedQueue<String>()
        val first = Runnable { entries.add("first") }
        val rejected = Runnable { entries.add("rejected") }
        val throwing = Runnable { entries.add("throwing") }
        val second = Runnable { entries.add("second") }
        val failure = IllegalArgumentException("schedule failure")
        val competition = CompetingSubmissions(first)

        val scheduler = ManualDelayedEntryScheduler(
            initialOutcome = ScheduleOutcome.Reject,
            afterOutcomeSelected = competition::afterOutcomeSelected,
        )
        competition.useHarness(scheduler) {
            scheduler.enqueue(ScheduleOutcome.Accept)
            scheduler.enqueueReject()
            scheduler.enqueueThrow(failure)
            scheduler.enqueue(ScheduleOutcome.Accept)

            competition.run(
                firstSubmission = { assertTrue(scheduler.trySchedule(first, 11L)) },
                contenderSubmissions = {
                    assertFalse(scheduler.trySchedule(rejected, 0L))
                    val thrown = assertFailsWith<IllegalArgumentException> { scheduler.trySchedule(throwing, 1L) }
                    assertSame(failure, thrown)
                    assertTrue(scheduler.trySchedule(second, 7L))
                },
            )

            assertEquals(
                listOf(
                    ScheduleAttemptKind.Accepted,
                    ScheduleAttemptKind.Rejected,
                    ScheduleAttemptKind.Thrown,
                    ScheduleAttemptKind.Accepted,
                ),
                scheduler.submissions().map { it.kind },
            )
            val retained = scheduler.scheduledTasks()
            assertTrue(entries.isEmpty())

            val firstHandle = retained.first()
            assertTrue(scheduler.enter(firstHandle))
            firstHandle.awaitSuccessfulCompletion()
            assertEquals(listOf("first"), entries.toList())

            // Try every remaining handle so any rejected or throwing task that runs appears in the final entries.
            for (handle in retained.drop(1)) {
                if (scheduler.enter(handle)) handle.awaitSuccessfulCompletion()
            }
            assertEquals(listOf("first", "second"), entries.toList())
        }
    }

    // Verification: TST-01
    @Test
    fun completionWaitPreservesExactTaskThrowable() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val failure = AssertionError("worker failure")
            assertTrue(dispatcher.tryDispatch { throw failure })
            val handle = dispatcher.enterNext() ?: error("accepted task was not retained")
            assertSame(failure, handle.awaitCompletion())
            assertSame(failure, assertFailsWith<AssertionError> { handle.awaitSuccessfulCompletion() })
        }

        ManualDelayedEntryScheduler().use { scheduler ->
            val failure = AssertionError("delayed worker failure")
            assertTrue(scheduler.trySchedule({ throw failure }, 11L))
            val handle = scheduler.scheduledTasks().first()

            assertTrue(scheduler.enter(handle))
            assertSame(failure, handle.awaitCompletion())
            assertSame(failure, assertFailsWith<AssertionError> { handle.awaitSuccessfulCompletion() })
        }
    }

    // Verification: TST-01
    @Test
    fun dispatcherRecordsFatalSubmissionWithoutRetainingTheTask() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val failure = AssertionError("fatal dispatch failure")
            dispatcher.enqueueThrow(failure)

            assertSame(failure, assertFailsWith<AssertionError> {
                dispatcher.tryDispatch { error("The rejected task entered") }
            })
            assertEquals(listOf(DispatchAttemptKind.Thrown), dispatcher.submissions().map { it.kind })
            assertNull(dispatcher.enterNext())
        }
    }

    private class CompetingSubmissions(private val firstTask: Runnable) {
        private val firstSelected = CountDownLatch(1)
        private val releaseFirst = CountDownLatch(1)
        private val submitters = ArrayList<Thread>(2)

        fun afterOutcomeSelected(task: Runnable) {
            if (task === firstTask) {
                firstSelected.countDown()
                check(releaseFirst.await(TIMEOUT_SECONDS * 2, TimeUnit.SECONDS)) { "First submission was not released" }
            }
        }

        fun useHarness(harness: AutoCloseable, verify: () -> Unit) {
            AutoCloseable {
                for (submitter in submitters) {
                    submitter.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS))
                }
                // Closing also acquires the submission monitor.
                check(submitters.none { it.isAlive }) { "Submission threads did not finish" }
                harness.close()
            }.use { verify() }
        }

        fun run(firstSubmission: () -> Unit, contenderSubmissions: () -> Unit) {
            val firstResult = FutureTask { firstSubmission() }
            val contenderResult = FutureTask { contenderSubmissions() }
            val first = Thread(firstResult, "Harness-first-submission").apply { isDaemon = true }
            val contender = Thread(contenderResult, "Harness-competing-submission").apply { isDaemon = true }
            submitters += first
            submitters += contender

            try {
                first.start()
                check(firstSelected.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) { "First submission did not select an outcome" }
                contender.start()
                awaitContender(first, contender, contenderResult)
            } finally {
                releaseFirst.countDown()
            }

            firstResult.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            contenderResult.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        }

        private fun awaitContender(first: Thread, contender: Thread, result: FutureTask<Unit>) {
            val threadBean = ManagementFactory.getThreadMXBean()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS)
            // The contender either reaches the held monitor or finishes through a gap before the first attempt commits.
            while (!result.isDone) {
                if (contender.state == Thread.State.BLOCKED) {
                    val info = threadBean.getThreadInfo(contender.id)
                    if ((info?.threadState == Thread.State.BLOCKED) && (info.lockOwnerId == first.id)) return
                }
                check(System.nanoTime() - deadline < 0L) { "Competing submission did not reach the held attempt" }
                Thread.yield()
            }
        }

        private companion object {
            private const val TIMEOUT_SECONDS = 5L
        }
    }
}
