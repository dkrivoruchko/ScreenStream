package io.screenstream.capture.internal.runtime

import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

internal class SerialTaskSlotTest {
    @Test
    fun earlyEntryCannotRunTheBodyWhenDispatchReturnsFalse() {
        assertEarlyEntryRejected(dispatchFailure = null)
    }

    @Test
    fun dispatchExceptionRejectsEarlyEntryWithItsOriginalCause() {
        assertEarlyEntryRejected(dispatchFailure = IllegalStateException("dispatch failed after wrapper entry"))
    }

    @Test
    fun fatalDispatchWakesWaitingWrapperAndLeavesSlotReusable() {
        assertEarlyEntryRejected(dispatchFailure = AssertionError("fatal dispatch after wrapper entry"))
    }

    @Test
    fun unresolvedAcceptanceHoldsSlotAndDefersEarlyWrapper() {
        val wrapperWaiting = CountDownLatch(1)
        val allowAcceptance = CountDownLatch(1)
        lateinit var wrapper: WorkerCall<Unit>
        val bodyEntries = AtomicInteger()
        val releaseCalls = AtomicInteger()
        val slot = SerialTaskSlot { task ->
            wrapper = WorkerCall("Early slot entry", task::run)
            wrapper.awaitPending()
            wrapperWaiting.countDown()
            check(allowAcceptance.await(THREAD_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
                "The pending dispatch was not released"
            }
            true
        }
        val submission = WorkerCall("Pending slot submission") {
            slot.trySubmit(task = bodyEntries::incrementAndGet, afterSlotReleased = releaseCalls::incrementAndGet)
        }

        try {
            assertTrue(wrapperWaiting.await(THREAD_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS))
            assertSame(
                SerialTaskSlot.Submission.Occupied,
                slot.trySubmit(task = { fail("A successor entered before the first dispatch was accepted") }),
            )
            assertEquals(0, bodyEntries.get())
            assertEquals(0, releaseCalls.get())
        } finally {
            allowAcceptance.countDown()
        }

        assertSame(SerialTaskSlot.Submission.Accepted, submission.awaitResult())
        wrapper.awaitResult()
        assertEquals(1, bodyEntries.get())
        assertEquals(1, releaseCalls.get())
    }

    @Test
    fun acceptedTaskHoldsSlotUntilBodyReturnsAndThenReleaseHookCanSubmit() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val slot = SerialTaskSlot(dispatcher)
            val bodyEntered = CountDownLatch(1)
            val mayReturn = CountDownLatch(1)
            val releaseCount = AtomicInteger()
            val successorRan = AtomicBoolean()
            val successorSubmission = AtomicReference<SerialTaskSlot.Submission>()

            assertSame(
                SerialTaskSlot.Submission.Accepted,
                slot.trySubmit(
                    task = {
                        bodyEntered.countDown()
                        check(mayReturn.await(5L, TimeUnit.SECONDS)) { "The held slot body was not released" }
                    },
                ) {
                    releaseCount.incrementAndGet()
                    successorSubmission.set(slot.trySubmit(task = { successorRan.set(true) }))
                },
            )
            try {
                assertSame(
                    SerialTaskSlot.Submission.Occupied,
                    slot.trySubmit(task = { fail("A successor entered before the held task") }),
                )
                assertEquals(1L, bodyEntered.count)
                assertEquals(0, releaseCount.get())

                val held = checkNotNull(dispatcher.enterNext())
                assertTrue(bodyEntered.await(5L, TimeUnit.SECONDS))
                assertSame(
                    SerialTaskSlot.Submission.Occupied,
                    slot.trySubmit(task = { fail("A successor entered while the body was held") }),
                )
                assertEquals(0, releaseCount.get())

                mayReturn.countDown()
                held.awaitSuccessfulCompletion()
                assertEquals(1, releaseCount.get())
                assertSame(SerialTaskSlot.Submission.Accepted, successorSubmission.get())
                checkNotNull(dispatcher.enterNext()).awaitSuccessfulCompletion()
                assertTrue(successorRan.get())
            } finally {
                mayReturn.countDown()
            }
        }
    }

    @Test
    fun lateWrapperAfterDispatchThrowsCannotEnterOrDisplaceAnAcceptedSuccessor() {
        for (failure in listOf(IllegalStateException("dispatch"), AssertionError("fatal dispatch"))) {
            val exposed = ArrayDeque<Runnable>()
            var failDispatch = true
            val slot = SerialTaskSlot { task ->
                exposed.addLast(task)
                if (failDispatch) throw failure
                true
            }
            val events = mutableListOf<String>()
            val submit = { slot.trySubmit({ events += "stale" }, { events += "stale release" }) }
            if (failure is Exception) {
                assertSame(failure, assertIs<SerialTaskSlot.Submission.Rejected>(submit()).cause)
            } else {
                assertSame(failure, assertFailsWith<AssertionError> { submit() })
            }

            failDispatch = false
            assertSame(SerialTaskSlot.Submission.Accepted, slot.trySubmit({ events += "next" }, { events += "released" }))
            exposed.removeFirst().run()
            assertTrue(events.isEmpty())
            assertSame(SerialTaskSlot.Submission.Occupied, slot.trySubmit(task = { fail("Successor lost its slot") }))
            exposed.removeFirst().run()
            assertEquals(listOf("next", "released"), events)
        }
    }

    @Test
    fun releaseHookFailureCannotReclaimTheSlotFromItsSuccessor() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val failure = IllegalStateException("after release")
            val slot = SerialTaskSlot(dispatcher)
            val successorRan = AtomicBoolean()
            val accepted = slot.trySubmit(task = {}) {
                assertSame(SerialTaskSlot.Submission.Accepted, slot.trySubmit(task = { successorRan.set(true) }))
                throw failure
            }
            assertSame(SerialTaskSlot.Submission.Accepted, accepted)
            assertSame(failure, checkNotNull(dispatcher.enterNext()).awaitCompletion())
            assertSame(SerialTaskSlot.Submission.Occupied, slot.trySubmit(task = { fail("Slot was stolen") }))
            checkNotNull(dispatcher.enterNext()).awaitSuccessfulCompletion()
            assertTrue(successorRan.get())
        }
    }

    @Test
    fun interruptedEarlyEntryStillWaitsForAcceptanceAndRestoresInterruption() {
        val interrupted = AtomicBoolean()
        val releases = AtomicInteger()
        val entries = AtomicInteger()
        lateinit var wrapper: WorkerCall<Unit>
        val slot = SerialTaskSlot { task ->
            wrapper = WorkerCall("Interrupted early entry", task::run)
            wrapper.awaitPending()
            wrapper.interrupt()
            // Allow the wait to consume the interrupt before returning an acceptance decision.
            wrapper.awaitPending()
            assertEquals(0, entries.get())
            assertEquals(0, releases.get())
            true
        }
        val accepted = slot.trySubmit(
            task = {
                entries.incrementAndGet()
                interrupted.set(Thread.currentThread().isInterrupted)
            },
            afterSlotReleased = releases::incrementAndGet,
        )
        assertSame(SerialTaskSlot.Submission.Accepted, accepted)
        wrapper.awaitResult()
        assertEquals(1, entries.get())
        assertTrue(interrupted.get())
        assertEquals(1, releases.get())
    }

    @Test
    fun sameThreadReentrantEntryIsAContractViolationAndRunsNoTask() {
        assertReentryViolation { true }
        assertReentryViolation { false }
        val ordinaryFailure = IllegalStateException("ordinary dispatch failure after reentry")
        assertReentryViolation(ordinaryFailure) { throw ordinaryFailure }
        val fatalFailure = AssertionError("fatal dispatch failure after reentry")
        assertReentryViolation(fatalFailure) { throw fatalFailure }
    }

    private fun assertReentryViolation(
        dispatchFailure: Throwable? = null,
        outcomeAfterReentry: () -> Boolean,
    ) {
        val ran = AtomicBoolean()
        val released = AtomicBoolean()
        var dispatchInline = true
        ControlledNonInlineDispatcher().use { controlled ->
            val slot = SerialTaskSlot { task ->
                if (dispatchInline) {
                    task.run()
                    outcomeAfterReentry()
                } else {
                    controlled.tryDispatch(task)
                }
            }

            // A broken reentry guard could leave the submitter waiting for its own dispatch result.
            val submission = WorkerCall("Reentrant slot dispatch") {
                runCatching {
                    slot.trySubmit(task = { ran.set(true) }, afterSlotReleased = { released.set(true) })
                }.exceptionOrNull()
            }
            val thrown = submission.awaitResult()
            if (dispatchFailure is AssertionError) {
                assertSame(dispatchFailure, thrown)
            } else {
                assertIs<IllegalStateException>(thrown)
                assertNotSame(dispatchFailure, thrown)
            }
            assertFalse(ran.get())
            assertFalse(released.get())

            dispatchInline = false
            assertSame(SerialTaskSlot.Submission.Accepted, slot.trySubmit(task = { ran.set(true) }))
            checkNotNull(controlled.enterNext()).awaitSuccessfulCompletion()
            assertTrue(ran.get())
        }
    }

    @Test
    fun taskExceptionOrErrorEscapesWithoutReleasingSlot() {
        assertThrowingTaskRetainsSlot(IllegalStateException("task failed"))
        assertThrowingTaskRetainsSlot(AssertionError("uncontained"))
    }

    private fun assertThrowingTaskRetainsSlot(failure: Throwable) {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val slot = SerialTaskSlot(dispatcher)
            val releaseCount = AtomicInteger(0)

            assertSame(
                SerialTaskSlot.Submission.Accepted,
                slot.trySubmit(task = { throw failure }, afterSlotReleased = releaseCount::incrementAndGet),
            )
            val accepted = dispatcher.enterNext() ?: error("accepted task was not retained")
            assertSame(failure, accepted.awaitCompletion())
            assertEquals(0, releaseCount.get())
            assertSame(
                SerialTaskSlot.Submission.Occupied,
                slot.trySubmit(task = { fail("successor entered after uncontained failure") }),
            )
        }
    }

    /** Lets the wrapper reach the acceptance wait before dispatch rejects or throws. The body must stay unentered. */
    private fun assertEarlyEntryRejected(dispatchFailure: Throwable?) {
        lateinit var wrapper: WorkerCall<Unit>
        lateinit var successor: Runnable
        var firstAttempt = true
        val slot = SerialTaskSlot { task ->
            if (firstAttempt) {
                firstAttempt = false
                // A faulty dispatcher exposes the wrapper even though it ultimately rejects the submission.
                wrapper = WorkerCall("Rejected early entry", task::run)
                wrapper.awaitPending()
                dispatchFailure?.let { throw it }
                false
            } else {
                successor = task
                true
            }
        }
        val rejectedBodyEntered = AtomicBoolean(false)
        val rejectedReleaseRan = AtomicBoolean(false)

        val submitRejected = {
            slot.trySubmit(
                task = { rejectedBodyEntered.set(true) },
                afterSlotReleased = { rejectedReleaseRan.set(true) },
            )
        }
        if ((dispatchFailure != null) && (dispatchFailure !is Exception)) {
            assertSame(dispatchFailure, assertFailsWith<AssertionError> { submitRejected() })
        } else {
            val rejected = assertIs<SerialTaskSlot.Submission.Rejected>(submitRejected())
            assertSame(dispatchFailure, rejected.cause)
        }
        wrapper.awaitResult()

        assertFalse(rejectedBodyEntered.get())
        assertFalse(rejectedReleaseRan.get())

        val successorEntered = AtomicBoolean(false)
        assertSame(
            SerialTaskSlot.Submission.Accepted,
            slot.trySubmit(task = { successorEntered.set(true) }),
        )
        WorkerCall("Accepted successor", successor::run).awaitResult()
        assertTrue(successorEntered.get())
    }

    private class WorkerCall<T>(name: String, call: () -> T) {
        private val result = FutureTask<T> { call() }
        private val thread = Thread(result, name).apply {
            isDaemon = true
            start()
        }

        fun interrupt() = thread.interrupt()

        // Use wait state only to arrange the schedule. The body and hook outcomes decide the test.
        fun awaitPending() {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(THREAD_TIMEOUT_MILLIS)
            while (thread.state != Thread.State.WAITING || thread.isInterrupted) {
                check(thread.isAlive) { "${thread.name} returned before dispatch resolved" }
                check(System.nanoTime() - deadline < 0L) { "${thread.name} did not await dispatch resolution" }
                Thread.yield()
            }
        }

        fun awaitResult(): T {
            try {
                thread.join(THREAD_TIMEOUT_MILLIS)
            } catch (failure: InterruptedException) {
                Thread.currentThread().interrupt()
                throw AssertionError("Interrupted while joining ${thread.name}", failure)
            }
            check(!thread.isAlive) { "${thread.name} did not finish" }
            return result.get()
        }
    }

    private companion object {
        private const val THREAD_TIMEOUT_MILLIS = 5_000L
    }
}
