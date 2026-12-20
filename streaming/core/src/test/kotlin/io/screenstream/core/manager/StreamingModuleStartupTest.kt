package io.screenstream.core.manager

import android.app.Notification
import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import io.screenstream.core.StreamingModuleManager.State
import io.screenstream.core.module.StreamingModule.CaptureAttemptId
import io.screenstream.core.module.StreamingModule.InstanceId
import io.screenstream.core.module.StreamingModuleNotifications.ForegroundAction
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowService
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
internal class StreamingModuleStartupTest : ManagerTestHost() {
    @Test
    fun startupWaitsForStatusAndDropsBusySelectionRestartAndCommands() {
        val controller = open(reportIdle = false)
        assertEquals(State.Opening, manager.state.value)
        assertFalse(openInitialModule())
        manager.selectModule(second.id)
        manager.restartModule(controller.instanceId)
        manager.requestRecovery(controller.instanceId, Uuid.random())
        manager.requestStreamStop(CaptureAttemptId(controller.instanceId))
        scheduler.runCurrent()
        assertTrue(controller.commands.isEmpty())
        assertNull(takeNextStartIntent())
        controller.handle.reportStatus(IDLE, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(State.Running(controller.instanceId, IDLE), manager.state.value)
    }

    @Test
    fun openingUsesOrdinaryDispatchAndPromotesBeforeControllerFactory() {
        assertFalse(openInitialModule())
        scheduler.runCurrent()
        // Production catches dispatch failures, so assert the observed boundary outside that call.
        assertEquals(1, dispatch.starts.size)
        assertEquals(0, dispatch.foregroundStarts)
        assertEquals(State.Opening, manager.state.value)
        assertTrue(controllers.isEmpty())
        assertTrue(notifications.foregroundActions.isEmpty())
        val start = checkNotNull(takeNextStartIntent())
        assertEquals(ComponentName(app, first.serviceClass), start.component)
        val host = createHost(start)
        val foregroundAtFactory = mutableListOf<Pair<Int, Boolean>>()
        ManagerHost.factory = { handle ->
            val service = shadowOf(host.get())
            foregroundAtFactory += service.lastForegroundNotificationId to service.isLastForegroundNotificationAttached
            newController(handle)
        }
        host.startCommand(0, 1)
        val controller = controllers.single()
        // Factory assertions must also remain outside the production startup catch.
        assertEquals(listOf(first.slot to true), foregroundAtFactory)
        assertEquals(first.id, controller.instanceId.moduleId)
        assertEquals(1, controller.startCalls)
        assertTrue(controller.handle.isAdmitted())
        assertEquals(1, notifications.foregroundActions.size)
        assertIs<ForegroundAction.Exit>(notifications.foregroundActions.single())
        assertFalse(shadowOf(host.get()).isStoppedBySelf)
        controller.handle.reportStatus(IDLE, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(State.Running(controller.instanceId, IDLE), manager.state.value)
        assertEquals(1, dispatch.starts.size)
        assertEquals(0, dispatch.foregroundStarts)
        assertEquals(first.slot, controller.handle.foregroundSlot.id)
        assertTrue(controller.commands.isEmpty())
    }

    // Change one part of a real start at a time so another guard cannot mask a bad match.
    @Test
    fun duplicateAndMalformedServiceDeliveriesDoNotCreateAnotherController() {
        openInitialModule()
        scheduler.runCurrent()
        val intent = checkNotNull(takeNextStartIntent())
        val keys = checkNotNull(intent.extras).keySet()
        val moduleKey = keys.single { intent.getStringExtra(it) == first.id.value }
        val uuidKey = keys.single { key ->
            intent.getStringExtra(key)?.let { Uuid.parseOrNull(it) } != null
        }
        val ignored = listOf(
            Intent(intent).setAction("unrelated"),
            Intent(intent).replaceExtras(null as android.os.Bundle?),
            Intent(intent).putExtra(moduleKey, second.id.value),
            Intent(intent).putExtra(uuidKey, "invalid"),
        )
        for (input in ignored) {
            val rejected = createHost(input).startCommand(0, 1)
            scheduler.runCurrent()
            val service = shadowOf(rejected.get())
            assertTrue(service.isStoppedBySelf)
            assertEquals(1, service.stopSelfResultId)
            assertTrue(controllers.isEmpty())
            assertTrue(notifications.foregroundActions.isEmpty())
            assertEquals(State.Opening, manager.state.value)
            destroyHost(rejected)
        }
        val host = createHost(intent)
        ManagerHost.factory = { handle -> newController(handle).also { it.onStart = { host.get().onStartCommand(intent, 0, 2) } } }
        host.startCommand(0, 1)
        val controller = controllers.single()
        assertEquals(1, controller.startCalls)
        host.startCommand(0, 4)
        assertEquals(listOf(controller), controllers)
        assertEquals(1, notifications.foregroundActions.size)
        assertEquals(1, controller.startCalls)
        controller.handle.reportStatus(IDLE, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertTrue(controller.handle.isAdmitted())
        assertEquals(State.Running(controller.instanceId, IDLE), manager.state.value)
    }

    // Defensive input: Android normally delivers a start to its addressed component.
    @Test
    fun wrongServiceRejectsBeforeFactoryAndFailsOpening() {
        openInitialModule()
        scheduler.runCurrent()
        val intent = checkNotNull(takeNextStartIntent())
        val host = Robolectric.buildService(OtherManagerHost::class.java, intent).create().also { services.add(it) }
        host.startCommand(0, 1)
        scheduler.runCurrent()
        assertTrue(controllers.isEmpty())
        assertTrue(notifications.foregroundActions.isEmpty())
        val failed = assertIs<State.Failed>(manager.state.value)
        assertEquals(first.id, failed.instanceId.moduleId)
        assertNull(failed.messageResource)
    }

    @Test
    fun wrongComponentOnTheExpectedServiceRejectsTheLaunch() {
        openInitialModule()
        val intent = awaitStartIntent()
        val host = createHost(intent)
        val wrongComponent = Intent(intent).setClass(app, OtherManagerHost::class.java)
        deliverStartCommand(host, wrongComponent, 1)
        scheduler.runCurrent()
        assertTrue(controllers.isEmpty())
        assertTrue(notifications.foregroundActions.isEmpty())
        val failed = assertIs<State.Failed>(manager.state.value)
        assertEquals(first.id, failed.instanceId.moduleId)
        assertNull(failed.messageResource)
    }

    @Test
    fun factoryFailureUsesGenericFailure() {
        var calls = 0
        ManagerHost.factory = {
            calls++
            throw IllegalStateException("factory")
        }
        openInitialModule()
        scheduler.runCurrent()
        createHost(checkNotNull(takeNextStartIntent())).startCommand(0, 1)
        scheduler.runCurrent()
        assertEquals(1, calls)
        assertNull(assertIs<State.Failed>(manager.state.value).messageResource)
        assertNoRetry()
    }

    // Defensive input: a conforming factory returns a Controller with the handle identity.
    @Test
    fun mismatchedControllerIsOwnedAndShutDownWithoutStarting() {
        ManagerHost.factory = { handle ->
            newController(handle, InstanceId(handle.instanceId.moduleId))
        }
        open(reportIdle = false)
        scheduler.runCurrent()
        assertEquals(0, controllers.single().startCalls)
        assertTrue(controllers.single().shutdownRequested.isCompleted)
        assertFalse(controllers.single().handle.isAdmitted())
        assertEquals(State.Failed(controllers.single().handle.instanceId), manager.state.value)
        awaitCheckpoint(controllers.single().cleanupEntered)
        assertNoRetry()
    }

    @Test
    fun synchronousStatusDuringStartIsAccepted() {
        ManagerHost.factory = { handle ->
            newController(handle).also {
                it.onStart = { handle.reportStatus(IDLE, SystemClock.uptimeMillis()) }
            }
        }
        val controller = open(reportIdle = false)
        assertEquals(State.Running(controller.instanceId, IDLE), manager.state.value)
    }

    @Test
    fun failureDuringStartClosesAdmissionBeforeFirstStatusAndUsesGenericMessage() {
        ManagerHost.factory = { handle ->
            newController(handle).also {
                it.onStart = { handle.reportTerminalFailure(123) }
            }
        }
        val controller = open(reportIdle = false)
        assertEquals(1, controller.startCalls)
        assertFalse(controller.handle.isAdmitted())
        assertTrue(controller.shutdownRequested.isCompleted)
        assertEquals(State.Failed(controller.instanceId), manager.state.value)
        assertNoRetry()
    }

    @Test
    fun startExceptionRetainsControllerForCleanupAndUsesGenericFailure() {
        ManagerHost.factory = { handle ->
            newController(handle).also {
                it.onStart = { throw IllegalStateException("start") }
            }
        }
        val controller = open(reportIdle = false)
        assertEquals(1, controller.startCalls)
        assertTrue(controller.shutdownRequested.isCompleted)
        awaitCheckpoint(controller.cleanupEntered)
        assertNoRetry()
        assertFalse(controller.handle.isAdmitted())
        assertEquals(State.Failed(controller.instanceId), manager.state.value)
    }

    // Supplied defensive dispatch failure, not qualification of Android ordinary-start restrictions.
    @Test
    fun throwingStartServiceFailsOpeningAndAllowsExplicitRestart() {
        assertRestartAfterDispatchFailure {
            throw IllegalStateException("Service start rejected")
        }
    }

    @Test
    fun nullStartServiceResultFailsOpeningAndAllowsExplicitRestart() {
        assertRestartAfterDispatchFailure { null }
    }

    private fun assertRestartAfterDispatchFailure(rejectDispatch: () -> ComponentName?) {
        dispatch.onDispatch = { rejectDispatch() }
        val before = SystemClock.elapsedRealtime()
        openInitialModule()
        scheduler.runCurrent()
        val failed = assertIs<State.Failed>(manager.state.value)
        assertEquals(1, dispatch.starts.size)
        assertEquals(0, dispatch.foregroundStarts)
        assertEquals(first.id, failed.instanceId.moduleId)
        assertNull(failed.messageResource)
        assertTrue(controllers.isEmpty())
        assertNull(takeNextStartIntent())
        assertEquals(before, SystemClock.elapsedRealtime())
        assertTrue(notifications.foregroundActions.isEmpty())
        assertNoRetry()
        dispatch.onDispatch = null
        val retryAt = SystemClock.elapsedRealtime()
        manager.restartModule(failed.instanceId)
        val restarted = deliver(awaitStartIntent())
        assertNotEquals(failed.instanceId, restarted.instanceId)
        assertEquals(first.id, restarted.instanceId.moduleId)
        assertEquals(State.Running(restarted.instanceId, IDLE), manager.state.value)
        assertEquals(2, dispatch.starts.size)
        assertEquals(0, dispatch.foregroundStarts)
        assertEquals(retryAt, SystemClock.elapsedRealtime())
    }

    @Test
    fun onlyTheLatestFailedIdentityCanRetryAfterRepeatedRejections() {
        dispatch.onDispatch = { null }
        openInitialModule()
        scheduler.runCurrent()
        val original = assertIs<State.Failed>(manager.state.value)
        manager.restartModule(original.instanceId)
        val next = awaitResult("failed restart") { manager.state.value as? State.Failed }
        assertNotEquals(original.instanceId.uuid, next.instanceId.uuid)
        assertEquals(2, dispatch.starts.size)
        dispatch.onDispatch = null
        manager.restartModule(original.instanceId)
        scheduler.runCurrent()
        assertNull(takeNextStartIntent())
        assertEquals(next, manager.state.value)

        manager.restartModule(next.instanceId)
        val controller = deliver(awaitStartIntent())
        assertNotEquals(next.instanceId.uuid, controller.instanceId.uuid)
        assertEquals(first.id, controller.instanceId.moduleId)
        assertEquals(State.Running(controller.instanceId, IDLE), manager.state.value)
    }

    private fun assertNoRetry() {
        val failed = assertIs<State.Failed>(manager.state.value)
        val attempts = dispatch.starts.size
        advanceClock(3001, deepSleep = true)
        assertEquals(failed, manager.state.value)
        assertEquals(attempts, dispatch.starts.size)
        assertEquals(0, dispatch.foregroundStarts)
        assertNull(takeNextStartIntent())
    }

    // Supplied ordinary dispatch rejection after the Activity stops during preparation.
    @Test
    fun suppliedDispatchRejectionWhenActivityStopsBeforeServiceStartFailsWithoutRetry() {
        Robolectric.buildActivity(ComponentActivity::class.java).use { activity ->
            activity.setup()
            val statesAtDispatch = mutableListOf<Lifecycle.State>()
            dispatch.onDispatch = {
                statesAtDispatch.add(activity.get().lifecycle.currentState)
                throw IllegalStateException("Supplied ordinary Service dispatch rejection")
            }
            assertEquals(Lifecycle.State.RESUMED, activity.get().lifecycle.currentState)
            openInitialModule()
            assertEquals(State.Opening, manager.state.value)
            assertTrue(statesAtDispatch.isEmpty())

            activity.pause().stop()
            scheduler.runCurrent()

            assertEquals(listOf(Lifecycle.State.CREATED), statesAtDispatch)
            assertEquals(0, dispatch.foregroundStarts)
            val failed = assertIs<State.Failed>(manager.state.value)
            assertEquals(first.id, failed.instanceId.moduleId)
            assertNull(failed.messageResource)
            assertTrue(controllers.isEmpty())
            assertTrue(notifications.foregroundActions.isEmpty())
            assertNull(takeNextStartIntent())
            assertNoRetry()
        }
    }

    // Robolectric supplies admission after the Activity has stopped.
    @Test
    fun permittedServiceDeliveryCanOpenAfterActivityStops() {
        assertStartupAfterActivityStops(rejectPromotion = false)
    }

    // A supplied foreground rejection exercises Core's response to the dispatch/delivery gap.
    @Test
    fun suppliedPromotionRejectionAfterActivityStopsFailsWithoutRetry() {
        assertStartupAfterActivityStops(rejectPromotion = true)
    }

    private fun assertStartupAfterActivityStops(rejectPromotion: Boolean) {
        Robolectric.buildActivity(ComponentActivity::class.java).use { activity ->
            activity.setup()
            assertEquals(Lifecycle.State.RESUMED, activity.get().lifecycle.currentState)
            openInitialModule()
            val start = awaitStartIntent()
            assertEquals(ComponentName(app, first.serviceClass), start.component)
            assertEquals(State.Opening, manager.state.value)

            activity.pause().stop()
            assertEquals(Lifecycle.State.CREATED, activity.get().lifecycle.currentState)
            val host = createHost(start)
            val service = shadowOf(host.get())
            if (rejectPromotion) service.setThrowInStartForeground(IllegalStateException("Supplied promotion rejection"))
            host.startCommand(0, 1)
            if (rejectPromotion) {
                scheduler.runCurrent()
                val failed = assertIs<State.Failed>(manager.state.value)
                assertEquals(first.id, failed.instanceId.moduleId)
                assertNull(failed.messageResource)
                assertTrue(controllers.isEmpty())
                assertTrue(service.isStoppedBySelf)
                assertNoRetry()
            } else {
                val controller = controllers.single()
                controller.handle.reportStatus(IDLE, SystemClock.uptimeMillis())
                scheduler.runCurrent()
                assertEquals(1, controller.startCalls)
                assertEquals(first.slot, service.lastForegroundNotificationId)
                assertEquals(State.Running(controller.instanceId, IDLE), manager.state.value)
            }
            assertNull(takeNextStartIntent())
        }
    }

    @Test
    @Config(shadows = [PendingStartServiceShadow::class])
    fun waitingNotificationConstructionFailureCanBeRetriedExplicitly() {
        assertWaitingForegroundFailure(buildFailure = true)
    }

    @Test
    @Config(shadows = [PendingStartServiceShadow::class])
    fun waitingPlatformPromotionFailureCanBeRetriedExplicitly() {
        assertWaitingForegroundFailure(buildFailure = false)
    }

    private fun assertWaitingForegroundFailure(buildFailure: Boolean) {
        openInitialModule()
        scheduler.runCurrent()
        val host = createHost(checkNotNull(takeNextStartIntent()))
        val service = assertIs<PendingStartServiceShadow>(shadowOf(host.get()))
        service.latestStartId = 1
        val failure = IllegalStateException("waiting foreground")
        if (buildFailure) notifications.buildFailure = failure else shadowOf(host.get()).setThrowInStartForeground(failure)
        host.startCommand(0, 1)
        scheduler.runCurrent()
        val failed = assertIs<State.Failed>(manager.state.value)
        assertEquals(first.id, failed.instanceId.moduleId)
        assertNull(failed.messageResource)
        assertIs<ForegroundAction.Exit>(notifications.foregroundActions.single())
        assertEquals(if (buildFailure) 0 else 1, service.promotionAttempts)
        assertEquals(listOf(1), service.conditionalStopIds)
        assertTrue(controllers.isEmpty())
        assertTrue(shadowOf(host.get()).isStoppedBySelf)
        assertFalse(host.get().enterCaptureForeground(CaptureAttemptId(failed.instanceId), requiresMicrophoneType = false))
        assertNoRetry()
        notifications.buildFailure = null
        destroyHost(host)
        manager.restartModule(failed.instanceId)
        scheduler.runCurrent()
        val restarted = deliver(awaitStartIntent())
        assertNotEquals(failed.instanceId, restarted.instanceId)
        assertEquals(first.id, restarted.instanceId.moduleId)
        assertIs<ForegroundAction.Exit>(notifications.foregroundActions.last())
        assertTrue(shadowOf(services.single().get()).isLastForegroundNotificationAttached)
        assertEquals(1, restarted.startCalls)
        assertEquals(State.Running(restarted.instanceId, IDLE), manager.state.value)
    }

    @Test
    fun undeliveredServiceStartTimesOutBeforeLateDelivery() {
        openInitialModule()
        val start = awaitStartIntent()
        advanceClock(3000)
        assertEquals(State.Opening, manager.state.value)
        advanceClock(1)
        val failed = assertIs<State.Failed>(manager.state.value)
        assertEquals(first.id, failed.instanceId.moduleId)
        assertNull(failed.messageResource)

        val host = createHost(start).startCommand(0, 1)
        scheduler.runCurrent()
        val service = shadowOf(host.get())
        assertTrue(service.isStoppedBySelf)
        assertEquals(1, service.stopSelfResultId)
        assertNull(service.lastForegroundNotification)
        assertTrue(controllers.isEmpty())
        assertTrue(notifications.foregroundActions.isEmpty())
        assertEquals(failed, manager.state.value)
        assertEquals(1, dispatch.starts.size)
        assertNull(takeNextStartIntent())
    }

    @Test
    fun elapsedStartupDeadlineExpiresAfterDeepSleepBeforeLateServiceDelivery() {
        openInitialModule()
        scheduler.runCurrent()
        val intent = checkNotNull(takeNextStartIntent())
        val uptime = SystemClock.uptimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(3001))
        assertEquals(uptime, SystemClock.uptimeMillis())
        assertEquals(elapsed + 3001, SystemClock.elapsedRealtime())
        assertEquals(State.Opening, manager.state.value)
        val host = createHost(intent)
        host.startCommand(0, 1)
        scheduler.runCurrent()
        // Delivery wakes the elapsed-time check without advancing the scheduler timeout.
        assertTrue(controllers.isEmpty())
        assertTrue(notifications.foregroundActions.isEmpty())
        val service = shadowOf(host.get())
        assertNull(service.lastForegroundNotification)
        assertTrue(service.isStoppedBySelf)
        assertEquals(1, service.stopSelfResultId)
        val failed = assertIs<State.Failed>(manager.state.value)
        assertEquals(first.id, failed.instanceId.moduleId)
        assertNull(failed.messageResource)
    }

    @Test
    fun deadlineDuringWaitingNotificationPreventsPromotionAndExactRestartSucceeds() {
        openInitialModule()
        val host = createHost(awaitStartIntent())
        val before = SystemClock.elapsedRealtime()
        notifications.onForegroundBuilt = { ShadowSystemClock.advanceBy(Duration.ofMillis(3001)) }
        host.startCommand(0, 1)

        assertEquals(3001L, SystemClock.elapsedRealtime() - before)
        assertIs<ForegroundAction.Exit>(notifications.foregroundActions.single())
        val service = shadowOf(host.get())
        assertNull(service.lastForegroundNotification)
        assertTrue(service.isStoppedBySelf)
        assertTrue(controllers.isEmpty())

        scheduler.runCurrent()
        val failed = assertIs<State.Failed>(manager.state.value)
        assertEquals(first.id, failed.instanceId.moduleId)
        assertNull(failed.messageResource)
        assertNull(takeNextStartIntent())

        notifications.onForegroundBuilt = {}
        destroyHost(host)
        manager.restartModule(failed.instanceId)
        val restarted = deliver(awaitStartIntent())
        assertNotEquals(failed.instanceId, restarted.instanceId)
        assertEquals(first.id, restarted.instanceId.moduleId)
        assertEquals(1, restarted.startCalls)
        assertEquals(State.Running(restarted.instanceId, IDLE), manager.state.value)
    }

    @Test
    fun timeSpentInOrdinaryDispatchCountsTowardsFirstStatus() {
        dispatch.onDispatch = { intent ->
            ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(1000))
            app.startService(intent)
        }
        val controller = open(reportIdle = false)
        advanceClock(2000, deepSleep = true)
        assertTrue(controller.handle.isAdmitted())
        assertEquals(State.Opening, manager.state.value)
        advanceClock(1, deepSleep = true)
        assertFalse(controller.handle.isAdmitted())
        assertEquals(State.Failed(controller.instanceId), manager.state.value)
        assertTrue(controller.shutdownRequested.isCompleted)
    }

    @Test
    fun expiredFactoryResultEntersCleanupWithoutStarting() {
        ManagerHost.factory = { handle ->
            ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(3001))
            newController(handle)
        }
        val controller = open(reportIdle = false)
        assertFalse(controller.handle.isAdmitted())
        assertEquals(0, controller.startCalls)
        assertTrue(controller.shutdownRequested.isCompleted)
        scheduler.advanceTimeBy(3001.milliseconds)
        scheduler.runCurrent()
        assertEquals(State.Failed(controller.instanceId), manager.state.value)
        awaitCheckpoint(controller.cleanupEntered)
    }

