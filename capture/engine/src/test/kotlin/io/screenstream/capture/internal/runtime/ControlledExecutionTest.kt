package io.screenstream.capture.internal.runtime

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
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class ControlledExecutionTest {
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

    @Test
    fun heldWorkerDoesNotBlockIndependentEntryOrPrematurelySignalCompletion() {
        ControlledNonInlineDispatcher(workerThreadCount = 2).use { dispatcher ->
            val release = CountDownLatch(1)
            val successorRan = AtomicBoolean()
            assertTrue(dispatcher.tryDispatch { check(release.await(10L, TimeUnit.SECONDS)) })
            assertTrue(dispatcher.tryDispatch { successorRan.set(true) })
            val held = checkNotNull(dispatcher.enterNext())
            try {
                assertTrue(held.awaitEntered())
                checkNotNull(dispatcher.enterNext()).awaitSuccessfulCompletion()
                assertTrue(successorRan.get())
                assertFalse(held.completed)
            } finally {
                release.countDown()
            }
            held.awaitSuccessfulCompletion()
            assertEquals(TaskState.Completed, held.state)
        }
    }

    @Test
    fun dispatcherRecordsCompetingSubmissionsInScriptOrder() {
        val failure = IllegalStateException("dispatch failure")
        val competition = CompetingSubmissions(failure)

        val dispatcher = ControlledNonInlineDispatcher(
            initialOutcome = DispatchOutcome.Reject,
            afterOutcomeSelected = competition::afterOutcomeSelected,
        )
        competition.useHarness(dispatcher) {
            competition.script.forEach(dispatcher::enqueue)
            competition.submit { task, _ -> dispatcher.tryDispatch(task) }
            assertEquals(competition.script, dispatcher.outcomes())
            assertTrue(competition.entries.isEmpty())

            checkNotNull(dispatcher.enterNext()).awaitSuccessfulCompletion()
            assertEquals(listOf("first"), competition.entries.toList())

            checkNotNull(dispatcher.enterNext()).awaitSuccessfulCompletion()
            assertEquals(listOf("first", "second"), competition.entries.toList())
            assertNull(dispatcher.enterNext())
        }
    }

    @Test
    fun delayedSchedulerRetainsUnenteredTaskWhileAnotherTaskRuns() {
        ManualDelayedEntryScheduler().use { scheduler ->
            val firstRan = AtomicBoolean(false)
            assertTrue(scheduler.trySchedule({ firstRan.set(true) }, 7L))
            assertFalse(firstRan.get())

            val secondRan = AtomicBoolean(false)
            assertTrue(scheduler.trySchedule({ secondRan.set(true) }, 11L))
            val (first, later) = scheduler.scheduledTasks()
            assertEquals(7L, first.delayNanos)
            assertEquals(11L, later.delayNanos)
            ManualDelayedEntryScheduler().use { other -> assertFalse(other.enter(first)) }
            assertFalse(secondRan.get())
            assertTrue(scheduler.enter(later))
            later.awaitSuccessfulCompletion()
            assertFalse(scheduler.enter(later))
            assertEquals(TaskState.Completed, later.state)
            assertTrue(secondRan.get())
            assertFalse(firstRan.get())

            assertTrue(scheduler.enter(first))
            first.awaitSuccessfulCompletion()
            assertTrue(firstRan.get())
        }
    }

    @Test
    fun delayedSchedulerRecordsCompetingSubmissionsInScriptOrder() {
        val failure = IllegalArgumentException("schedule failure")
        val competition = CompetingSubmissions(failure)

        val scheduler = ManualDelayedEntryScheduler(
            initialOutcome = DispatchOutcome.Reject,
            afterOutcomeSelected = competition::afterOutcomeSelected,
        )
        competition.useHarness(scheduler) {
            competition.script.forEach(scheduler::enqueue)
            competition.submit(scheduler::trySchedule)
            assertEquals(competition.script, scheduler.outcomes())
            val retained = scheduler.scheduledTasks()
            assertEquals(listOf(11L, 7L), retained.map { it.delayNanos })
            assertTrue(competition.entries.isEmpty())

            val firstHandle = retained.first()
            assertTrue(scheduler.enter(firstHandle))
            firstHandle.awaitSuccessfulCompletion()
            assertEquals(listOf("first"), competition.entries.toList())

            val secondHandle = retained.last()
            assertTrue(scheduler.enter(secondHandle))
            secondHandle.awaitSuccessfulCompletion()
            assertEquals(listOf("first", "second"), competition.entries.toList())
        }
    }

    @Test
    fun dispatcherCompletionPreservesTheOriginalTaskFailure() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val failure = AssertionError("worker failure")
            assertTrue(dispatcher.tryDispatch { throw failure })
            val handle = dispatcher.enterNext() ?: error("accepted task was not retained")
            assertSame(failure, handle.awaitCompletion())
            assertEquals(TaskState.Failed, handle.state)
            assertSame(failure, assertFailsWith<AssertionError> { handle.awaitSuccessfulCompletion() })
        }
    }

    @Test
    fun timerCompletionPreservesTheOriginalTaskFailure() {
        ManualDelayedEntryScheduler().use { scheduler ->
            val failure = AssertionError("delayed worker failure")
            assertTrue(scheduler.trySchedule({ throw failure }, 11L))
            val handle = scheduler.scheduledTasks().single()

            assertTrue(scheduler.enter(handle))
            assertSame(failure, handle.awaitCompletion())
            assertEquals(TaskState.Failed, handle.state)
            assertSame(failure, assertFailsWith<AssertionError> { handle.awaitSuccessfulCompletion() })
        }
    }

    @Test
    fun dispatcherRecordsFatalSubmissionWithoutRetainingTheTask() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val failure = AssertionError("fatal dispatch failure")
            dispatcher.enqueueThrow(failure)

            assertSame(failure, assertFailsWith<AssertionError> {
                dispatcher.tryDispatch { error("The rejected task entered") }
            })
            assertSame(failure, assertIs<DispatchOutcome.Throw>(dispatcher.outcomes().single()).failure)
            assertNull(dispatcher.enterNext())
        }
    }

    private class CompetingSubmissions(private val failure: Exception) {
        val entries = ConcurrentLinkedQueue<String>()
        val script = listOf(DispatchOutcome.Accept, DispatchOutcome.Reject, DispatchOutcome.Throw(failure), DispatchOutcome.Accept)
        private val firstTask = Runnable { entries.add("first") }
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
            harness.use {
                AutoCloseable {
                    releaseFirst.countDown()
                    for (submitter in submitters) {
                        submitter.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS))
                    }
                    check(submitters.none { it.isAlive }) { "Submission threads did not finish" }
                }.use { verify() }
            }
        }

        fun submit(attempt: (Runnable, Long) -> Boolean) {
            val firstResult = FutureTask<Unit> { assertTrue(attempt(firstTask, 11L)) }
            val contenderResult = FutureTask<Unit> {
                assertFalse(attempt(Runnable { entries.add("rejected") }, 0L))
                val thrown = assertFailsWith<Exception> { attempt(Runnable { entries.add("throwing") }, 1L) }
                assertSame(failure, thrown)
                assertTrue(attempt(Runnable { entries.add("second") }, 7L))
            }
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
                    val info = threadBean.getThreadInfo(contender.threadId())
                    if ((info?.threadState == Thread.State.BLOCKED) && (info.lockOwnerId == first.threadId())) return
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
