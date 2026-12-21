package io.screenstream.core.manager

import android.content.ComponentName
import android.os.Looper
import android.os.SystemClock
import io.screenstream.core.StreamingModuleManager.State
import io.screenstream.core.module.StreamingModule.CaptureAttemptId
import io.screenstream.core.module.StreamingModule.Status
import io.screenstream.core.module.StreamingModuleNotifications.ErrorContent
import io.screenstream.core.module.StreamingModuleNotifications.ForegroundAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
internal class StreamingModuleTransitionTest : ManagerTestHost() {
    @Test
    fun differentSelectionReplacesFailedInstanceAfterItsCleanup() {
        val old = open()
        old.handle.reportTerminalFailure(123)
        scheduler.runCurrent()
        assertEquals(State.Failed(old.instanceId, 123), manager.state.value)
        assertTrue(old.shutdownRequested.isCompleted)

        assertFalse(openInitialModule())
        manager.selectModule(second.id)
        assertEquals(State.Opening, manager.state.value)
        scheduler.runCurrent()
        assertFalse(old.cleanup.isCompleted)
        assertNull(takeNextStartIntent())

        destroyServiceAndReleaseCleanup(old)
        val replacement = deliver(awaitStartIntent())
        assertEquals(second.id, replacement.instanceId.moduleId)
        assertEquals(State.Running(replacement.instanceId, IDLE), manager.state.value)
        assertFalse(old.handle.isAdmitted())
    }

    @Test
    fun runningInstanceRestartsAfterCleanupAndIgnoresTheOriginalIdentity() {
        val original = open()
        val replacement = restartAfterCleanup(original)

        manager.restartModule(original.instanceId)
        manager.restartModule(replacement.instanceId.copy(moduleId = second.id))
        scheduler.runCurrent()
        assertEquals(State.Running(replacement.instanceId, IDLE), manager.state.value)
        assertTrue(replacement.handle.isAdmitted())
        assertFalse(replacement.shutdownRequested.isCompleted)
        assertNull(takeNextStartIntent())
    }

    @Test
    fun unresponsiveInstanceCanBeRestartedByItsExactIdentity() {
        val original = open()
        advanceClock(3001)
        assertEquals(State.Unresponsive(original.instanceId, IDLE), manager.state.value)

        restartAfterCleanup(original)
    }

    @Test
    fun unresponsiveInstanceCanSwitchButCannotReopenAutomatically() {
        val old = open()
        advanceClock(3001)
        assertEquals(State.Unresponsive(old.instanceId, IDLE), manager.state.value)
        assertFalse(openInitialModule())
        manager.selectModule(first.id)
        assertTrue(old.handle.isAdmitted())
        manager.selectModule(second.id)
        assertFalse(old.handle.isAdmitted())
        assertTrue(old.shutdownRequested.isCompleted)
        assertEquals(State.Opening, manager.state.value)
        scheduler.runCurrent()
        assertNull(takeNextStartIntent())
        destroyServiceAndReleaseCleanup(old)
        val replacement = deliver(awaitStartIntent())
        assertEquals(second.id, replacement.instanceId.moduleId)
        assertNotEquals(old.instanceId.uuid, replacement.instanceId.uuid)
        assertEquals(State.Running(replacement.instanceId, IDLE), manager.state.value)
    }

    @Test
    fun replacementRevokesOldHandleAndQueuedCommandsBeforeCleanupCompletes() {
        val competing = Descriptor("competing", 0)
        descriptors = listOf(first, second, competing)
        val old = open()
        assertTrue(old.handle.isAdmitted())
        notifications.errorUpdates.clear()
        old.handle.reportStatus(
            IDLE.copy(isStreaming = true, captureAttempt = CaptureAttemptId(old.instanceId), error = Status.Error.Visible(messageRes = android.R.string.cancel, offersRestart = false)),
            SystemClock.uptimeMillis(),
        )
        assertEquals(State.Running(old.instanceId, IDLE), manager.state.value)
        manager.requestRecovery(old.instanceId, Uuid.random())
        manager.selectModule(second.id)
        assertFalse(old.handle.isAdmitted())
        assertTrue(old.shutdownRequested.isCompleted)
        assertEquals(State.Opening, manager.state.value)
        manager.selectModule(competing.id)
        manager.restartModule(old.instanceId)
        assertFalse(openInitialModule())
        manager.requestStreamStop(CaptureAttemptId(old.instanceId))
        manager.requestRecovery(old.instanceId, Uuid.random())
        scheduler.runCurrent()
        assertEquals(State.Opening, manager.state.value)
        assertTrue(old.commands.isEmpty())
        assertNull(takeNextStartIntent())
        destroyServiceAndReleaseCleanup(old)
        val replacement = deliver(awaitStartIntent())
        assertEquals(second.id, replacement.instanceId.moduleId)
        assertTrue(replacement.commands.isEmpty())
        old.handle.reportStatus(IDLE.copy(isStreaming = true, captureAttempt = CaptureAttemptId(old.instanceId)), SystemClock.uptimeMillis())
        old.handle.reportTerminalFailure(456)
        scheduler.runCurrent()
        assertEquals(State.Running(replacement.instanceId, IDLE), manager.state.value)
        assertTrue(replacement.handle.isAdmitted())
        assertEquals(emptyList(), notifications.errorUpdates.mapNotNull { (_, content) -> content })
    }

