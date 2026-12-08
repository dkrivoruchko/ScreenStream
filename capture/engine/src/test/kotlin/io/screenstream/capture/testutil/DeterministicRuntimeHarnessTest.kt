package io.screenstream.capture.testutil

import java.lang.management.ManagementFactory
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class DeterministicRuntimeHarnessTest {
    // Verification: TST-01
    @Test
    fun dispatcherHoldsAcceptedTaskUntilExplicitEntryOnDedicatedWorker() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val caller = Thread.currentThread()
            val enteredThread = AtomicReference<Thread?>()
            val ran = AtomicReference(false)

            assertTrue(
                dispatcher.tryDispatch {
                    enteredThread.set(Thread.currentThread())
                    ran.set(true)
                },
            )
            assertFalse(ran.get())
            assertEquals(1, dispatcher.pendingCount())

            val handle = dispatcher.enterNext() ?: error("accepted task was not retained")
            assertTrue(handle.awaitEntered())
            val workerThread = checkNotNull(handle.enteredThread)
            assertNotSame(caller, workerThread)
            handle.awaitSuccessfulCompletion()
            assertTrue(ran.get())
            assertSame(workerThread, enteredThread.get())
            assertEquals(0, dispatcher.pendingCount())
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
            assertEquals(2, dispatcher.pendingCount())
            assertTrue(entries.isEmpty())

            val firstHandle = checkNotNull(dispatcher.enterNext())
            assertSame(first, firstHandle.task)
            firstHandle.awaitSuccessfulCompletion()
            assertEquals(listOf("first"), entries.toList())

            val secondHandle = checkNotNull(dispatcher.enterNext())
            assertSame(second, secondHandle.task)
            secondHandle.awaitSuccessfulCompletion()
            assertEquals(listOf("first", "second"), entries.toList())
            assertNull(dispatcher.enterNext())
        }
    }

    // Verification: TST-01
    @Test
    fun delayedSchedulerRetainsUnenteredTaskWhileAnotherTaskRuns() {
        ManualDelayedEntryScheduler().use { scheduler ->
            var neverEntered = false
            assertTrue(scheduler.trySchedule({ neverEntered = true }, 7L))
            val retained = scheduler.scheduledTasks().single()
            assertFalse(neverEntered)
            assertEquals(7L, retained.delayNanos)
            assertEquals(ScheduledTaskState.Accepted, retained.state)
            assertFalse(retained.completed)
            assertEquals(1, scheduler.pendingCount())

            // Enter the second task by identity and keep the first accepted task unentered throughout.
            var enteredLater = false
            assertTrue(scheduler.trySchedule({ enteredLater = true }, 11L))
            val later = scheduler.scheduledTasks().last()
            assertTrue(scheduler.enter(later))
            later.awaitSuccessfulCompletion()
            assertTrue(enteredLater)
            assertFalse(neverEntered)
            assertEquals(ScheduledTaskState.Accepted, retained.state)
            assertFalse(retained.completed)
            assertEquals(1, scheduler.pendingCount())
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
        val firstDelayNanos = 11L
        val secondDelayNanos = 7L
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
                firstSubmission = { assertTrue(scheduler.trySchedule(first, firstDelayNanos)) },
                contenderSubmissions = {
                    assertFalse(scheduler.trySchedule(rejected, 0L))
                    val thrown = assertFailsWith<IllegalArgumentException> { scheduler.trySchedule(throwing, 1L) }
                    assertSame(failure, thrown)
                    assertTrue(scheduler.trySchedule(second, secondDelayNanos))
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
            assertEquals(2, retained.size)
            assertEquals(2, scheduler.pendingCount())
            val (firstHandle, secondHandle) = retained
            assertSame(first, firstHandle.task)
            assertEquals(firstDelayNanos, firstHandle.delayNanos)
            assertSame(second, secondHandle.task)
            assertEquals(secondDelayNanos, secondHandle.delayNanos)
            assertTrue(entries.isEmpty())

            assertTrue(scheduler.enter(firstHandle))
            firstHandle.awaitSuccessfulCompletion()
            assertEquals(listOf("first"), entries.toList())

            assertTrue(scheduler.enter(secondHandle))
            secondHandle.awaitSuccessfulCompletion()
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
            assertTrue(handle.awaitEntered())
            assertSame(failure, handle.awaitCompletion())
            try {
                handle.awaitSuccessfulCompletion()
                error("successful completion did not propagate worker failure")
            } catch (actual: AssertionError) {
                assertSame(failure, actual)
            }
        }

        ManualDelayedEntryScheduler().use { scheduler ->
            val failure = AssertionError("delayed worker failure")
            assertTrue(scheduler.trySchedule({ throw failure }, 11L))
            val handle = scheduler.scheduledTasks().single()
            assertEquals(ScheduledTaskState.Accepted, handle.state)
            assertFalse(handle.completed)

            assertTrue(scheduler.enter(handle))
            assertSame(failure, handle.awaitCompletion())
            assertEquals(ScheduledTaskState.Failed, handle.state)
            assertTrue(handle.completed)
            val thrown = assertFailsWith<AssertionError> { handle.awaitSuccessfulCompletion() }
            assertSame(failure, thrown)
        }
    }

    // Verification: TST-01
    @Test
    fun clockCanBeSetAndAdvancedWithoutWallClockReads() {
        val clock = MutableElapsedRealtimeClock(12L)
        assertEquals(12L, clock.nowNanos())
        assertEquals(20L, clock.advanceBy(8L))
        clock.setNanos(-4L)
        assertEquals(-4L, clock.nowNanos())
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
