package io.screenstream.core.manager

import android.os.SystemClock
import io.screenstream.core.StreamingModuleManager.State
import io.screenstream.core.module.StreamingModule.CaptureAttemptId
import io.screenstream.core.module.StreamingModule.InstanceId
import io.screenstream.core.module.StreamingModule.Status
import io.screenstream.core.module.StreamingModuleNotifications.Companion.NOTIFICATION_ID_MODULE_ERROR
import io.screenstream.core.module.StreamingModuleNotifications.ErrorContent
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
internal class StreamingModuleStatusTest : ManagerTestHost() {
    @Test
    fun nonStreamingStatusCanIncludeAConsumerOrCaptureAttempt() {
        val controller = open(reportIdle = false)
        val attempt = CaptureAttemptId(controller.instanceId)
        val statuses = listOf(
            IDLE.copy(hasConsumer = true),
            IDLE.copy(captureAttempt = attempt),
            IDLE.copy(isStreaming = true, captureAttempt = attempt),
            IDLE.copy(captureAttempt = attempt, hasConsumer = true),
            IDLE,
        )
        for (status in statuses) {
            controller.handle.reportStatus(status, SystemClock.uptimeMillis())
            scheduler.runCurrent()
            assertEquals(State.Running(controller.instanceId, status), manager.state.value)
        }
    }

    @Test
    fun streamingWithoutAttemptCannotSettleReplaceOrRefreshStatus() =
        assertInvalidReport { IDLE.copy(isStreaming = true) }

    @Test
    fun foreignStreamingAttemptCannotSettleReplaceOrRefreshStatus() =
        assertInvalidReport { IDLE.copy(isStreaming = true, captureAttempt = CaptureAttemptId(InstanceId(it.moduleId))) }

    @Test
    fun foreignIdleAttemptCannotSettleReplaceOrRefreshStatus() =
        assertInvalidReport { IDLE.copy(captureAttempt = CaptureAttemptId(it.copy(moduleId = second.id))) }