    @Test
    fun replacementOpensAtCleanupWaitDeadlineWhileOldCleanupContinues() {
        val replacementModule = second.copy(slot = 401, service = OtherManagerHost::class.java)
        descriptors = listOf(first, replacementModule)
        val old = open()
        val originalHost = services.single()
        val oldAttempt = CaptureAttemptId(old.instanceId)
        val token = Uuid.random()
        val oldStop = StreamingModuleActionReceiver.stopAction(app, oldAttempt)
        val oldRecovery = StreamingModuleActionReceiver.recoveryAction(app, old.instanceId, token)
        manager.selectModule(replacementModule.id)
        val cleanupThread = awaitCheckpoint(old.cleanupEntered, "old controller to enter cleanup")
        assertNotSame(Thread.currentThread(), cleanupThread)
        val uptime = SystemClock.uptimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        advanceClock(2999, deepSleep = true)
        assertNull(takeNextStartIntent())
        advanceClock(1, deepSleep = true)
        assertEquals(uptime, SystemClock.uptimeMillis())
        assertEquals(elapsed + 3000, SystemClock.elapsedRealtime())
        val start = checkNotNull(takeNextStartIntent())
        assertEquals(ComponentName(app, OtherManagerHost::class.java), start.component)
        val replacementHost = Robolectric.buildService(OtherManagerHost::class.java, start).create().also { services.add(it) }
        replacementHost.startCommand(0, 1)
        val replacement = controllers.last()
        assertEquals(replacementModule.id, replacement.instanceId.moduleId)
        assertEquals(1, replacement.startCalls)
        assertTrue(replacement.handle.isAdmitted())
        replacement.handle.reportStatus(IDLE, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(replacementModule.foregroundSlot.id, replacement.handle.foregroundSlot.id)
        val replacementService = shadowOf(replacementHost.get())
        assertEquals(replacementModule.foregroundSlot.id, replacementService.lastForegroundNotificationId)
        assertTrue(replacementService.isLastForegroundNotificationAttached)
        assertFalse(old.cleanup.isCompleted)
        assertFalse(old.handle.isAdmitted())
        val running = State.Running(replacement.instanceId, IDLE)
        assertEquals(running, manager.state.value)

        val mainLooper = shadowOf(Looper.getMainLooper())
        oldStop.send()
        oldRecovery.send()
        mainLooper.idle()
        scheduler.runCurrent()
        assertTrue(old.commands.isEmpty())
        assertTrue(replacement.commands.isEmpty())

        val replacementAttempt = oldAttempt.copy(instanceId = replacement.instanceId)
        StreamingModuleActionReceiver.stopAction(app, replacementAttempt).send()
        StreamingModuleActionReceiver.recoveryAction(app, replacement.instanceId, token).send()
        mainLooper.idle()
        scheduler.runCurrent()
        assertEquals(listOf(Command.Stop(replacementAttempt, true), Command.Recover(token)), replacement.commands)
        assertTrue(old.commands.isEmpty())

        old.handle.reportStatus(IDLE.copy(error = Status.Error.Visible(messageRes = android.R.string.cancel, offersRestart = false)), SystemClock.uptimeMillis())
        old.handle.reportTerminalFailure(123)
        destroyHost(originalHost)
        assertEquals(1, old.destructionCalls)
        releaseCleanup(old)
        awaitCleanupReportDrained(old)
        assertEquals(running, manager.state.value)
    }

    @Test
    fun restartUsesCleanupWaitDeadlineFromWorkerFailure() = runBlocking {
        val old = open()
        withTimeout(5.seconds) {
            withContext(Dispatchers.Default) { old.handle.reportTerminalFailure(123) }
        }
        assertEquals(State.Running(old.instanceId, IDLE), manager.state.value)
        assertFalse(old.handle.isAdmitted())
        assertTrue(old.shutdownRequested.isCompleted)
        assertFalse(old.cleanup.isCompleted)

        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(1500))
        scheduler.runCurrent()
        assertEquals(State.Failed(old.instanceId, 123), manager.state.value)
        manager.restartModule(old.instanceId)
        scheduler.runCurrent()
        assertEquals(State.Opening, manager.state.value)
        assertEquals(1, dispatch.starts.size)
        assertNull(takeNextStartIntent())

        advanceClock(1499, deepSleep = true)
        assertEquals(1, dispatch.starts.size)
        assertNull(takeNextStartIntent())
        assertFalse(old.cleanup.isCompleted)

        advanceClock(1, deepSleep = true)
        assertEquals(ComponentName(app, first.serviceClass), checkNotNull(takeNextStartIntent()).component)
        assertEquals(2, dispatch.starts.size)
        assertEquals(0, dispatch.foregroundStarts)
        assertFalse(old.cleanup.isCompleted)
        assertFalse(old.handle.isAdmitted())
        assertEquals(State.Opening, manager.state.value)
    }