    @Test
    fun exitUsesShutdownTimeWhenFactoryReturnsAfterStartupExpires() {
        ManagerHost.factory = { handle ->
            ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(3001))
            newController(handle)
        }
        openInitialModule()
        createHost(awaitStartIntent()).startCommand(0, 1)
        val controller = controllers.single()
        assertEquals(0, controller.startCalls)
        assertTrue(controller.shutdownRequested.isCompleted)
        assertEquals(State.Opening, manager.state.value)

        // Let time pass between the direct shutdown request and the queued startup timeout check.
        ShadowSystemClock.advanceBy(Duration.ofMillis(500))
        scheduler.runCurrent()
        assertEquals(State.Failed(controller.instanceId), manager.state.value)
        awaitCheckpoint(controller.cleanupEntered, "cleanup after factory expiry")
        assertTrue(manager.exit())
        scheduler.runCurrent()
        advanceClock(2499)
        assertEquals(State.Closing, manager.state.value)
        advanceClock(1)
        assertEquals(State.Closed, manager.state.value)
        assertFalse(controller.cleanup.isCompleted)
    }

    @Test
    fun firstStatusAtDeadlineIsAccepted() {
        val controller = open(reportIdle = false)
        ShadowSystemClock.advanceBy(Duration.ofMillis(3000))
        controller.handle.reportStatus(IDLE, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(State.Running(controller.instanceId, IDLE), manager.state.value)
        advanceClock(3001, deepSleep = true)
        assertTrue(controller.handle.isAdmitted())
    }

    @Test
    fun missingFirstStatusFailsAndShutsDownAfterElapsedOnlySleep() {
        val controller = open(reportIdle = false)
        val uptime = SystemClock.uptimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(3000))
        assertEquals(uptime, SystemClock.uptimeMillis())
        assertEquals(elapsed + 3000, SystemClock.elapsedRealtime())
        scheduler.advanceTimeBy(3000.milliseconds)
        scheduler.runCurrent()
        assertEquals(State.Opening, manager.state.value)
        assertTrue(controller.handle.isAdmitted())
        assertFalse(controller.shutdownRequested.isCompleted)

        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(1))
        assertEquals(uptime, SystemClock.uptimeMillis())
        assertEquals(elapsed + 3001, SystemClock.elapsedRealtime())
        assertFalse(controller.handle.isAdmitted())
        assertEquals(State.Opening, manager.state.value)
        scheduler.advanceTimeBy(1.milliseconds)
        scheduler.runCurrent()
        assertEquals(State.Failed(controller.instanceId), manager.state.value)
        assertFalse(controller.handle.isAdmitted())
        assertTrue(controller.shutdownRequested.isCompleted)
        assertNull(takeNextStartIntent())
    }

    @Test
    fun lateFirstStatusCannotRestoreExpiredStartupAdmission() {
        val controller = open(reportIdle = false)
        ShadowSystemClock.advanceBy(Duration.ofMillis(3001))
        controller.handle.reportStatus(IDLE, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(State.Opening, manager.state.value)
        scheduler.advanceTimeBy(3001.milliseconds)
        scheduler.runCurrent()
        assertEquals(State.Failed(controller.instanceId), manager.state.value)
        assertFalse(controller.handle.isAdmitted())
        assertTrue(controller.shutdownRequested.isCompleted)
    }

    @Test
    fun startupFailureAppliedAfterSleepRemainsGenericAndDoesNotRetry() {
        val controller = open(reportIdle = false)
        val uptime = SystemClock.uptimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        controller.handle.reportTerminalFailure(123)
        assertFalse(controller.handle.isAdmitted())
        assertEquals(State.Opening, manager.state.value)

        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(3001))
        assertEquals(uptime, SystemClock.uptimeMillis())
        assertEquals(elapsed + 3001, SystemClock.elapsedRealtime())
        scheduler.runCurrent()
        assertEquals(State.Failed(controller.instanceId), manager.state.value)
        assertTrue(controller.shutdownRequested.isCompleted)
        assertNull(takeNextStartIntent())
    }

    @Test
    fun firstStatusQueuedBeforeExpiryFailsStartupWhenCheckedAfterDeadline() {
        val controller = open(reportIdle = false)
        ShadowSystemClock.advanceBy(Duration.ofMillis(2999))
        controller.handle.reportStatus(IDLE, SystemClock.uptimeMillis())
        assertTrue(controller.handle.isAdmitted())
        assertEquals(State.Opening, manager.state.value)
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(2))
        scheduler.runCurrent()
        assertEquals(State.Failed(controller.instanceId), manager.state.value)
        assertFalse(controller.handle.isAdmitted())
        assertTrue(controller.shutdownRequested.isCompleted)
    }

    @Test
    fun exitFromFactoryRetainsReturnedControllerForCleanupWithoutStartingIt() {
        ManagerHost.factory = { handle ->
            manager.exit()
            newController(handle)
        }
        val controller = open(reportIdle = false)
        assertEquals(0, controller.startCalls)
        assertTrue(controller.shutdownRequested.isCompleted)
        assertFalse(controller.handle.isAdmitted())
        assertEquals(State.Closing, manager.state.value)
        destroyServiceAndReleaseCleanup(controller)
        awaitClosed()
        assertEquals(State.Closed, manager.state.value)
    }

    @Test
    fun exitBeforeServiceDeliveryPreventsFactory() {
        openInitialModule()
        scheduler.runCurrent()
        val stale = checkNotNull(takeNextStartIntent())
        assertTrue(manager.exit())
        assertEquals(State.Closing, manager.state.value)
        val host = createHost(stale)
        host.startCommand(0, 1)
        scheduler.runCurrent()
        assertTrue(controllers.isEmpty())
        assertTrue(notifications.foregroundActions.isEmpty())
        val service = shadowOf(host.get())
        assertNull(service.lastForegroundNotification)
        assertTrue(service.isStoppedBySelf)
        assertEquals(1, service.stopSelfResultId)
        awaitClosed()
    }

    // Supplied Android conditional-stop result; the default Robolectric shadow always returns true.
    @Test
    @Config(shadows = [PendingStartServiceShadow::class])
    fun rejectedOlderStartRetainsHostForNewerPendingDelivery() {
        openInitialModule()
        scheduler.runCurrent()
        val stale = checkNotNull(takeNextStartIntent())
        val beforeExit = SystemClock.elapsedRealtime()
        assertTrue(manager.exit())
        awaitClosed()
        assertEquals(State.Closed, manager.state.value)
        assertEquals(beforeExit, SystemClock.elapsedRealtime())
        manager.enterApp()
        openInitialModule()
        scheduler.runCurrent()
        val current = checkNotNull(takeNextStartIntent())
        val host = createHost(stale)
        val service = assertIs<PendingStartServiceShadow>(shadowOf(host.get()))
        // Both starts are accepted before Android delivers the older one to this fresh host.
        service.latestStartId = 2
        host.startCommand(0, 1)
        assertEquals(listOf(1), service.conditionalStopIds)
        assertFalse(service.isStoppedBySelf)
        assertNull(service.lastForegroundNotification)
        assertTrue(notifications.foregroundActions.isEmpty())
        assertTrue(controllers.isEmpty())
        assertEquals(State.Opening, manager.state.value)
        // Deliver the newer start to the same Service.
        deliverStartCommand(host, current, startId = 2)
        val controller = controllers.single()
        assertEquals(first.id, controller.instanceId.moduleId)
        assertEquals(1, controller.startCalls)
        assertTrue(controller.handle.isAdmitted())
        assertEquals(first.slot, service.lastForegroundNotificationId)
        assertTrue(service.isLastForegroundNotificationAttached)
        assertFalse(service.isStoppedBySelf)
        assertEquals(listOf(1), service.conditionalStopIds)
        controller.handle.reportStatus(IDLE, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(State.Running(controller.instanceId, IDLE), manager.state.value)
    }

    @Test
    @Config(shadows = [PendingStartServiceShadow::class])
    fun newerStartCanPromoteOnRetainedServiceAfterWaitingNotificationBuildFailure() {
        assertRestartOnRetainedService(buildFailure = true)
    }

    @Test
    @Config(shadows = [PendingStartServiceShadow::class])
    fun newerStartCannotPromoteAgainOnRetainedServiceAfterForegroundAdmissionCloses() {
        assertRestartOnRetainedService(buildFailure = false)
    }

    private fun assertRestartOnRetainedService(buildFailure: Boolean) {
        openInitialModule()
        val firstStart = awaitStartIntent()
        // Supply a duplicate start and a rejected conditional stop to keep the same Service alive.
        checkNotNull(app.startService(Intent(firstStart)))
        val duplicateStart = checkNotNull(takeNextStartIntent())
        val host = createHost(firstStart)
        val service = assertIs<PendingStartServiceShadow>(shadowOf(host.get()))
        service.latestStartId = 2
        if (buildFailure) notifications.buildFailure = IllegalStateException("Initial Exit")
        else service.setThrowInStartForeground(IllegalStateException("Supplied promotion failure"))
        host.startCommand(0, 1)
        scheduler.runCurrent()
        val failed = assertIs<State.Failed>(manager.state.value)
        assertEquals(first.id, failed.instanceId.moduleId)
        assertNull(failed.messageResource)
        assertIs<ForegroundAction.Exit>(notifications.foregroundActions.single())
        assertEquals(if (buildFailure) 0 else 1, service.promotionAttempts)
        assertEquals(listOf(1), service.conditionalStopIds)
        assertFalse(service.isStoppedBySelf)
        assertTrue(controllers.isEmpty())

        notifications.buildFailure = null
        service.setThrowInStartForeground(null)
        manager.restartModule(failed.instanceId)
        val newerStart = awaitStartIntent()
        service.latestStartId = 3
        deliverStartCommand(host, duplicateStart, startId = 2)
        assertEquals(listOf(1, 2), service.conditionalStopIds)
        assertFalse(service.isStoppedBySelf)
        deliverStartCommand(host, newerStart, startId = 3)
        scheduler.runCurrent()

        assertEquals(1, service.promotionAttempts)
        if (buildFailure) {
            val restarted = controllers.single()
            assertNotEquals(failed.instanceId, restarted.instanceId)
            assertEquals(first.id, restarted.instanceId.moduleId)
            assertEquals(1, restarted.startCalls)
            assertTrue(service.isLastForegroundNotificationAttached)
            assertEquals(listOf(1, 2), service.conditionalStopIds)
            assertFalse(service.isStoppedBySelf)
            restarted.handle.reportStatus(IDLE, SystemClock.uptimeMillis())
            scheduler.runCurrent()
            assertEquals(State.Running(restarted.instanceId, IDLE), manager.state.value)
        } else {
            val newerFailure = assertIs<State.Failed>(manager.state.value)
            assertNotEquals(failed.instanceId, newerFailure.instanceId)
            assertEquals(first.id, newerFailure.instanceId.moduleId)
            assertNull(newerFailure.messageResource)
            assertTrue(controllers.isEmpty())
            assertEquals(listOf(1, 2, 3), service.conditionalStopIds)
            assertTrue(service.isStoppedBySelf)
        }
        assertNull(takeNextStartIntent())
    }
}

@Implements(Service::class)
internal class PendingStartServiceShadow : ShadowService() {
    var latestStartId: Int = 0
    val conditionalStopIds = mutableListOf<Int>()
    var promotionAttempts = 0
        private set

    @Implementation
    override fun startForeground(id: Int, notification: Notification) {
        promotionAttempts++
        super.startForeground(id, notification)
    }

    @Implementation
    override fun stopSelfResult(startId: Int): Boolean {
        conditionalStopIds.add(startId)
        return startId == latestStartId && super.stopSelfResult(startId)
    }
}
