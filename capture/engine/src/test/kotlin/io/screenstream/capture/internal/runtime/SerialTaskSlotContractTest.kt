package io.screenstream.capture.internal.runtime

import io.screenstream.capture.testutil.ControlledNonInlineDispatcher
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
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

internal class SerialTaskSlotContractTest {
    // Verification: RUN-01
    @Test
    fun enteredWrapperCannotRunBodyWhenDispatchLaterRejectsOrThrows() {
        exerciseEnteredWrapperRejection(dispatchFailure = null)
        exerciseEnteredWrapperRejection(dispatchFailure = IllegalStateException("dispatch failed after wrapper entry"))
    }

    // Verification: RUN-01
    @Test
    fun fatalDispatchWakesWaitingWrapperAndLeavesSlotReusable() {
        exerciseEnteredWrapperRejection(dispatchFailure = AssertionError("fatal dispatch after wrapper entry"))
    }

    // Verification: RUN-01
    @Test
    fun unresolvedAcceptanceHoldsSlotAndDefersEarlyWrapper() {
        val wrapperWaiting = CountDownLatch(1)
        val allowAcceptance = CountDownLatch(1)
        val wrapperResult = AtomicReference<FutureTask<Unit>>()
        val bodyEntries = AtomicInteger()
        val releaseCalls = AtomicInteger()
        val slot = SerialTaskSlot { task ->
            val result = FutureTask<Unit> { task.run() }
            wrapperResult.set(result)
            val worker = Thread(result, "SerialTaskSlot-Early-Wrapper").apply { isDaemon = true }
            worker.start()
            awaitWrapperPending(worker)
            wrapperWaiting.countDown()
            check(allowAcceptance.await(THREAD_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
                "The pending dispatch was not released"
            }
            true
        }
        val submission = FutureTask {
            slot.trySubmit(task = bodyEntries::incrementAndGet, afterSlotReleased = releaseCalls::incrementAndGet)
        }
        Thread(submission, "SerialTaskSlot-Submitting").apply { isDaemon = true }.start()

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

        assertSame(SerialTaskSlot.Submission.Accepted, submission.get(THREAD_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS))
        checkNotNull(wrapperResult.get()).get(THREAD_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        assertEquals(1, bodyEntries.get())
        assertEquals(1, releaseCalls.get())
    }

    // Verification: RUN-01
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
                assertFalse(bodyEntered.await(0L, TimeUnit.NANOSECONDS))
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

    // Verification: RUN-01
    @Test
    fun sameThreadReentrantEntryIsAContractViolationAndRunsNoTask() {
        exerciseReentryPrecedence { true }
        exerciseReentryPrecedence { false }
        val ordinaryFailure = IllegalStateException("ordinary dispatch failure after reentry")
        exerciseReentryPrecedence(ordinaryFailure) { throw ordinaryFailure }
        val fatalFailure = AssertionError("fatal dispatch failure after reentry")
        exerciseReentryPrecedence(fatalFailure) { throw fatalFailure }
    }

    private fun exerciseReentryPrecedence(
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

            val submitReentrant = {
                slot.trySubmit(task = { ran.set(true) }, afterSlotReleased = { released.set(true) })
            }
            if (dispatchFailure is AssertionError) {
                assertSame(dispatchFailure, assertFailsWith<AssertionError> { submitReentrant() })
            } else {
                val thrown = assertFailsWith<IllegalStateException> { submitReentrant() }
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

    // Verification: RUN-01
    @Test
    fun taskErrorEscapesWithoutReleasingSlot() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val slot = SerialTaskSlot(dispatcher)
            val failure = AssertionError("uncontained")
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
    private fun exerciseEnteredWrapperRejection(dispatchFailure: Throwable?) {
        val dispatcher = EnteredBeforeRejectingDispatcher(dispatchFailure)
        val slot = SerialTaskSlot(dispatcher)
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
            val rejected = submitRejected() as SerialTaskSlot.Submission.Rejected
            assertSame(dispatchFailure, rejected.cause)
        }
        dispatcher.awaitRejectedWrapperCompletion()

        assertFalse(rejectedBodyEntered.get())
        assertFalse(rejectedReleaseRan.get())

        val successorEntered = AtomicBoolean(false)
        assertSame(
            SerialTaskSlot.Submission.Accepted,
            slot.trySubmit(task = { successorEntered.set(true) }),
        )
        dispatcher.enterAcceptedAndAwaitCompletion()
        assertTrue(successorEntered.get())
    }

    private class EnteredBeforeRejectingDispatcher(
        private val dispatchFailure: Throwable?,
    ) : NonInlineDispatcher {
        private var dispatchCount = 0
        private var rejectedWrapperThread: Thread? = null
        private var acceptedTask: Runnable? = null
        private val rejectedWrapperFailure = AtomicReference<Throwable?>()
        private val acceptedTaskFailure = AtomicReference<Throwable?>()

        override fun tryDispatch(task: Runnable): Boolean {
            if (dispatchCount++ == 0) {
                val thread = Thread(
                    {
                        try {
                            task.run()
                        } catch (failure: Throwable) {
                            rejectedWrapperFailure.set(failure)
                        }
                    },
                    "SerialTaskSlot-Rejected-Wrapper",
                ).apply { isDaemon = true }
                rejectedWrapperThread = thread
                thread.start()
                awaitWrapperPending(thread)
                dispatchFailure?.let { throw it }
                return false
            }
            check(acceptedTask == null) { "Successor task was already retained" }
            acceptedTask = task
            return true
        }

        fun awaitRejectedWrapperCompletion() {
            boundedJoin(checkNotNull(rejectedWrapperThread), "rejected wrapper")
            rejectedWrapperFailure.get()?.let { throw it }
        }

        fun enterAcceptedAndAwaitCompletion() {
            val task = checkNotNull(acceptedTask)
            acceptedTask = null
            val thread = Thread({
                try {
                    task.run()
                } catch (failure: Throwable) {
                    acceptedTaskFailure.set(failure)
                }
            }, "SerialTaskSlot-Accepted-Successor").apply { isDaemon = true }
            thread.start()
            boundedJoin(thread, "accepted successor")
            acceptedTaskFailure.get()?.let { throw it }
        }

        private fun boundedJoin(thread: Thread, description: String) {
            try {
                thread.join(THREAD_TIMEOUT_MILLIS)
            } catch (failure: InterruptedException) {
                Thread.currentThread().interrupt()
                throw AssertionError("Interrupted while joining $description", failure)
            }
            if (thread.isAlive) throw AssertionError("$description did not complete before the bounded join expired")
        }
    }

    private companion object {
        private const val THREAD_TIMEOUT_MILLIS = 5_000L

        // Stage the early wrapper without inspecting its stack or using thread state as an outcome.
        private fun awaitWrapperPending(thread: Thread) {
            val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(THREAD_TIMEOUT_MILLIS)
            while (thread.state != Thread.State.WAITING) {
                check(thread.isAlive) { "Wrapper returned before dispatch resolution" }
                check(System.nanoTime() - deadlineNanos < 0L) { "Wrapper did not await dispatch resolution" }
                Thread.yield()
            }
        }
    }
}