    @Test
    fun successorDeliveredToServiceWithOldControllerFailsWithoutTakingOldOwnership() {
        val old = open()
        val originalService = services.single()
        val oldIdentity = old.instanceId
        manager.restartModule(oldIdentity)
        scheduler.runCurrent()
        assertTrue(old.shutdownRequested.isCompleted)
        assertFalse(old.handle.isAdmitted())
        assertFalse(old.cleanup.isCompleted)
        advanceClock(3001, deepSleep = true)
        val successorStart = checkNotNull(takeNextStartIntent())
        // Keep the original Service owner while delivering a different start Intent.
        deliverStartCommand(originalService, successorStart, startId = 2)
        assertFalse(shadowOf(originalService.get()).isStoppedBySelf)
        scheduler.runCurrent()
        val failed = assertIs<State.Failed>(manager.state.value)
        assertNotEquals(oldIdentity, failed.instanceId)
        assertEquals(oldIdentity.moduleId, failed.instanceId.moduleId)
        assertNull(failed.messageResource)
        assertEquals(listOf(old), controllers)
        assertEquals(oldIdentity, old.handle.instanceId)
        assertFalse(old.cleanup.isCompleted)
        old.handle.reportStatus(IDLE, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(failed, manager.state.value)
        assertEquals(0, old.destructionCalls)
        destroyHost(originalService)
        assertEquals(1, old.destructionCalls)
        assertEquals(oldIdentity, old.handle.instanceId)
        assertFalse(old.cleanup.isCompleted)
        releaseCleanup(old)
        awaitCleanupReportDrained(old)
        assertEquals(failed, manager.state.value)
    }

    @Test
    fun replacementProceedsBeforeDeadlineWhenCleanupReturnsFalse() {
        assertUnsuccessfulCleanupSettles(exit = false)
    }

    @Test
    fun replacementProceedsBeforeDeadlineWhenCleanupThrows() {
        assertUnsuccessfulCleanupSettles(exit = false, failure = IllegalStateException("cleanup"))
    }

    @Test
    fun exitClosesBeforeDeadlineWhenCleanupReturnsFalse() {
        assertUnsuccessfulCleanupSettles(exit = true)
    }

    @Test
    fun exitClosesBeforeDeadlineWhenCleanupThrows() {
        assertUnsuccessfulCleanupSettles(exit = true, failure = IllegalStateException("cleanup"))
    }

    @Test
    fun throwingShutdownRequestStillWaitsForHeldCleanup() {
        val old = open()
        var shutdownCalls = 0
        old.onShutdown = {
            shutdownCalls++
            throw IllegalStateException("shutdown")
        }
        manager.selectModule(second.id)
        awaitCheckpoint(old.cleanupEntered)
        assertTrue(shutdownCalls > 0)
        assertFalse(old.handle.isAdmitted())
        assertFalse(old.cleanup.isCompleted)
        assertEquals(State.Opening, manager.state.value)
        assertNull(takeNextStartIntent())
        destroyServiceAndReleaseCleanup(old)
        val replacement = deliver(awaitStartIntent())
        assertEquals(second.id, replacement.instanceId.moduleId)
    }

    @Test
    fun synchronousReportsInsideShutdownCannotChangeReplacement() {
        val old = open()
        val admissionAtShutdown = mutableListOf<Boolean>()
        var reported = false
        old.onShutdown = {
            admissionAtShutdown.add(old.handle.isAdmitted())
            old.handle.reportStatus(IDLE.copy(isStreaming = true, captureAttempt = CaptureAttemptId(old.instanceId)), SystemClock.uptimeMillis())
            old.handle.reportTerminalFailure(123)
            reported = true
        }
        manager.selectModule(second.id)
        assertTrue(reported)
        scheduler.runCurrent()
        assertFalse(old.handle.isAdmitted())
        assertEquals(State.Opening, manager.state.value)
        assertNull(takeNextStartIntent())
        destroyServiceAndReleaseCleanup(old)
        val replacement = deliver(awaitStartIntent())
        assertTrue(admissionAtShutdown.isNotEmpty())
        assertTrue(admissionAtShutdown.none { it })
        assertEquals(State.Running(replacement.instanceId, IDLE), manager.state.value)
    }

    private fun assertUnsuccessfulCleanupSettles(exit: Boolean, failure: Exception? = null) {
        val old = open()
        val before = SystemClock.elapsedRealtime()
        if (exit) assertTrue(manager.exit()) else manager.selectModule(second.id)
        scheduler.runCurrent()
        assertEquals(if (exit) State.Closing else State.Opening, manager.state.value)
        assertFalse(old.handle.isAdmitted())
        assertFalse(old.cleanup.isCompleted)
        assertNull(takeNextStartIntent())
        destroyServiceAndReleaseCleanup(old, cleanupConfirmed = false, failure = failure)
        val replacementStart = if (exit) {
            awaitClosed()
            null
        } else awaitStartIntent()
        assertEquals(before, SystemClock.elapsedRealtime())
        val replacement = if (replacementStart == null) {
            assertEquals(State.Closed, manager.state.value)
            assertNull(takeNextStartIntent())
            manager.enterApp()
            open()
        } else deliver(replacementStart)
        assertEquals(if (exit) first.id else second.id, replacement.instanceId.moduleId)
        assertEquals(State.Running(replacement.instanceId, IDLE), manager.state.value)
    }

    @Test
    fun exitBeforeAnyOpeningRequiresFreshEntryAndDoesNotStartAService() {
        manager.enterApp()
        assertEquals(State.NoModule, manager.state.value)
        assertTrue(manager.exit())
        assertEquals(State.Closed, manager.state.value)
        assertFalse(manager.exit())
        assertFalse(openInitialModule())
        manager.enterApp()
        assertEquals(State.NoModule, manager.state.value)
        scheduler.runCurrent()
        assertNull(takeNextStartIntent())
        assertTrue(manager.exit())
    }

    @Test
    fun exitBeforeDispatchCancelsTheOpeningAndClosesImmediately() {
        openInitialModule()
        assertEquals(State.Opening, manager.state.value)
        assertTrue(manager.exit())
        assertEquals(State.Closed, manager.state.value)
        scheduler.runCurrent()
        assertTrue(dispatch.starts.isEmpty())
        assertNull(takeNextStartIntent())
    }

    @Test
    fun exitInsideDispatchLeavesTheAlreadySentStartIneligible() {
        var accepted = false
        var stateAtExit: State? = null
        dispatch.onDispatch = { intent ->
            val result = app.startService(intent)
            accepted = manager.exit()
            stateAtExit = manager.state.value
            result
        }
        openInitialModule()
        val intent = awaitStartIntent()
        assertTrue(accepted)
        assertEquals(State.Closing, stateAtExit)
        awaitClosed()
        val host = createHost(intent).startCommand(0, 1)
        assertTrue(shadowOf(host.get()).isStoppedBySelf)
        assertTrue(notifications.foregroundActions.isEmpty())
        assertTrue(controllers.isEmpty())
        assertEquals(1, dispatch.starts.size)
    }

    @Test
    fun exitRevokesAdmissionAndOnlyExplicitEntryAllowsReopening() {
        val old = open()
        assertTrue(manager.exit())
        assertFalse(old.handle.isAdmitted())
        assertEquals(State.Closing, manager.state.value)
        destroyServiceAndReleaseCleanup(old)
        awaitClosed()
        manager.requestStreamStop(CaptureAttemptId(old.instanceId))
        manager.requestRecovery(old.instanceId, Uuid.random())
        scheduler.runCurrent()
        assertEquals(State.Closed, manager.state.value)
        assertTrue(old.commands.isEmpty())
        assertFalse(manager.exit())
        manager.selectModule(second.id)
        assertEquals(State.Closed, manager.state.value)
        scheduler.runCurrent()
        assertNull(takeNextStartIntent())
        manager.restartModule(old.instanceId)
        assertFalse(openInitialModule())
        scheduler.runCurrent()
        assertNull(takeNextStartIntent())
        manager.enterApp()
        assertEquals(State.NoModule, manager.state.value)
        assertFalse(openInitialModule())
        assertEquals(State.Opening, manager.state.value)
        val replacement = deliver(awaitStartIntent())
        assertEquals(first.id, replacement.instanceId.moduleId)
        assertNotEquals(old.instanceId, replacement.instanceId)
        assertTrue(replacement.commands.isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun exitFromFailedPublishesOnlyClosedAfterCleanupIsApplied() {
        val old = open()
        val failureAtMillis = SystemClock.elapsedRealtime()
        old.handle.reportTerminalFailure(123)
        scheduler.runCurrent()
        val failed = State.Failed(old.instanceId, 123)
        assertEquals(failed, manager.state.value)

        awaitCheckpoint(old.cleanupEntered, "fake cleanup to start")
        destroyHost(services.single())
        assertEquals(1, old.destructionCalls)
        assertTrue(old.cleanup.complete(true))
        awaitCleanupReportDrained(old)
        assertEquals(failed, manager.state.value)
        assertEquals(failureAtMillis, SystemClock.elapsedRealtime())

        val publications = mutableListOf<State>()
        val collector = testScope.launch(UnconfinedTestDispatcher(scheduler)) {
            manager.state.collect { publications.add(it) }
        }
        try {
            assertEquals(listOf<State>(failed), publications)
            assertTrue(manager.exit())
            assertEquals(State.Closed, manager.state.value)
            scheduler.runCurrent()
            assertEquals(listOf(failed, State.Closed), publications)
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun exitFromFailedWaitsUntilOriginalCleanupWaitDeadline() {
        val old = open()
        val failureAtMillis = SystemClock.elapsedRealtime()
        runBlocking {
            withTimeout(5.seconds) { withContext(Dispatchers.Default) { old.handle.reportTerminalFailure(123) } }
        }
        advanceClock(1500, deepSleep = true)
        assertEquals(State.Failed(old.instanceId, 123), manager.state.value)
        awaitCheckpoint(old.cleanupEntered, "fake cleanup to start")

        assertEquals(failureAtMillis + 1500, SystemClock.elapsedRealtime())
        assertTrue(manager.exit())
        assertEquals(State.Closing, manager.state.value)
        scheduler.runCurrent()

        advanceClock(1499, deepSleep = true)
        assertEquals(failureAtMillis + 2999, SystemClock.elapsedRealtime())
        assertEquals(State.Closing, manager.state.value)

        advanceClock(1, deepSleep = true)
        assertEquals(failureAtMillis + 3000, SystemClock.elapsedRealtime())
        assertEquals(State.Closed, manager.state.value)
        assertFalse(old.cleanup.isCompleted)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun exitFromFailedClosesImmediatelyAfterCleanupWaitDeadline() {
        val old = open()
        old.handle.reportTerminalFailure(123)
        scheduler.runCurrent()
        val failed = State.Failed(old.instanceId, 123)
        assertEquals(failed, manager.state.value)
        val publications = mutableListOf<State>()
        testScope.launch(UnconfinedTestDispatcher(scheduler)) {
            manager.state.take(2).toList(publications)
        }
        assertEquals(listOf<State>(failed), publications)

        val uptime = SystemClock.uptimeMillis()
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(3001))
        assertEquals(uptime, SystemClock.uptimeMillis())
        assertFalse(old.cleanup.isCompleted)
        assertTrue(manager.exit())
        assertEquals(State.Closed, manager.state.value)
        assertEquals(listOf(failed, State.Closed), publications)
        assertNull(takeNextStartIntent())
        assertFalse(manager.exit())

        destroyServiceAndReleaseCleanup(old)
        awaitCleanupReportDrained(old)
        assertEquals(State.Closed, manager.state.value)
        manager.enterApp()
        assertFalse(openInitialModule())
        val replacement = deliver(awaitStartIntent())
        assertNotEquals(old.instanceId, replacement.instanceId)
        assertEquals(first.id, replacement.instanceId.moduleId)
    }

    @Test
    fun exitDuringHeldReplacementPreventsItsServiceStart() {
        val competing = Descriptor("competing", 0)
        descriptors = listOf(first, second, competing)
        val old = open()
        manager.selectModule(second.id)
        scheduler.runCurrent()
        assertEquals(State.Opening, manager.state.value)
        manager.selectModule(competing.id)
        scheduler.runCurrent()
        assertEquals(State.Opening, manager.state.value)
        assertNull(takeNextStartIntent())
        assertTrue(manager.exit())
        assertEquals(State.Closing, manager.state.value)
        destroyServiceAndReleaseCleanup(old)
        awaitClosed()
        assertEquals(State.Closed, manager.state.value)
        assertNull(takeNextStartIntent())
        manager.enterApp()
        assertEquals(second.id, open().instanceId.moduleId)
    }

    @Test
    fun heldExitDropsCommandsAndRepeatedExitDoesNotExtendOriginalDeadline() {
        val old = open()
        assertTrue(manager.exit())
        scheduler.runCurrent()
        advanceClock(2000, deepSleep = true)
        assertFalse(manager.exit())
        assertFalse(openInitialModule())
        manager.enterApp()
        manager.restartModule(old.instanceId)
        manager.requestStreamStop(CaptureAttemptId(old.instanceId))
        manager.requestRecovery(old.instanceId, Uuid.random())
        scheduler.runCurrent()
        assertEquals(State.Closing, manager.state.value)
        assertTrue(old.commands.isEmpty())
        assertNull(takeNextStartIntent())
        advanceClock(999, deepSleep = true)
        assertEquals(State.Closing, manager.state.value)
        manager.selectModule(second.id)
        assertNull(takeNextStartIntent())
        advanceClock(1, deepSleep = true)
        assertEquals(State.Closed, manager.state.value)
        assertFalse(old.cleanup.isCompleted)
        assertNull(takeNextStartIntent())
        assertFalse(openInitialModule())
        manager.enterApp()
        assertFalse(openInitialModule())
        scheduler.runCurrent()
        val start = checkNotNull(takeNextStartIntent())
        assertEquals(ComponentName(app, first.serviceClass), start.component)
        assertEquals(State.Opening, manager.state.value)
        assertEquals(listOf(old), controllers)
        destroyServiceAndReleaseCleanup(old)
        awaitCleanupReportDrained(old)
        assertEquals(State.Opening, manager.state.value)
        assertNull(takeNextStartIntent())
        assertEquals(first.id, deliver(start).instanceId.moduleId)
    }

    @Test
    fun exitUsesExpiredCleanupWaitDeadlineBeforeApplyingWorkerFailure() = runBlocking {
        val old = open()
        withTimeout(5.seconds) {
            withContext(Dispatchers.Default) { old.handle.reportTerminalFailure(123) }
        }
        assertTrue(old.shutdownRequested.isCompleted)
        assertFalse(old.handle.isAdmitted())

        ShadowSystemClock.advanceBy(Duration.ofMillis(3000))
        assertEquals(State.Running(old.instanceId, IDLE), manager.state.value)
        assertTrue(manager.exit())
        assertEquals(State.Closed, manager.state.value)
        assertFalse(old.cleanup.isCompleted)

        scheduler.runCurrent()
        assertEquals(State.Closed, manager.state.value)
    }

    @Test
    fun exitDuringStartupClosesAdmissionBeforeLateStatus() {
        val controller = open(reportIdle = false)
        assertTrue(controller.handle.isAdmitted())
        notifications.errorUpdates.clear()
        controller.handle.reportStatus(
            IDLE.copy(isStreaming = true, captureAttempt = CaptureAttemptId(controller.instanceId), error = Status.Error.Visible(messageRes = android.R.string.cancel, offersRestart = false)),
            SystemClock.uptimeMillis(),
        )
        assertEquals(State.Opening, manager.state.value)
        assertTrue(manager.exit())
        assertFalse(controller.handle.isAdmitted())
        assertTrue(controller.shutdownRequested.isCompleted)
        assertEquals(State.Closing, manager.state.value)
        scheduler.runCurrent()
        assertEquals(State.Closing, manager.state.value)
        controller.handle.reportStatus(IDLE, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(State.Closing, manager.state.value)
        destroyServiceAndReleaseCleanup(controller)
        awaitClosed()
        assertEquals(State.Closed, manager.state.value)
        assertNull(takeNextStartIntent())
        assertEquals(emptyList(), notifications.errorUpdates.mapNotNull { it.second })
    }

    @Test
    fun repeatedExitWakesTheElapsedDeadlineWithoutRestartingTheWait() {
        val old = open()
        manager.selectModule(second.id)
        scheduler.runCurrent()
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(2000))
        assertTrue(manager.exit())
        scheduler.runCurrent()
        assertEquals(State.Closing, manager.state.value)
        old.handle.reportTerminalFailure(123)
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(999))
        assertFalse(manager.exit())
        scheduler.runCurrent()
        assertEquals(State.Closing, manager.state.value)
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(1))
        assertFalse(manager.exit())
        scheduler.runCurrent()
        assertEquals(State.Closed, manager.state.value)
        assertFalse(old.cleanup.isCompleted)
        assertNull(takeNextStartIntent())
    }

    @Test
    fun exitDuringShutdownCancelsTheSwitchBeforeDispatch() {
        val old = open()
        var accepted: Boolean? = null
        old.onShutdown = {
            old.onShutdown = {}
            accepted = manager.exit()
        }
        manager.selectModule(second.id)
        assertEquals(true, accepted)
        assertEquals(State.Closing, manager.state.value)
        destroyServiceAndReleaseCleanup(old)
        awaitClosed()
        assertNull(takeNextStartIntent())
        assertEquals(1, dispatch.starts.size)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun synchronousOpeningCollectorCanExitBeforeDispatch() {
        var accepted = false
        val collector = testScope.launch(UnconfinedTestDispatcher(scheduler)) {
            manager.state.collect { if (it == State.Opening) accepted = manager.exit() }
        }
        try {
            openInitialModule()
            assertTrue(accepted)
            assertEquals(State.Closed, manager.state.value)
            scheduler.runCurrent()
            assertTrue(dispatch.starts.isEmpty())
            assertNull(takeNextStartIntent())
        } finally {
            collector.cancel()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun synchronousCollectorExitPreventsAnObsoleteWarning() {
        val controller = open()
        notifications.errorUpdates.clear()
        var accepted = false
        val collector = testScope.launch(UnconfinedTestDispatcher(scheduler)) {
            manager.state.collect { if (it is State.Running && it.status.error != null) accepted = manager.exit() }
        }
        try {
            controller.handle.reportStatus(IDLE.copy(error = Status.Error.Visible(messageRes = null, offersRestart = false)), SystemClock.uptimeMillis())
            scheduler.runCurrent()
            assertTrue(accepted)
            assertEquals(State.Closing, manager.state.value)
            assertFalse(controller.handle.isAdmitted())
            assertTrue(notifications.errorUpdates.isEmpty())
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun notificationProviderCanExitDuringPublication() = assertExitDuringPublication(throwAfterExit = false)

    @Test
    fun warningIsClearedWhenNotificationProviderExitsThenThrows() = assertExitDuringPublication(throwAfterExit = true)

    private fun assertExitDuringPublication(throwAfterExit: Boolean) {
        val controller = open()
        val publicationEvents = mutableListOf<String>()
        var exitAccepted = false
        notifications.onErrorUpdate = { content ->
            if (content == null) {
                publicationEvents.add("clear")
            } else {
                publicationEvents.add("warning entered")
                exitAccepted = manager.exit()
                if (throwAfterExit) {
                    publicationEvents.add("warning threw")
                    throw IllegalStateException("provider")
                }
                publicationEvents.add("warning returned")
            }
        }
        controller.handle.reportStatus(
            IDLE.copy(error = Status.Error.Visible(messageRes = android.R.string.ok, offersRestart = false)),
            SystemClock.uptimeMillis(),
        )
        scheduler.runCurrent()
        assertTrue(exitAccepted)
        assertEquals(State.Closing, manager.state.value)
        assertFalse(controller.handle.isAdmitted())
        assertTrue(controller.shutdownRequested.isCompleted)
        val expectedPublicationEvents = listOf("warning entered", if (throwAfterExit) "warning threw" else "warning returned", "clear")
        assertEquals(expectedPublicationEvents, publicationEvents)
        destroyServiceAndReleaseCleanup(controller)
        awaitClosed()
        assertEquals(State.Closed, manager.state.value)
        assertEquals(expectedPublicationEvents, publicationEvents)
        assertNull(takeNextStartIntent())
    }

    @Test
    fun switchAndRetainedExitEachClearTheCurrentWarning() {
        val original = open()
        val originalExit = assertIs<ForegroundAction.Exit>(notifications.foregroundActions.single()).pendingIntent
        val cancellation: Pair<Int, ErrorContent?> = 1000 to null
        val warning = 1000 to ErrorContent.ModuleProblem()
        original.handle.reportStatus(IDLE.copy(error = Status.Error.Visible(messageRes = android.R.string.cancel, offersRestart = false)), SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(listOf(cancellation, warning), notifications.errorUpdates)
        notifications.errorUpdates.clear()
        manager.selectModule(second.id)
        assertEquals(listOf(cancellation), notifications.errorUpdates)
        destroyServiceAndReleaseCleanup(original)
        val replacement = deliver(awaitStartIntent())
        assertEquals(second.id, replacement.instanceId.moduleId)
        replacement.handle.reportStatus(IDLE.copy(error = Status.Error.Visible(messageRes = android.R.string.ok, offersRestart = false)), SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(listOf(cancellation, warning), notifications.errorUpdates)
        notifications.errorUpdates.clear()

        originalExit.send()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(cancellation), notifications.errorUpdates)
        assertEquals(State.Closing, manager.state.value)
        assertFalse(replacement.handle.isAdmitted())
        assertTrue(replacement.shutdownRequested.isCompleted)
        destroyServiceAndReleaseCleanup(replacement)
        awaitClosed()
    }

    @Test
    fun retainedExitClosesTheReplacementButStaleStopAndRecoveryAreIgnored() =
        assertRetainedActions(freshEntry = false)

    @Test
    fun retainedExitClosesTheReopenedModuleButStaleStopAndRecoveryAreIgnored() =
        assertRetainedActions(freshEntry = true)

    private fun assertRetainedActions(freshEntry: Boolean) {
        val original = open()
        val originalExit = assertIs<ForegroundAction.Exit>(notifications.foregroundActions.single()).pendingIntent
        val originalAttempt = CaptureAttemptId(original.instanceId)
        val token = Uuid.random()
        val originalStop = StreamingModuleActionReceiver.stopAction(app, originalAttempt)
        val originalRecovery = StreamingModuleActionReceiver.recoveryAction(app, original.instanceId, token)
        val replacement = if (freshEntry) {
            assertTrue(manager.exit())
            destroyServiceAndReleaseCleanup(original)
            awaitClosed()
            manager.enterApp()
            open()
        } else restartAfterCleanup(original)
        assertNotEquals(original.instanceId.uuid, replacement.instanceId.uuid)
        val replacementExit = assertIs<ForegroundAction.Exit>(notifications.foregroundActions.last()).pendingIntent
        val replacementAttempt = originalAttempt.copy(instanceId = replacement.instanceId)
        val replacementStop = StreamingModuleActionReceiver.stopAction(app, replacementAttempt)
        val replacementRecovery = StreamingModuleActionReceiver.recoveryAction(app, replacement.instanceId, token)
        val mainLooper = shadowOf(Looper.getMainLooper())

        originalStop.send()
        originalRecovery.send()
        mainLooper.idle()
        scheduler.runCurrent()
        assertTrue(original.commands.isEmpty())
        assertTrue(replacement.commands.isEmpty())

        assertEquals(State.Running(replacement.instanceId, IDLE), manager.state.value)
        assertTrue(replacement.handle.isAdmitted())
        assertFalse(replacement.shutdownRequested.isCompleted)
        assertNull(takeNextStartIntent())

        replacementStop.send()
        replacementRecovery.send()
        mainLooper.idle()
        scheduler.runCurrent()
        assertEquals(listOf(Command.Stop(replacementAttempt, true), Command.Recover(token)), replacement.commands)

        assertEquals(originalExit, replacementExit)
        originalExit.send()
        mainLooper.idle()
        scheduler.runCurrent()
        assertEquals(State.Closing, manager.state.value)
        assertFalse(replacement.handle.isAdmitted())
        assertTrue(replacement.shutdownRequested.isCompleted)
        destroyServiceAndReleaseCleanup(replacement)
        awaitClosed()
    }
}
