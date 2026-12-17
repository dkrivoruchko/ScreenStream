package io.screenstream.core.manager

import android.os.Looper
import android.os.SystemClock
import io.screenstream.core.StreamingModuleManager.State
import io.screenstream.core.module.StreamingModule.CaptureAttemptId
import io.screenstream.core.module.StreamingModule.InstanceId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
internal class StreamingModuleCommandTest : ManagerTestHost() {
    @Test
    fun runningControllerReceivesImmediateStopAndQueuedRecoveryOnMain() = assertRouting(unresponsive = false)

    @Test
    fun unresponsiveControllerReceivesImmediateStopAndQueuedRecoveryOnMain() = assertRouting(unresponsive = true)

    private fun assertRouting(unresponsive: Boolean): Unit = runBlocking {
        val controller = open()
        if (unresponsive) {
            advanceClock(3001)
            assertEquals(State.Unresponsive(controller.instanceId, IDLE), manager.state.value)
        } else {
            assertEquals(State.Running(controller.instanceId, IDLE), manager.state.value)
        }
        val id = controller.instanceId
        val stale = InstanceId(id.moduleId)
        val wrongModule = id.copy(moduleId = second.id)
        val mainThread = Thread.currentThread()
        val recoveryThreads = mutableListOf<Thread>()
        controller.onRecovery = { recoveryThreads.add(Thread.currentThread()) }
        val token = Uuid.random()
        withTimeout(5.seconds) {
            withContext(Dispatchers.Default) {
                manager.requestRecovery(stale, Uuid.random())
                manager.requestRecovery(wrongModule, Uuid.random())
                manager.requestRecovery(id.copy(), token)
            }
        }
        manager.requestStreamStop(CaptureAttemptId(stale))
        manager.requestStreamStop(CaptureAttemptId(wrongModule), fromNotification = true)
        assertTrue(controller.commands.isEmpty())

        // A notification can precede its corresponding capture status.
        val attempt = CaptureAttemptId(id)
        manager.requestStreamStop(attempt)
        assertEquals(listOf<Command>(Command.Stop(attempt, false)), controller.commands)
        manager.requestStreamStop(attempt, true)
        val stops = listOf<Command>(Command.Stop(attempt, false), Command.Stop(attempt, true))
        assertEquals(stops, controller.commands)
        scheduler.runCurrent()
        assertEquals(stops + Command.Recover(token), controller.commands)
        assertEquals(listOf(mainThread), recoveryThreads)
        assertTrue(controller.handle.isAdmitted())
    }

    @Test
    fun notificationStopReachesNewAttemptWhileStatusStillNamesPreviousAttempt() {
        val controller = open()
        val previous = CaptureAttemptId(controller.instanceId)
        val status = IDLE.copy(captureAttempt = previous)
        controller.handle.reportStatus(status, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(State.Running(controller.instanceId, status), manager.state.value)

        val next = CaptureAttemptId(controller.instanceId)
        StreamingModuleActionReceiver.stopAction(app, next).send()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf<Command>(Command.Stop(next, true)), controller.commands)
    }

    @Test
    fun recoveryChecksEligibilityAtDispatchAcrossFirstStatus() {
        val controller = open(reportIdle = false)
        val id = controller.instanceId
        val rejectedToken = Uuid.random()
        val deliveredToken = Uuid.random()
        val statesAtRecovery = mutableListOf<State>()
        controller.onRecovery = { statesAtRecovery.add(manager.state.value) }

        // Applying the status queues the opening continuation behind the first recovery and the probe.
        controller.handle.reportStatus(IDLE, SystemClock.uptimeMillis())
        manager.requestRecovery(id, rejectedToken)
        val probe = testScope.async {
            val state = manager.state.value
            manager.requestStreamStop(CaptureAttemptId(id))
            manager.requestRecovery(id, deliveredToken)
            state
        }
        assertEquals(State.Opening, awaitCheckpoint(probe, "command issue during opening"))
        val running = State.Running(id, IDLE)
        assertEquals(running, manager.state.value)
        assertEquals(listOf<Command>(Command.Recover(deliveredToken)), controller.commands)
        assertEquals(listOf<State>(running), statesAtRecovery)
    }