    private fun assertInvalidReport(invalid: (InstanceId) -> Status) {
        val controller = open(reportIdle = false)
        val id = controller.instanceId
        val rejected = invalid(id).copy(error = Status.Error.Visible(messageRes = android.R.string.cancel, offersRestart = false))
        val streaming = IDLE.copy(isStreaming = true, captureAttempt = CaptureAttemptId(id))
        notifications.errorUpdates.clear()
        controller.handle.reportStatus(rejected, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(State.Opening, manager.state.value)

        fun queueValidThenInvalidReports(status: Status) {
            val now = SystemClock.uptimeMillis()
            controller.handle.reportStatus(status, now)
            controller.handle.reportStatus(rejected, now)
            ShadowSystemClock.advanceBy(Duration.ofMillis(1))
            controller.handle.reportStatus(rejected, SystemClock.uptimeMillis())
            scheduler.runCurrent()
            assertEquals(State.Running(id, status), manager.state.value)
        }
        queueValidThenInvalidReports(streaming)
        val cleaning = streaming.copy(isStreaming = false)
        queueValidThenInvalidReports(cleaning)
        // The last accepted sample was already one millisecond old at application.
        advanceClock(2999)
        controller.handle.reportStatus(rejected, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(State.Running(id, cleaning), manager.state.value)
        assertTrue(notifications.errorUpdates.isEmpty())
        advanceClock(1)
        assertEquals(State.Unresponsive(id, cleaning), manager.state.value)
        assertTrue(controller.handle.isAdmitted())
        assertEquals(listOf<Pair<Int, ErrorContent?>>(1000 to ErrorContent.ModuleProblem()), notifications.errorUpdates)
    }

    @Test
    fun onlyInvalidProgressDuringStartupStillTimesOut() {
        val controller = open(reportIdle = false)
        controller.handle.reportStatus(IDLE.copy(isStreaming = true), SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(State.Opening, manager.state.value)
        advanceClock(3001)
        assertEquals(State.Failed(controller.instanceId), manager.state.value)
        assertTrue(controller.shutdownRequested.isCompleted)
    }

    @Test
    fun equalStatusWithNewHeartbeatPostponesStaleness() {
        val controller = open()
        advanceClock(2000)
        controller.handle.reportStatus(IDLE, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        advanceClock(1001)
        assertEquals(State.Running(controller.instanceId, IDLE), manager.state.value)
        advanceClock(2000)
        assertEquals(State.Unresponsive(controller.instanceId, IDLE), manager.state.value)
    }

    @Test
    fun heartbeatUsesUptimeIgnoresOlderReportsAndRecoversSameInstance() {
        val controller = open()
        val initial = SystemClock.uptimeMillis()
        notifications.errorUpdates.clear()
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(10000))
        scheduler.advanceTimeBy(3001.milliseconds)
        scheduler.runCurrent()
        assertIs<State.Running>(manager.state.value)
        ShadowSystemClock.advanceBy(Duration.ofMillis(3000))
        scheduler.advanceTimeBy(3000.milliseconds)
        scheduler.runCurrent()
        assertIs<State.Running>(manager.state.value)
        ShadowSystemClock.advanceBy(Duration.ofMillis(1))
        scheduler.advanceTimeBy(1.milliseconds)
        scheduler.runCurrent()
        assertEquals(State.Unresponsive(controller.instanceId, IDLE), manager.state.value)
        assertEquals(
            listOf<Pair<Int, ErrorContent?>>(NOTIFICATION_ID_MODULE_ERROR to ErrorContent.ModuleProblem()),
            notifications.errorUpdates,
        )
        val fresh = IDLE.copy(hasConsumer = true)
        controller.handle.reportStatus(fresh, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        controller.handle.reportStatus(IDLE, initial)
        scheduler.runCurrent()
        assertEquals(State.Running(controller.instanceId, fresh), manager.state.value)
        assertEquals(
            listOf<Pair<Int, ErrorContent?>>(
                NOTIFICATION_ID_MODULE_ERROR to ErrorContent.ModuleProblem(),
                NOTIFICATION_ID_MODULE_ERROR to null,
            ),
            notifications.errorUpdates,
        )
    }

    @Test
    fun olderStreamingReportCannotReplaceIdleHistoryWhileUnresponsive() {
        val controller = open(reportIdle = false)
        val id = controller.instanceId
        val delayed = IDLE.copy(isStreaming = true, captureAttempt = CaptureAttemptId(id))
        val delayedHeartbeat = SystemClock.uptimeMillis()
        advanceClock(1)
        controller.handle.reportStatus(IDLE, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(State.Running(id, IDLE), manager.state.value)
        advanceClock(3001)
        assertEquals(State.Unresponsive(id, IDLE), manager.state.value)

        controller.handle.reportStatus(delayed, delayedHeartbeat)
        scheduler.runCurrent()
        assertEquals(State.Unresponsive(id, IDLE), manager.state.value)
        val fresh = IDLE.copy(hasConsumer = true)
        controller.handle.reportStatus(fresh, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(State.Running(id, fresh), manager.state.value)
    }

    @Test
    fun pendingHeartbeatKeepsGreatestTimestampAndLastStatusOnTie() {
        val controller = open()
        notifications.errorUpdates.clear()
        ShadowSystemClock.advanceBy(Duration.ofMillis(2))
        val newestHeartbeat = SystemClock.uptimeMillis()
        val newestStatus = IDLE.copy(hasConsumer = true)
        val warning = IDLE.copy(error = Status.Error.Visible(messageRes = null, offersRestart = false))
        controller.handle.reportStatus(warning, newestHeartbeat - 1L)
        controller.handle.reportStatus(newestStatus, newestHeartbeat)
        controller.handle.reportStatus(IDLE, newestHeartbeat - 1L)
        scheduler.runCurrent()
        assertEquals(State.Running(controller.instanceId, newestStatus), manager.state.value)
        assertTrue(notifications.errorUpdates.isEmpty())

        controller.handle.reportStatus(warning, newestHeartbeat)
        controller.handle.reportStatus(IDLE, newestHeartbeat)
        scheduler.runCurrent()
        assertEquals(State.Running(controller.instanceId, IDLE), manager.state.value)
        assertTrue(notifications.errorUpdates.isEmpty())
    }

    // Backdate the heartbeat to exercise stale first progress independently of the startup deadline.
    @Test
    fun staleFirstHeartbeatSettlesStartupAsUnresponsiveAndFreshProgressRestoresIt() {
        ShadowSystemClock.advanceBy(Duration.ofMillis(4000))
        val controller = open(reportIdle = false)
        val staleStatus = IDLE.copy(hasConsumer = true)
        controller.handle.reportStatus(staleStatus, SystemClock.uptimeMillis() - 3001)
        scheduler.runCurrent()
        assertEquals(State.Unresponsive(controller.instanceId, staleStatus), manager.state.value)
        assertTrue(controller.handle.isAdmitted())
        assertFalse(controller.shutdownRequested.isCompleted)
        assertNull(takeNextStartIntent())

        controller.handle.reportStatus(IDLE, SystemClock.uptimeMillis() - 3000)
        scheduler.runCurrent()
        assertEquals(State.Running(controller.instanceId, IDLE), manager.state.value)
        advanceClock(1)
        assertEquals(State.Unresponsive(controller.instanceId, IDLE), manager.state.value)

        val freshStatus = staleStatus.copy(isStreaming = true, captureAttempt = CaptureAttemptId(controller.instanceId))
        controller.handle.reportStatus(freshStatus, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(State.Running(controller.instanceId, freshStatus), manager.state.value)
        advanceClock(3001)
        assertEquals(State.Unresponsive(controller.instanceId, freshStatus), manager.state.value)
        assertTrue(controller.handle.isAdmitted())
    }

    @Test
    fun failureKeepsFirstMessageAndOnlyMatchingRestartReopensTheSameModule() = runBlocking {
        val controller = open(reportIdle = false)
        withTimeout(5.seconds) {
            withContext(Dispatchers.Default) { controller.handle.reportStatus(IDLE, SystemClock.uptimeMillis()) }
        }
        assertEquals(State.Opening, manager.state.value)
        scheduler.runCurrent()
        val running = State.Running(controller.instanceId, IDLE)
        assertEquals(running, manager.state.value)

        withTimeout(5.seconds) {
            withContext(Dispatchers.Default) { controller.handle.reportTerminalFailure(123) }
        }
        assertFalse(controller.handle.isAdmitted())
        assertEquals(running, manager.state.value)
        assertTrue(controller.shutdownRequested.isCompleted)
        scheduler.runCurrent()
        assertEquals(State.Failed(controller.instanceId, 123), manager.state.value)
        assertTrue(controller.shutdownRequested.isCompleted)
        controller.handle.reportTerminalFailure(456)
        controller.handle.reportStatus(IDLE, SystemClock.uptimeMillis())
        manager.requestRecovery(controller.instanceId, Uuid.random())
        manager.requestStreamStop(CaptureAttemptId(controller.instanceId))
        scheduler.runCurrent()
        assertTrue(controller.commands.isEmpty())
        assertEquals(State.Failed(controller.instanceId, 123), manager.state.value)
        assertNull(takeNextStartIntent())
        manager.selectModule(first.id)
        assertFalse(openInitialModule())
        scheduler.runCurrent()
        assertNull(takeNextStartIntent())
        manager.restartModule(InstanceId(first.id))
        assertIs<State.Failed>(manager.state.value)
        destroyServiceAndReleaseCleanup(controller)
        awaitCleanupReportDrained(controller)
        assertEquals(State.Failed(controller.instanceId, 123), manager.state.value)
        manager.restartModule(controller.instanceId)
        val replacement = deliver(awaitStartIntent())
        assertNotEquals(controller.instanceId, replacement.instanceId)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun firstStatusQueuedWithFailurePublishesFailedDirectlyAndRetainsMessage() {
        val controller = open(reportIdle = false)
        val publications = mutableListOf<State>()
        testScope.launch(UnconfinedTestDispatcher(scheduler)) {
            manager.state.take(2).toList(publications)
        }
        assertEquals(listOf<State>(State.Opening), publications)

        controller.handle.reportStatus(IDLE, SystemClock.uptimeMillis())
        controller.handle.reportTerminalFailure(123)
        assertFalse(controller.handle.isAdmitted())
        assertEquals(State.Opening, manager.state.value)

        scheduler.runCurrent()
        val failed = State.Failed(controller.instanceId, 123)
        assertEquals(failed, manager.state.value)
        assertEquals(listOf(State.Opening, failed), publications)
        assertFalse(controller.handle.isAdmitted())
        assertTrue(controller.shutdownRequested.isCompleted)
    }

    @Test
    fun firstFailureFromUnresponsiveKeepsItsResourceThroughCleanup() {
        val controller = open()
        advanceClock(3001)
        assertEquals(State.Unresponsive(controller.instanceId, IDLE), manager.state.value)
        controller.handle.reportTerminalFailure(123)
        controller.handle.reportTerminalFailure(456)
        scheduler.runCurrent()
        val failed = State.Failed(controller.instanceId, 123)
        assertEquals(failed, manager.state.value)
        destroyServiceAndReleaseCleanup(controller)
        awaitCleanupReportDrained(controller)
        assertEquals(failed, manager.state.value)
    }

    @Test
    fun timelyReportCheckedAfterDeadlineCannotSupplyFailureDetails() {
        val controller = open(reportIdle = false)
        controller.handle.reportStatus(IDLE, SystemClock.uptimeMillis())
        controller.handle.reportTerminalFailure(123)
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(3001))
        scheduler.runCurrent()
        assertEquals(State.Failed(controller.instanceId), manager.state.value)
        assertFalse(controller.handle.isAdmitted())
    }

    @Test
    fun failureBeforeFirstValidStatusRemainsGeneric() {
        val controller = open(reportIdle = false)
        controller.handle.reportStatus(IDLE.copy(isStreaming = true), SystemClock.uptimeMillis())
        controller.handle.reportTerminalFailure(123)
        controller.handle.reportStatus(IDLE, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(State.Failed(controller.instanceId), manager.state.value)
        assertFalse(controller.handle.isAdmitted())
    }

    @Test
    fun terminalProblemReplacesWarningWithItsMessageResource() {
        val controller = open()
        notifications.errorUpdates.clear()
        controller.handle.reportStatus(IDLE.copy(error = Status.Error.Visible(messageRes = android.R.string.ok, offersRestart = false)), SystemClock.uptimeMillis())
        scheduler.runCurrent()
        controller.handle.reportTerminalFailure(123)
        scheduler.runCurrent()
        assertEquals(
            listOf<Pair<Int, ErrorContent?>>(
                1000 to ErrorContent.ModuleProblem(),
                1000 to ErrorContent.ModuleProblem(123)
            ),
            notifications.errorUpdates,
        )
        assertEquals(State.Failed(controller.instanceId, 123), manager.state.value)
    }

    @Test
    fun terminalProblemReplacesWarningWithSameGenericContent() {
        val controller = open()
        notifications.errorUpdates.clear()
        val warningStatus = IDLE.copy(error = Status.Error.Visible(messageRes = android.R.string.ok, offersRestart = false))
        val genericUpdate: Pair<Int, ErrorContent?> =
            NOTIFICATION_ID_MODULE_ERROR to ErrorContent.ModuleProblem()
        controller.handle.reportStatus(warningStatus, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(State.Running(controller.instanceId, warningStatus), manager.state.value)
        assertEquals(listOf(genericUpdate), notifications.errorUpdates)

        controller.handle.reportTerminalFailure()
        controller.handle.reportTerminalFailure(123)
        scheduler.runCurrent()
        assertEquals(State.Failed(controller.instanceId, null), manager.state.value)
        assertEquals(listOf(genericUpdate, genericUpdate), notifications.errorUpdates)
    }

    @Test
    fun throwingProblemProviderIsNotRetriedUntilAnotherEpisode() {
        val controller = open()
        notifications.errorUpdates.clear()
        val warningUpdate: Pair<Int, ErrorContent?> =
            NOTIFICATION_ID_MODULE_ERROR to ErrorContent.ModuleProblem()
        val clearUpdate = NOTIFICATION_ID_MODULE_ERROR to null
        notifications.onErrorUpdate = { if (it != null) throw IllegalStateException("delivery") }
        val error = IDLE.copy(error = Status.Error.Visible(messageRes = android.R.string.ok, offersRestart = false))
        controller.handle.reportStatus(error, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(State.Running(controller.instanceId, error), manager.state.value)
        assertTrue(controller.handle.isAdmitted())
        controller.handle.reportStatus(error.copy(error = Status.Error.Visible(messageRes = android.R.string.cancel, offersRestart = false)), SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(listOf(warningUpdate), notifications.errorUpdates)

        notifications.onErrorUpdate = { if (it == null) throw IllegalStateException("cancellation") }
        controller.handle.reportStatus(IDLE, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(State.Running(controller.instanceId, IDLE), manager.state.value)
        assertEquals(listOf(warningUpdate, clearUpdate), notifications.errorUpdates)

        val changedHealthyStatus = IDLE.copy(hasConsumer = true)
        controller.handle.reportStatus(changedHealthyStatus, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(State.Running(controller.instanceId, changedHealthyStatus), manager.state.value)
        assertEquals(listOf(warningUpdate, clearUpdate), notifications.errorUpdates)

        notifications.onErrorUpdate = {}
        controller.handle.reportStatus(error, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        controller.handle.reportStatus(IDLE, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(
            listOf(warningUpdate, clearUpdate, warningUpdate, clearUpdate),
            notifications.errorUpdates,
        )
    }
}