    @Test
    fun pendingRecoveryAndImmediateStopAreRejectedBeforeFailurePublication() {
        val controller = open()
        val id = controller.instanceId
        manager.requestRecovery(id, Uuid.random())
        controller.handle.reportTerminalFailure(123)
        assertFalse(controller.handle.isAdmitted())
        assertEquals(State.Running(id, IDLE), manager.state.value)
        manager.requestStreamStop(CaptureAttemptId(id))
        manager.requestRecovery(id, Uuid.random())
        scheduler.runCurrent()
        assertEquals(State.Failed(id, 123), manager.state.value)
        assertTrue(controller.commands.isEmpty())
        manager.requestStreamStop(CaptureAttemptId(id))
        manager.requestRecovery(id, Uuid.random())
        scheduler.runCurrent()
        assertTrue(controller.commands.isEmpty())
    }

    @Test
    fun queuedRecoveryAndLaterCommandsCannotCrossExit() {
        val controller = open()
        val id = controller.instanceId
        manager.requestRecovery(id, Uuid.random())
        assertTrue(manager.exit())
        manager.requestStreamStop(CaptureAttemptId(id))
        manager.requestRecovery(id, Uuid.random())
        scheduler.runCurrent()
        assertEquals(State.Closing, manager.state.value)
        assertTrue(controller.commands.isEmpty())

        destroyServiceAndReleaseCleanup(controller)
        awaitClosed()
        manager.requestStreamStop(CaptureAttemptId(id))
        manager.requestRecovery(id, Uuid.random())
        scheduler.runCurrent()
        assertTrue(controller.commands.isEmpty())
        assertEquals(State.Closed, manager.state.value)
    }

    @Test
    fun throwingCommandsPreserveAdmissionAndLaterCommandsStillRoute() {
        val controller = open()
        val running = State.Running(controller.instanceId, IDLE)
        val attempt = CaptureAttemptId(controller.instanceId)
        val token = Uuid.random()
        var failedCalls = 0
        val fail: () -> Unit = {
            failedCalls++
            throw IllegalStateException("command")
        }
        val commandThread = Thread.currentThread()
        val previousHandler = commandThread.uncaughtExceptionHandler
        val uncaught = mutableListOf<Throwable>()
        commandThread.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, failure -> uncaught.add(failure) }
        try {
            controller.onStopRequest = fail
            controller.onRecovery = fail
            manager.requestStreamStop(attempt, true)
            assertEquals(1, failedCalls)
            assertEquals(running, manager.state.value)
            assertTrue(controller.handle.isAdmitted())
            manager.requestRecovery(controller.instanceId, token)
            scheduler.runCurrent()
            assertTrue(uncaught.isEmpty(), "Unexpected uncaught command failures: $uncaught")
            assertEquals(2, failedCalls)
            assertEquals(running, manager.state.value)
            assertTrue(controller.handle.isAdmitted())
            controller.onStopRequest = {}
            controller.onRecovery = {}
            manager.requestStreamStop(attempt, true)
            manager.requestRecovery(controller.instanceId, token)
            assertEquals(listOf<Command>(Command.Stop(attempt, true)), controller.commands)
            scheduler.runCurrent()
            assertTrue(uncaught.isEmpty(), "Unexpected uncaught command failures: $uncaught")
            assertEquals(listOf(Command.Stop(attempt, true), Command.Recover(token)), controller.commands)
            assertEquals(running, manager.state.value)
            assertTrue(controller.handle.isAdmitted())
        } finally {
            commandThread.uncaughtExceptionHandler = previousHandler
        }
    }
}
