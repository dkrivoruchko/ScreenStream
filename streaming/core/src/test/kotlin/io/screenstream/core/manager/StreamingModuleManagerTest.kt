package io.screenstream.core.manager

import android.app.Application
import android.app.Notification
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.lifecycle.Lifecycle
import io.screenstream.core.CoreKoinTestRule
import io.screenstream.core.StreamingModuleManager
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModuleNotifications
import io.screenstream.core.module.StreamingModuleNotifications.Companion.NOTIFICATION_ID_MODULE_ERROR
import io.screenstream.core.module.StreamingModuleService
import io.screenstream.core.settings.CoreSettingsTestContext
import io.screenstream.core.settings.StreamingSettingsStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.koin.core.context.loadKoinModules
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowService
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
internal class StreamingModuleManagerTest {
    @get:Rule(order = Int.MIN_VALUE)
    val koin = CoreKoinTestRule()

    @get:Rule
    val temporaryFolder = TemporaryFolder()
    private val scheduler = TestCoroutineScheduler()
    private val dispatcher = StandardTestDispatcher(scheduler)
    private val testScope = CoroutineScope(SupervisorJob() + dispatcher)
    private val notifications = Notifications()
    private val services = mutableListOf<ServiceController<out StreamingModuleService>>()
    private val controllers = mutableListOf<FakeController>()
    private lateinit var settings: StreamingSettingsStore
    private lateinit var manager: StreamingModuleManagerImpl
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val first = Descriptor("first", 20)
    private val second = Descriptor("second", 10)

    @Before
    fun setUp() {
        settings = StreamingSettingsStore(CoreSettingsTestContext(app, temporaryFolder.newFolder()))
        manager = newManager(listOf(first, second))
        loadKoinModules(module {
            single { manager }
            single<StreamingModuleNotifications> { notifications }
        })
        ManagerHost.factory = { handle -> newController(handle) }
    }

    @After
    fun tearDown() {
        notifications.onErrorUpdate = {}
        try {
            if (::manager.isInitialized) {
                manager.exit()
                controllers.forEach { it.cleanup.complete(true) }
                controllers.forEach(::awaitCleanupReportDrained)
                awaitClosed()
            }
        } finally {
            controllers.forEach { it.cleanup.complete(true) }
            testScope.cancel()
            services.toList().asReversed().forEach(::destroyHost)
            scheduler.runCurrent()
            ManagerHost.factory = { error("No test factory installed") }
        }
    }

    // Cases: CORE-MGR-01
    @Test
    fun catalogIsSortedCopiedAndRejectsInvalidRegistrations() {
        val source = mutableListOf<StreamingModule>(second, first)
        val catalog = newManager(source).modules
        source.clear()
        assertEquals(listOf(first, second), catalog)
        assertFailsWith<UnsupportedOperationException> { (catalog as MutableList).clear() }
        val nonblank = first.copy(name = " module / encoded ")
        assertEquals(listOf(nonblank), newManager(listOf(nonblank)).modules)
        assertFailsWith<IllegalArgumentException> { newManager(emptyList()) }
        assertFailsWith<IllegalArgumentException> { newManager(listOf(first.copy(name = ""))) }
        assertFailsWith<IllegalArgumentException> { newManager(listOf(first.copy(name = " \t\n"))) }
        assertFailsWith<IllegalArgumentException> { newManager(listOf(first, first)) }
        assertFailsWith<IllegalArgumentException> { newManager(listOf(first.copy(slot = 0))) }
        assertFailsWith<IllegalArgumentException> { newManager(listOf(first.copy(slot = 1000))) }
        assertFailsWith<IllegalArgumentException> { newManager(listOf(first, second.copy(slot = 401))) }
        assertFailsWith<IllegalArgumentException> { newManager(listOf(first, second.copy(service = OtherManagerHost::class.java))) }
    }

    // Cases: CORE-MGR-02, CORE-MGR-03, CORE-MGR-04
    @Test
    fun unknownSelectionDoesNothingAndInitialNullUsesHighestPriority() {
        manager.restartModule(StreamingModule.InstanceId(first.id))
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.NoModule, manager.state.value)
        assertNull(nextStart())
        assertFalse(selectModule(StreamingModule.Id("missing")))
        assertEquals(StreamingModuleManager.State.NoModule, manager.state.value)
        assertNull(shadowOf(app).nextStartedService)
        assertTrue(selectModule())
        assertEquals(StreamingModuleManager.State.Opening, manager.state.value)
        val controller = deliverSelection()
        assertEquals(first.id, controller.instanceId.moduleId)
        assertEquals(StreamingModuleManager.State.Running(controller.instanceId, IDLE), manager.state.value)
        assertSavedSelection(first.id)
        assertFalse(selectModule(first.id))
        assertFalse(selectModule())
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Running(controller.instanceId, IDLE), manager.state.value)
        assertTrue(controller.handle.isCurrent())
        assertFalse(controller.shutdown.isCompleted)
        assertNull(nextStart())
    }

    // Cases: CORE-MGR-02
    @Test
    fun initialExplicitSelectionOverridesAndPersistsDifferentSavedSelection() {
        runBlocking {
            withTimeout(5.seconds) {
                settings.updateData { copy(selectedModuleId = first.id) }
            }
        }
        assertFalse(selectModule(second.id))
        scheduler.runCurrent()
        val controller = deliver(checkNotNull(nextStart()))
        assertEquals(second.id, controller.instanceId.moduleId)
        assertEquals(StreamingModuleManager.State.Running(controller.instanceId, IDLE), manager.state.value)
        assertSavedSelection(second.id)
    }

    // Cases: CORE-MGR-02
    @Test
    fun initialNullUsesAvailableSavedSelection() {
        runBlocking {
            withTimeout(5.seconds) {
                settings.updateData { copy(selectedModuleId = second.id) }
            }
        }
        assertFalse(selectModule())
        assertEquals(second.id, deliverSelection().instanceId.moduleId)
    }

    // Cases: CORE-MGR-02
    @Test
    fun unavailableSavedSelectionFallsBack() {
        val settingsScheduler = holdSettingsReads()
        val removed = StreamingModule.Id("removed")
        val seeded = testScope.async {
            settings.updateData { copy(selectedModuleId = removed) }
        }
        awaitCheckpoint(seeded) { settingsScheduler.runCurrent() }
        val opening = testScope.async { manager.selectModule() }
        assertFalse(awaitCheckpoint(opening) { settingsScheduler.runCurrent() })
        val controller = deliverSelection()
        assertEquals(first.id, controller.instanceId.moduleId)
        assertEquals(StreamingModuleManager.State.Running(controller.instanceId, IDLE), manager.state.value)
        settingsScheduler.advanceUntilIdle()
        scheduler.runCurrent()
        val savedAfterFallback = testScope.async {
            // A settings edit on the same store acknowledges any previously submitted write.
            settings.updateData { copy(screenCaptureEducationCompleted = true) }
            settings.read().selectedModuleId
        }
        assertEquals(removed, awaitCheckpoint(savedAfterFallback) { settingsScheduler.runCurrent() })
    }

    // Cases: CORE-MGR-16
    @Test
    fun stateReturnsTheSameFlowThroughoutOpening() {
        val publicManager: StreamingModuleManager = manager
        val state = publicManager.state
        assertEquals(StreamingModuleManager.State.NoModule, state.value)

        val controller = open()
        assertSame(state, publicManager.state)
        assertEquals(StreamingModuleManager.State.Running(controller.instanceId, IDLE), state.value)
    }

    // Cases: CORE-MGR-03, CORE-MGR-04, CORE-MGR-05, CORE-MGR-09
    @Test
    fun startupWaitsForStatusAndDropsBusySelectionRestartAndCommands() {
        val controller = open(report = false)
        assertEquals(StreamingModuleManager.State.Opening, manager.state.value)
        assertFalse(selectModule(second.id))
        manager.restartModule(controller.instanceId)
        manager.requestStreamStart(controller.instanceId)
        manager.requestRecovery(controller.instanceId, Uuid.random())
        manager.requestStreamStop(StreamingModule.CaptureAttemptId(controller.instanceId))
        scheduler.runCurrent()
        assertTrue(controller.commands.isEmpty())
        assertNull(nextStart())
        controller.handle.reportRunning(IDLE, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Running(controller.instanceId, IDLE), manager.state.value)
    }

    // Cases: CORE-MGR-02, CORE-MGR-05
    @Test
    fun openingUsesOrdinaryDispatchAndPromotesBeforeControllerFactory() {
        var ordinaryStarts = 0
        var foregroundStarts = 0
        val context = object : ContextWrapper(app) {
            override fun startService(service: Intent): ComponentName {
                ordinaryStarts++
                return checkNotNull(super.startService(service))
            }

            override fun startForegroundService(service: Intent): ComponentName {
                foregroundStarts++
                throw IllegalStateException("Unexpected foreground Service dispatch")
            }
        }
        manager = newManager(listOf(first, second), context)
        assertFalse(selectModule(first.id))
        scheduler.runCurrent()
        // Production catches dispatch failures, so assert the observed boundary outside that call.
        assertEquals(1, ordinaryStarts)
        assertEquals(0, foregroundStarts)
        assertEquals(StreamingModuleManager.State.Opening, manager.state.value)
        assertTrue(controllers.isEmpty())
        assertTrue(notifications.foregroundActions.isEmpty())
        val start = checkNotNull(nextStart())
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
        assertTrue(controller.handle.isCurrent())
        assertEquals(1, notifications.foregroundActions.size)
        assertIs<StreamingModuleNotifications.ForegroundAction.Exit>(notifications.foregroundActions.single())
        assertFalse(shadowOf(host.get()).isStoppedBySelf)
        controller.handle.reportRunning(IDLE, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Running(controller.instanceId, IDLE), manager.state.value)
        assertEquals(1, ordinaryStarts)
        assertEquals(0, foregroundStarts)
        assertSavedSelection(first.id)
    }

    // Cases: CORE-MGR-05
    // Defensive inputs: an unrelated action and a start lacking its generated data.
    @Test
    fun duplicateAndMalformedServiceDeliveriesDoNotCreateAnotherController() {
        selectModule()
        scheduler.runCurrent()
        val intent = checkNotNull(nextStart())
        destroyHost(createHost(Intent("unrelated")).startCommand(0, 1))
        destroyHost(createHost(Intent(intent).replaceExtras(null as android.os.Bundle?)).startCommand(0, 1))
        assertTrue(controllers.isEmpty())
        assertEquals(StreamingModuleManager.State.Opening, manager.state.value)
        val host = createHost(intent)
        host.startCommand(0, 1)
        val controller = controllers.single()
        assertEquals(1, controller.startCalls)
        host.startCommand(0, 4)
        assertEquals(listOf(controller), controllers)
        assertEquals(1, controller.startCalls)
        controller.handle.reportRunning(IDLE, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertTrue(controller.handle.isCurrent())
    }

    // Cases: CORE-MGR-06
    // Defensive input: Android normally delivers a start to its addressed component.
    @Test
    fun wrongServiceRejectsBeforeFactoryAndFailsOpening() {
        selectModule()
        scheduler.runCurrent()
        val intent = checkNotNull(nextStart())
        val host = Robolectric.buildService(OtherManagerHost::class.java, intent).create().also { services.add(it) }
        host.startCommand(0, 1)
        scheduler.runCurrent()
        assertTrue(controllers.isEmpty())
        val failed = assertIs<StreamingModuleManager.State.Failed>(manager.state.value)
        assertEquals(first.id, failed.instanceId.moduleId)
        assertNull(failed.messageResource)
    }

    // Cases: CORE-MGR-06
    @Test
    fun factoryFailureUsesGenericFailure() {
        ManagerHost.factory = { throw IllegalStateException("factory") }
        selectModule()
        scheduler.runCurrent()
        createHost(checkNotNull(nextStart())).startCommand(0, 1)
        scheduler.runCurrent()
        assertNull(assertIs<StreamingModuleManager.State.Failed>(manager.state.value).messageResource)
    }

    // Cases: CORE-MGR-06
    // Defensive input: a conforming factory returns a Controller with the handle identity.
    @Test
    fun mismatchedControllerIsOwnedAndShutDownWithoutStarting() {
        ManagerHost.factory = { handle ->
            newController(handle, StreamingModule.InstanceId(handle.instanceId.moduleId))
        }
        open(report = false)
        scheduler.runCurrent()
        assertEquals(0, controllers.single().startCalls)
        assertTrue(controllers.single().shutdown.isCompleted)
        assertFalse(controllers.single().handle.isCurrent())
        assertEquals(StreamingModuleManager.State.Failed(controllers.single().handle.instanceId), manager.state.value)
    }

    // Cases: CORE-MGR-09
    @Test
    fun workerStartAndRecoveryAndMainThreadStopPreserveExactTargets() = runBlocking {
        val controller = open()
        val mainThread = Thread.currentThread()
        val asynchronousCommandThreads = mutableListOf<Thread>()
        controller.onStartRequest = { asynchronousCommandThreads.add(Thread.currentThread()) }
        controller.onRecovery = { asynchronousCommandThreads.add(Thread.currentThread()) }
        val stale = StreamingModule.InstanceId(first.id)
        val token = Uuid.random()
        withTimeout(5.seconds) {
            withContext(Dispatchers.Default) {
                manager.requestStreamStart(stale)
                manager.requestRecovery(stale, token)
                manager.requestStreamStart(controller.instanceId)
                manager.requestRecovery(controller.instanceId, token)
            }
        }
        assertTrue(controller.commands.isEmpty())
        manager.requestStreamStop(StreamingModule.CaptureAttemptId(stale))
        val attempt = StreamingModule.CaptureAttemptId(controller.instanceId)
        manager.requestStreamStop(attempt, true)
        assertEquals(listOf<Command>(Command.Stop(attempt, true)), controller.commands)
        scheduler.runCurrent()
        assertEquals(3, controller.commands.size)
        assertEquals(setOf(Command.Stop(attempt, true), Command.Start, Command.Recover(token)), controller.commands.toSet())
        assertEquals(listOf(mainThread, mainThread), asynchronousCommandThreads)
    }

    // Cases: CORE-MGR-03, CORE-MGR-04, CORE-MGR-10, CORE-MGR-12
    @Test
    fun failureClosesAdmissionRetainsMessageAndRequiresExplicitRestart() = runBlocking {
        val controller = open(report = false)
        withTimeout(5.seconds) {
            withContext(Dispatchers.Default) { controller.handle.reportRunning(IDLE, SystemClock.uptimeMillis()) }
        }
        assertEquals(StreamingModuleManager.State.Opening, manager.state.value)
        scheduler.runCurrent()
        val running = StreamingModuleManager.State.Running(controller.instanceId, IDLE)
        assertEquals(running, manager.state.value)

        withTimeout(5.seconds) {
            withContext(Dispatchers.Default) { controller.handle.reportFailed(123) }
        }
        assertFalse(controller.handle.isCurrent())
        assertEquals(running, manager.state.value)
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Failed(controller.instanceId, 123), manager.state.value)
        assertTrue(controller.shutdown.isCompleted)
        controller.handle.reportFailed(456)
        controller.handle.reportRunning(IDLE, SystemClock.uptimeMillis())
        manager.requestStreamStart(controller.instanceId)
        manager.requestRecovery(controller.instanceId, Uuid.random())
        manager.requestStreamStop(StreamingModule.CaptureAttemptId(controller.instanceId))
        scheduler.runCurrent()
        assertTrue(controller.commands.isEmpty())
        assertEquals(StreamingModuleManager.State.Failed(controller.instanceId, 123), manager.state.value)
        assertFalse(manager.exit(controller.instanceId))
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Failed(controller.instanceId, 123), manager.state.value)
        assertNull(nextStart())
        assertFalse(manager.selectModule(first.id))
        scheduler.runCurrent()
        assertNull(nextStart())
        manager.restartModule(StreamingModule.InstanceId(first.id))
        assertIs<StreamingModuleManager.State.Failed>(manager.state.value)
        destroyServiceAndReleaseCleanup(controller)
        awaitCleanupReportDrained(controller)
        assertEquals(StreamingModuleManager.State.Failed(controller.instanceId, 123), manager.state.value)
        manager.restartModule(controller.instanceId)
        val replacement = deliver(awaitStartedService())
        assertNotEquals(controller.instanceId, replacement.instanceId)
    }

    // Cases: CORE-MGR-10
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun firstStatusQueuedWithFailurePublishesFailedDirectlyAndRetainsMessage() {
        val controller = open(report = false)
        val publications = mutableListOf<StreamingModuleManager.State>()
        testScope.launch(UnconfinedTestDispatcher(scheduler)) {
            manager.state.take(2).toList(publications)
        }
        assertEquals(listOf<StreamingModuleManager.State>(StreamingModuleManager.State.Opening), publications)

        controller.handle.reportRunning(IDLE, SystemClock.uptimeMillis())
        controller.handle.reportFailed(123)
        assertFalse(controller.handle.isCurrent())
        assertEquals(StreamingModuleManager.State.Opening, manager.state.value)

        scheduler.runCurrent()
        val failed = StreamingModuleManager.State.Failed(controller.instanceId, 123)
        assertEquals(failed, manager.state.value)
        assertEquals(listOf(StreamingModuleManager.State.Opening, failed), publications)
        assertTrue(controller.shutdown.isCompleted)
    }

    // Cases: CORE-MGR-03, CORE-MGR-10, CORE-MGR-11
    @Test
    fun differentSelectionReplacesFailedInstanceAfterItsCleanup() {
        val old = open()
        old.handle.reportFailed(123)
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Failed(old.instanceId, 123), manager.state.value)
        assertTrue(old.shutdown.isCompleted)

        assertFalse(selectModule(second.id))
        assertEquals(StreamingModuleManager.State.Opening, manager.state.value)
        scheduler.runCurrent()
        assertFalse(old.cleanup.isCompleted)
        assertNull(nextStart())

        destroyServiceAndReleaseCleanup(old)
        val replacement = deliver(awaitStartedService())
        assertEquals(second.id, replacement.instanceId.moduleId)
        assertEquals(StreamingModuleManager.State.Running(replacement.instanceId, IDLE), manager.state.value)
        assertFalse(old.handle.isCurrent())
    }

    // Cases: CORE-MGR-12
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun unscopedExitFromFailedPublishesOnlyClosedAfterCleanupIsApplied() {
        runBlocking {
            withTimeout(5.seconds) {
                settings.updateData { copy(selectedModuleId = first.id) }
            }
        }
        val old = open()
        val failureAtMillis = SystemClock.elapsedRealtime()
        old.handle.reportFailed(123)
        scheduler.runCurrent()
        val failed = StreamingModuleManager.State.Failed(old.instanceId, 123)
        assertEquals(failed, manager.state.value)

        awaitCheckpoint(old.cleanupEntered, "fake cleanup to start")
        destroyHost(services.single())
        assertEquals(1, old.destructionCalls)
        assertTrue(old.cleanup.complete(true))
        awaitCleanupReportDrained(old)
        assertEquals(failed, manager.state.value)
        assertEquals(failureAtMillis, SystemClock.elapsedRealtime())

        val publications = mutableListOf<StreamingModuleManager.State>()
        val collector = testScope.launch(UnconfinedTestDispatcher(scheduler)) {
            manager.state.collect { publications.add(it) }
        }
        try {
            assertEquals(listOf<StreamingModuleManager.State>(failed), publications)
            assertTrue(manager.exit())
            assertEquals(StreamingModuleManager.State.Closed, manager.state.value)
            scheduler.runCurrent()
            assertEquals(listOf(failed, StreamingModuleManager.State.Closed), publications)
        } finally {
            collector.cancel()
        }
    }

    // Cases: CORE-MGR-12
    @Test
    fun unscopedExitFromFailedWaitsUntilItsOriginalShutdownDeadline() {
        val old = open()
        val failureAtMillis = SystemClock.elapsedRealtime()
        old.handle.reportFailed(123)
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(1500))
        scheduler.advanceTimeBy(1500.milliseconds)
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Failed(old.instanceId, 123), manager.state.value)
        awaitCheckpoint(old.cleanupEntered, "fake cleanup to start")

        assertEquals(failureAtMillis + 1500, SystemClock.elapsedRealtime())
        assertTrue(manager.exit())
        assertEquals(StreamingModuleManager.State.Closing, manager.state.value)
        scheduler.runCurrent()

        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(1500))
        scheduler.advanceTimeBy(1500.milliseconds)
        scheduler.runCurrent()
        assertEquals(failureAtMillis + 3000, SystemClock.elapsedRealtime())
        assertEquals(StreamingModuleManager.State.Closing, manager.state.value)

        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(1))
        scheduler.advanceTimeBy(1.milliseconds)
        scheduler.runCurrent()
        assertEquals(failureAtMillis + 3001, SystemClock.elapsedRealtime())
        assertEquals(StreamingModuleManager.State.Closed, manager.state.value)
        assertFalse(old.cleanup.isCompleted)
    }

    // Cases: CORE-MGR-10, CORE-MGR-12
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun unscopedExitFromFailedClosesImmediatelyAfterItsShutdownDeadline() {
        val old = open()
        old.handle.reportFailed(123)
        scheduler.runCurrent()
        val failed = StreamingModuleManager.State.Failed(old.instanceId, 123)
        assertEquals(failed, manager.state.value)
        assertFalse(manager.exit(old.instanceId))
        assertEquals(failed, manager.state.value)
        val publications = mutableListOf<StreamingModuleManager.State>()
        testScope.launch(UnconfinedTestDispatcher(scheduler)) {
            manager.state.take(2).toList(publications)
        }
        assertEquals(listOf<StreamingModuleManager.State>(failed), publications)

        val uptime = SystemClock.uptimeMillis()
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(3001))
        assertEquals(uptime, SystemClock.uptimeMillis())
        assertFalse(old.cleanup.isCompleted)
        assertTrue(manager.exit())
        assertEquals(StreamingModuleManager.State.Closed, manager.state.value)
        assertEquals(listOf(failed, StreamingModuleManager.State.Closed), publications)
        assertNull(nextStart())
        assertFalse(manager.exit())

        destroyServiceAndReleaseCleanup(old)
        awaitCleanupReportDrained(old)
        assertEquals(StreamingModuleManager.State.Closed, manager.state.value)
        assertFalse(selectModule())
        val replacement = deliver(awaitStartedService())
        assertNotEquals(old.instanceId, replacement.instanceId)
        assertEquals(first.id, replacement.instanceId.moduleId)
    }

    // Cases: CORE-MGR-04, CORE-MGR-11
    @Test
    fun runningInstanceRestartsAfterCleanupAndIgnoresTheOriginalIdentity() {
        val original = open()
        val replacement = restartAfterCleanup(original)

        manager.restartModule(original.instanceId)
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Running(replacement.instanceId, IDLE), manager.state.value)
        assertTrue(replacement.handle.isCurrent())
        assertFalse(replacement.shutdown.isCompleted)
        assertNull(nextStart())
    }

    // Cases: CORE-MGR-04, CORE-MGR-08
    @Test
    fun unresponsiveInstanceCanBeRestartedByItsExactIdentity() {
        val original = open()
        ShadowSystemClock.advanceBy(Duration.ofMillis(3001))
        scheduler.advanceTimeBy(3001.milliseconds)
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Unresponsive(original.instanceId, IDLE), manager.state.value)

        restartAfterCleanup(original)
    }

    // Cases: CORE-MGR-03, CORE-MGR-09, CORE-MGR-11, CORE-MGR-12
    @Test
    fun replacementRevokesOldHandleAndQueuedCommandsBeforeCleanupCompletes() {
        val competing = Descriptor("competing", 0)
        manager = newManager(listOf(first, second, competing))
        val old = open()
        assertTrue(old.handle.isCurrent())
        notifications.errorUpdates.clear()
        old.handle.reportRunning(
            IDLE.copy(isStreaming = true, error = StreamingModule.Status.Error("old")),
            SystemClock.uptimeMillis(),
        )
        assertEquals(StreamingModuleManager.State.Running(old.instanceId, IDLE), manager.state.value)
        manager.requestStreamStart(old.instanceId)
        manager.requestRecovery(old.instanceId, Uuid.random())
        selectModule(second.id)
        assertFalse(old.handle.isCurrent())
        assertTrue(old.shutdown.isCompleted)
        assertEquals(StreamingModuleManager.State.Opening, manager.state.value)
        assertFalse(selectModule(competing.id))
        manager.requestStreamStart(old.instanceId)
        manager.requestStreamStop(StreamingModule.CaptureAttemptId(old.instanceId))
        manager.requestRecovery(old.instanceId, Uuid.random())
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Opening, manager.state.value)
        assertTrue(old.commands.isEmpty())
        assertNull(nextStart())
        destroyServiceAndReleaseCleanup(old)
        val replacement = deliver(awaitStartedService())
        assertEquals(second.id, replacement.instanceId.moduleId)
        assertTrue(replacement.commands.isEmpty())
        old.handle.reportRunning(IDLE.copy(isStreaming = true), SystemClock.uptimeMillis())
        old.handle.reportFailed(456)
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Running(replacement.instanceId, IDLE), manager.state.value)
        assertFalse(manager.exit(old.instanceId))
        assertTrue(replacement.handle.isCurrent())
        assertEquals(emptyList(), notifications.errorUpdates.mapNotNull { it.second })
    }

    // Cases: CORE-MGR-11, CORE-MGR-12, CORE-ACT-01, CORE-ACT-02
    @Test
    fun retainedNotificationActionsDoNotAffectReplacement() {
        loadKoinModules(module { single<StreamingModuleManager> { manager } })
        val original = open()
        val originalExit = assertIs<StreamingModuleNotifications.ForegroundAction.Exit>(notifications.foregroundActions.single()).pendingIntent
        val originalAttempt = StreamingModule.CaptureAttemptId(original.instanceId)
        val token = Uuid.random()
        val originalStop = StreamingModuleActionReceiver.stopAction(app, originalAttempt)
        val originalRecovery = StreamingModuleActionReceiver.recoveryAction(app, original.instanceId, token)

        val replacement = restartAfterCleanup(original)
        val replacementExit = assertIs<StreamingModuleNotifications.ForegroundAction.Exit>(notifications.foregroundActions.last()).pendingIntent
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

        originalExit.send()
        mainLooper.idle()
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Running(replacement.instanceId, IDLE), manager.state.value)
        assertTrue(replacement.handle.isCurrent())
        assertFalse(replacement.shutdown.isCompleted)
        assertNull(nextStart())

        replacementStop.send()
        replacementRecovery.send()
        mainLooper.idle()
        scheduler.runCurrent()
        assertEquals(listOf(Command.Stop(replacementAttempt, true), Command.Recover(token)), replacement.commands)

        replacementExit.send()
        mainLooper.idle()
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Closing, manager.state.value)
        assertFalse(replacement.handle.isCurrent())
        assertTrue(replacement.shutdown.isCompleted)
    }

    // Cases: CORE-MGR-09, CORE-MGR-12
    @Test
    fun exitRevokesAdmissionImmediatelyAndAllowsAutomaticReopenAfterCleanup() {
        val old = open()
        assertTrue(manager.exit(old.instanceId))
        assertFalse(old.handle.isCurrent())
        assertEquals(StreamingModuleManager.State.Closing, manager.state.value)
        destroyServiceAndReleaseCleanup(old)
        awaitClosed()
        manager.requestStreamStart(old.instanceId)
        manager.requestStreamStop(StreamingModule.CaptureAttemptId(old.instanceId))
        manager.requestRecovery(old.instanceId, Uuid.random())
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Closed, manager.state.value)
        assertTrue(old.commands.isEmpty())
        assertFalse(manager.exit())
        assertFalse(selectModule(second.id))
        assertEquals(StreamingModuleManager.State.Closed, manager.state.value)
        scheduler.runCurrent()
        assertNull(nextStart())
        assertFalse(selectModule())
        assertEquals(StreamingModuleManager.State.Opening, manager.state.value)
        val replacement = deliver(awaitStartedService())
        assertNotEquals(old.instanceId, replacement.instanceId)
        assertTrue(replacement.commands.isEmpty())
    }

    // Cases: CORE-MGR-07
    @Test
    fun elapsedStartupDeadlineExpiresAfterDeepSleepBeforeLateServiceDelivery() {
        selectModule()
        scheduler.runCurrent()
        val intent = checkNotNull(nextStart())
        val uptime = SystemClock.uptimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(3001))
        assertEquals(uptime, SystemClock.uptimeMillis())
        assertEquals(elapsed + 3001, SystemClock.elapsedRealtime())
        assertEquals(StreamingModuleManager.State.Opening, manager.state.value)
        val host = createHost(intent)
        host.startCommand(0, 1)
        scheduler.runCurrent()
        scheduler.advanceTimeBy(3001.milliseconds)
        scheduler.runCurrent()
        assertTrue(controllers.isEmpty())
        assertTrue(notifications.foregroundActions.isEmpty())
        val service = shadowOf(host.get())
        assertNull(service.lastForegroundNotification)
        assertTrue(service.isStoppedBySelf)
        assertEquals(1, service.stopSelfResultId)
        val failed = assertIs<StreamingModuleManager.State.Failed>(manager.state.value)
        assertEquals(first.id, failed.instanceId.moduleId)
        assertNull(failed.messageResource)
    }

    // Cases: CORE-MGR-07
    @Test
    fun deadlineDuringWaitingNotificationPreventsPromotionAndExactRestartSucceeds() {
        selectModule(first.id)
        val host = createHost(awaitStartedService())
        val before = SystemClock.elapsedRealtime()
        notifications.onForegroundBuilt = { ShadowSystemClock.advanceBy(Duration.ofMillis(3001)) }
        host.startCommand(0, 1)

        assertEquals(3001L, SystemClock.elapsedRealtime() - before)
        assertIs<StreamingModuleNotifications.ForegroundAction.Exit>(notifications.foregroundActions.single())
        val service = shadowOf(host.get())
        assertNull(service.lastForegroundNotification)
        assertTrue(service.isStoppedBySelf)
        assertTrue(controllers.isEmpty())

        scheduler.runCurrent()
        val failed = assertIs<StreamingModuleManager.State.Failed>(manager.state.value)
        assertEquals(first.id, failed.instanceId.moduleId)
        assertNull(failed.messageResource)
        assertNull(nextStart())

        notifications.onForegroundBuilt = {}
        destroyHost(host)
        manager.restartModule(failed.instanceId)
        val restarted = deliver(awaitStartedService())
        assertNotEquals(failed.instanceId, restarted.instanceId)
        assertEquals(first.id, restarted.instanceId.moduleId)
        assertEquals(1, restarted.startCalls)
        assertEquals(StreamingModuleManager.State.Running(restarted.instanceId, IDLE), manager.state.value)
    }

    // Cases: CORE-MGR-08, CORE-MGR-09, CORE-MGR-15
    @Test
    fun heartbeatUsesUptimeIgnoresOlderReportsAndRecoversSameInstance() {
        val controller = open()
        val initial = SystemClock.uptimeMillis()
        notifications.errorUpdates.clear()
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(10000))
        scheduler.advanceTimeBy(3001.milliseconds)
        scheduler.runCurrent()
        assertIs<StreamingModuleManager.State.Running>(manager.state.value)
        ShadowSystemClock.advanceBy(Duration.ofMillis(3000))
        scheduler.advanceTimeBy(3000.milliseconds)
        scheduler.runCurrent()
        assertIs<StreamingModuleManager.State.Running>(manager.state.value)
        ShadowSystemClock.advanceBy(Duration.ofMillis(1))
        scheduler.advanceTimeBy(1.milliseconds)
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Unresponsive(controller.instanceId, IDLE), manager.state.value)
        assertEquals(
            listOf<Pair<Int, StreamingModuleNotifications.ErrorContent?>>(NOTIFICATION_ID_MODULE_ERROR to StreamingModuleNotifications.ErrorContent.ModuleProblem()),
            notifications.errorUpdates,
        )
        manager.requestStreamStart(controller.instanceId)
        scheduler.runCurrent()
        assertEquals(listOf<Command>(Command.Start), controller.commands)
        val fresh = IDLE.copy(hasConsumer = true)
        controller.handle.reportRunning(fresh, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        controller.handle.reportRunning(IDLE, initial)
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Running(controller.instanceId, fresh), manager.state.value)
        assertEquals(
            listOf<Pair<Int, StreamingModuleNotifications.ErrorContent?>>(
                NOTIFICATION_ID_MODULE_ERROR to StreamingModuleNotifications.ErrorContent.ModuleProblem(),
                NOTIFICATION_ID_MODULE_ERROR to null,
            ),
            notifications.errorUpdates,
        )
    }

    // Cases: CORE-MGR-08
    @Test
    fun pendingHeartbeatKeepsGreatestTimestampAndLastStatusOnTie() {
        val controller = open()
        ShadowSystemClock.advanceBy(Duration.ofMillis(2))
        val newestHeartbeat = SystemClock.uptimeMillis()
        val newestStatus = IDLE.copy(hasConsumer = true)
        controller.handle.reportRunning(newestStatus, newestHeartbeat)
        controller.handle.reportRunning(IDLE, newestHeartbeat - 1L)
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Running(controller.instanceId, newestStatus), manager.state.value)

        controller.handle.reportRunning(newestStatus, newestHeartbeat)
        controller.handle.reportRunning(IDLE, newestHeartbeat)
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Running(controller.instanceId, IDLE), manager.state.value)
    }

    // Cases: CORE-MGR-07, CORE-MGR-08
    @Test
    fun staleFirstHeartbeatSettlesStartupAsUnresponsiveAndFreshProgressRestoresIt() {
        ShadowSystemClock.advanceBy(Duration.ofMillis(4000))
        val controller = open(report = false)
        val staleStatus = IDLE.copy(hasConsumer = true)
        controller.handle.reportRunning(staleStatus, SystemClock.uptimeMillis() - 3001)
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Unresponsive(controller.instanceId, staleStatus), manager.state.value)
        assertTrue(controller.handle.isCurrent())
        assertFalse(controller.shutdown.isCompleted)
        assertNull(nextStart())

        val freshStatus = staleStatus.copy(isStreaming = true)
        controller.handle.reportRunning(freshStatus, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Running(controller.instanceId, freshStatus), manager.state.value)
        assertTrue(controller.handle.isCurrent())
    }

    // Cases: CORE-MGR-07
    @Test
    fun firstStatusAtDeadlineIsAccepted() {
        val controller = open(report = false)
        ShadowSystemClock.advanceBy(Duration.ofMillis(3000))
        controller.handle.reportRunning(IDLE, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Running(controller.instanceId, IDLE), manager.state.value)
    }

    // Cases: CORE-MGR-07
    @Test
    fun missingFirstStatusFailsAndShutsDownAfterElapsedOnlySleep() {
        val controller = open(report = false)
        val uptime = SystemClock.uptimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(3000))
        assertEquals(uptime, SystemClock.uptimeMillis())
        assertEquals(elapsed + 3000, SystemClock.elapsedRealtime())
        scheduler.advanceTimeBy(3000.milliseconds)
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Opening, manager.state.value)
        assertTrue(controller.handle.isCurrent())
        assertFalse(controller.shutdown.isCompleted)

        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(1))
        assertEquals(uptime, SystemClock.uptimeMillis())
        assertEquals(elapsed + 3001, SystemClock.elapsedRealtime())
        assertFalse(controller.handle.isCurrent())
        assertEquals(StreamingModuleManager.State.Opening, manager.state.value)
        scheduler.advanceTimeBy(1.milliseconds)
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Failed(controller.instanceId), manager.state.value)
        assertFalse(controller.handle.isCurrent())
        assertTrue(controller.shutdown.isCompleted)
        assertNull(nextStart())
    }

    // Cases: CORE-MGR-07
    @Test
    fun lateFirstStatusCannotRestoreExpiredStartupAdmission() {
        val controller = open(report = false)
        ShadowSystemClock.advanceBy(Duration.ofMillis(3001))
        controller.handle.reportRunning(IDLE, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Opening, manager.state.value)
        scheduler.advanceTimeBy(3001.milliseconds)
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Failed(controller.instanceId), manager.state.value)
        assertFalse(controller.handle.isCurrent())
        assertTrue(controller.shutdown.isCompleted)
    }

    // Cases: CORE-MGR-06, CORE-MGR-07
    @Test
    fun startupFailureAppliedAfterSleepRemainsGenericAndDoesNotRetry() {
        val controller = open(report = false)
        val uptime = SystemClock.uptimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        controller.handle.reportFailed(123)
        assertFalse(controller.handle.isCurrent())
        assertEquals(StreamingModuleManager.State.Opening, manager.state.value)

        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(3001))
        assertEquals(uptime, SystemClock.uptimeMillis())
        assertEquals(elapsed + 3001, SystemClock.elapsedRealtime())
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Failed(controller.instanceId), manager.state.value)
        assertTrue(controller.shutdown.isCompleted)
        assertNull(nextStart())
    }

    // Cases: CORE-MGR-05, CORE-MGR-11
    @Test
    fun shutdownDeadlineOpensReplacementWhileOldCleanupRemainsOwned() {
        val replacementModule = second.copy(slot = 401, service = OtherManagerHost::class.java)
        manager = newManager(listOf(first, replacementModule))
        val old = open()
        selectModule(replacementModule.id)
        scheduler.runCurrent()
        val uptime = SystemClock.uptimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(3000))
        scheduler.advanceTimeBy(3000.milliseconds)
        scheduler.runCurrent()
        assertNull(nextStart())
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(1))
        assertEquals(uptime, SystemClock.uptimeMillis())
        assertEquals(elapsed + 3001, SystemClock.elapsedRealtime())
        scheduler.advanceTimeBy(1.milliseconds)
        scheduler.runCurrent()
        val start = checkNotNull(nextStart())
        assertEquals(ComponentName(app, OtherManagerHost::class.java), start.component)
        val replacementHost = Robolectric.buildService(OtherManagerHost::class.java, start).create().also { services.add(it) }
        replacementHost.startCommand(0, 1)
        val replacement = controllers.last()
        replacement.handle.reportRunning(IDLE, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(replacementModule.id, replacement.instanceId.moduleId)
        assertEquals(replacementModule.foregroundSlot.id, replacement.handle.foregroundSlot.id)
        val replacementService = shadowOf(replacementHost.get())
        assertEquals(replacementModule.foregroundSlot.id, replacementService.lastForegroundNotificationId)
        assertTrue(replacementService.isLastForegroundNotificationAttached)
        assertFalse(old.cleanup.isCompleted)
        assertFalse(old.handle.isCurrent())
        val running = StreamingModuleManager.State.Running(replacement.instanceId, IDLE)
        assertEquals(running, manager.state.value)
        releaseCleanup(old)
        awaitCleanupReportDrained(old)
        assertEquals(running, manager.state.value)
    }

    // Cases: CORE-MGR-04, CORE-MGR-10, CORE-MGR-11
    @Test
    fun failedInstanceRestartUsesShutdownDeadlineFromWorkerReport() = runBlocking {
        var ordinaryStarts = 0
        var foregroundStarts = 0
        val context = object : ContextWrapper(app) {
            override fun startService(service: Intent): ComponentName {
                ordinaryStarts++
                return checkNotNull(super.startService(service))
            }

            override fun startForegroundService(service: Intent): ComponentName {
                foregroundStarts++
                error("Expected ordinary Service dispatch")
            }
        }
        manager = newManager(listOf(first, second), context)
        val old = open()
        withTimeout(5.seconds) {
            withContext(Dispatchers.Default) { old.handle.reportFailed(123) }
        }
        assertEquals(StreamingModuleManager.State.Running(old.instanceId, IDLE), manager.state.value)
        assertFalse(old.handle.isCurrent())
        assertTrue(old.shutdown.isCompleted)
        assertFalse(old.cleanup.isCompleted)

        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(1500))
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Failed(old.instanceId, 123), manager.state.value)
        manager.restartModule(old.instanceId)
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Opening, manager.state.value)
        assertEquals(1, ordinaryStarts)
        assertNull(nextStart())

        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(1500))
        scheduler.advanceTimeBy(1500.milliseconds)
        scheduler.runCurrent()
        assertEquals(1, ordinaryStarts)
        assertNull(nextStart())
        assertFalse(old.cleanup.isCompleted)

        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(1))
        scheduler.advanceTimeBy(1.milliseconds)
        scheduler.runCurrent()
        assertEquals(ComponentName(app, first.serviceClass), checkNotNull(nextStart()).component)
        assertEquals(2, ordinaryStarts)
        assertEquals(0, foregroundStarts)
        assertFalse(old.cleanup.isCompleted)
        assertFalse(old.handle.isCurrent())
        assertEquals(StreamingModuleManager.State.Opening, manager.state.value)
    }

    // Cases: CORE-MGR-13
    @Test
    fun exitFromFactoryRetainsReturnedControllerForCleanupWithoutStartingIt() {
        ManagerHost.factory = { handle ->
            manager.exit(handle.instanceId)
            newController(handle)
        }
        val controller = open(report = false)
        assertEquals(0, controller.startCalls)
        assertTrue(controller.shutdown.isCompleted)
        assertFalse(controller.handle.isCurrent())
        assertEquals(StreamingModuleManager.State.Closing, manager.state.value)
        releaseCleanup(controller)
        awaitClosed()
        assertEquals(StreamingModuleManager.State.Closed, manager.state.value)
    }

    // Cases: CORE-MGR-12, CORE-MGR-13
    @Test
    fun exitBeforeServiceDeliveryPreventsFactory() {
        selectModule()
        scheduler.runCurrent()
        val stale = checkNotNull(nextStart())
        assertTrue(manager.exit())
        assertEquals(StreamingModuleManager.State.Closing, manager.state.value)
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

    // Cases: CORE-MGR-05, CORE-MGR-12, CORE-MGR-13
    // Supplied Android conditional-stop result; the default Robolectric shadow always returns true.
    @Test
    @Config(shadows = [PendingStartServiceShadow::class])
    fun rejectedOlderStartRetainsHostForNewerPendingDelivery() {
        selectModule(first.id)
        scheduler.runCurrent()
        val stale = checkNotNull(nextStart())
        val beforeExit = SystemClock.elapsedRealtime()
        assertTrue(manager.exit())
        awaitClosed()
        assertEquals(StreamingModuleManager.State.Closed, manager.state.value)
        assertEquals(beforeExit, SystemClock.elapsedRealtime())
        selectModule()
        scheduler.runCurrent()
        val current = checkNotNull(nextStart())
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
        assertEquals(StreamingModuleManager.State.Opening, manager.state.value)
        // Deliver the newer start to the same Service.
        deliverAdditionalStart(host, current, startId = 2)
        val controller = controllers.single()
        assertEquals(first.id, controller.instanceId.moduleId)
        assertEquals(1, controller.startCalls)
        assertTrue(controller.handle.isCurrent())
        assertEquals(first.slot, service.lastForegroundNotificationId)
        assertTrue(service.isLastForegroundNotificationAttached)
        assertFalse(service.isStoppedBySelf)
        assertEquals(listOf(1), service.conditionalStopIds)
        controller.handle.reportRunning(IDLE, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Running(controller.instanceId, IDLE), manager.state.value)
    }

    // Cases: CORE-MGR-06, CORE-MGR-13
    // Supplied platform promotion failure and conditional-stop results on one Service object.
    @Test
    @Config(shadows = [PendingStartServiceShadow::class])
    fun newerStartCannotPromoteAgainOnRetainedServiceAfterForegroundAdmissionCloses() {
        selectModule(first.id)
        val firstStart = awaitStartedService()
        // Supply a duplicate start so Android has a later start pending at the first delivery.
        checkNotNull(app.startService(Intent(firstStart)))
        val duplicateStart = checkNotNull(nextStart())
        val host = createHost(firstStart)
        val service = assertIs<PendingStartServiceShadow>(shadowOf(host.get()))
        service.latestStartId = 2
        service.setThrowInStartForeground(IllegalStateException("Supplied promotion failure"))
        host.startCommand(0, 1)
        scheduler.runCurrent()
        val failed = assertIs<StreamingModuleManager.State.Failed>(manager.state.value)
        assertEquals(first.id, failed.instanceId.moduleId)
        assertNull(failed.messageResource)
        assertEquals(1, service.promotionAttempts)
        assertEquals(listOf(1), service.conditionalStopIds)
        assertFalse(service.isStoppedBySelf)
        assertTrue(controllers.isEmpty())

        service.setThrowInStartForeground(null)
        manager.restartModule(failed.instanceId)
        val newerStart = awaitStartedService()
        service.latestStartId = 3
        deliverAdditionalStart(host, duplicateStart, startId = 2)
        assertEquals(listOf(1, 2), service.conditionalStopIds)
        assertFalse(service.isStoppedBySelf)
        deliverAdditionalStart(host, newerStart, startId = 3)
        scheduler.runCurrent()

        val newerFailure = assertIs<StreamingModuleManager.State.Failed>(manager.state.value)
        assertNotEquals(failed.instanceId, newerFailure.instanceId)
        assertEquals(first.id, newerFailure.instanceId.moduleId)
        assertNull(newerFailure.messageResource)
        assertEquals(1, service.promotionAttempts)
        assertTrue(controllers.isEmpty())
        assertEquals(listOf(1, 2, 3), service.conditionalStopIds)
        assertTrue(service.isStoppedBySelf)
        assertNull(nextStart())
    }

    // Cases: CORE-MGR-02, CORE-MGR-12
    @Test
    fun explicitSelectionPersistsAndNullAfterExitUsesProcessSelection() {
        val settingsContext = CoreSettingsTestContext(app, temporaryFolder.newFolder())
        val settingsScheduler = holdSettingsReads(settingsContext)
        val initial = testScope.async { manager.selectModule() }
        assertTrue(awaitCheckpoint(initial) { settingsScheduler.runCurrent() })
        val controller = deliverSelection()
        assertFalse(selectModule(second.id))
        destroyServiceAndReleaseCleanup(controller)
        val selected = deliver(awaitStartedService())
        assertEquals(second.id, selected.instanceId.moduleId)
        assertFalse(settingsContext.preferencesDataStoreFile("streaming_settings").exists())
        manager.exit()
        destroyServiceAndReleaseCleanup(selected)
        awaitClosed()
        assertFalse(selectModule())
        assertEquals(second.id, deliverSelection().instanceId.moduleId)

        assertSavedSelection(second.id) { settingsScheduler.runCurrent() }
    }

    // Cases: CORE-MGR-14
    @Test
    fun synchronousStatusDuringStartIsAccepted() {
        ManagerHost.factory = { handle ->
            newController(handle).also {
                it.onStart = { handle.reportRunning(IDLE, SystemClock.uptimeMillis()) }
            }
        }
        val controller = open(report = false)
        assertEquals(StreamingModuleManager.State.Running(controller.instanceId, IDLE), manager.state.value)
    }

    // Cases: CORE-MGR-06, CORE-MGR-14
    @Test
    fun failureDuringStartClosesAdmissionBeforeFirstStatusAndUsesGenericMessage() {
        ManagerHost.factory = { handle ->
            newController(handle).also {
                it.onStart = { handle.reportFailed(123) }
            }
        }
        val controller = open(report = false)
        assertEquals(1, controller.startCalls)
        assertFalse(controller.handle.isCurrent())
        assertTrue(controller.shutdown.isCompleted)
        assertEquals(StreamingModuleManager.State.Failed(controller.instanceId), manager.state.value)
    }

    // Cases: CORE-MGR-06
    @Test
    fun startExceptionRetainsControllerForCleanupAndUsesGenericFailure() {
        ManagerHost.factory = { handle ->
            newController(handle).also {
                it.onStart = { throw IllegalStateException("start") }
            }
        }
        val controller = open(report = false)
        assertTrue(controller.shutdown.isCompleted)
        assertFalse(controller.handle.isCurrent())
        assertEquals(StreamingModuleManager.State.Failed(controller.instanceId), manager.state.value)
    }

    // Cases: CORE-MGR-07
    @Test
    fun firstStatusQueuedBeforeExpiryMustBeAppliedBeforeElapsedDeadline() {
        val controller = open(report = false)
        ShadowSystemClock.advanceBy(Duration.ofMillis(2999))
        controller.handle.reportRunning(IDLE, SystemClock.uptimeMillis())
        assertTrue(controller.handle.isCurrent())
        assertEquals(StreamingModuleManager.State.Opening, manager.state.value)
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(2))
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Failed(controller.instanceId), manager.state.value)
        assertFalse(controller.handle.isCurrent())
        assertTrue(controller.shutdown.isCompleted)
    }

    // Cases: CORE-MGR-11
    @Test
    fun successorDeliveredToServiceWithOldControllerFailsWithoutTakingOldOwnership() {
        val old = open()
        val originalService = services.single()
        val oldIdentity = old.instanceId
        manager.restartModule(oldIdentity)
        scheduler.runCurrent()
        assertTrue(old.shutdown.isCompleted)
        assertFalse(old.handle.isCurrent())
        assertFalse(old.cleanup.isCompleted)
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(3001))
        scheduler.advanceTimeBy(3001.milliseconds)
        scheduler.runCurrent()
        val successorStart = checkNotNull(nextStart())
        // Keep the original Service owner while delivering a different start Intent.
        deliverAdditionalStart(originalService, successorStart, startId = 2)
        assertFalse(shadowOf(originalService.get()).isStoppedBySelf)
        scheduler.runCurrent()
        val failed = assertIs<StreamingModuleManager.State.Failed>(manager.state.value)
        assertNotEquals(oldIdentity, failed.instanceId)
        assertEquals(oldIdentity.moduleId, failed.instanceId.moduleId)
        assertNull(failed.messageResource)
        assertEquals(listOf(old), controllers)
        assertEquals(oldIdentity, old.handle.instanceId)
        assertFalse(old.cleanup.isCompleted)
        old.handle.reportRunning(IDLE, SystemClock.uptimeMillis())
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

    // Cases: CORE-MGR-11, CORE-MGR-13
    @Test
    fun replacementContinuesWithoutDeadlineWhenCleanupReturnsFalse() {
        assertUnsuccessfulCleanupSettles(exit = false)
    }

    // Cases: CORE-MGR-11, CORE-MGR-13
    @Test
    fun replacementContinuesWithoutDeadlineWhenCleanupThrows() {
        assertUnsuccessfulCleanupSettles(exit = false, failure = IllegalStateException("cleanup"))
    }

    // Cases: CORE-MGR-12, CORE-MGR-13
    @Test
    fun exitSettlesWithoutDeadlineWhenCleanupReturnsFalse() {
        assertUnsuccessfulCleanupSettles(exit = true)
    }

    // Cases: CORE-MGR-12, CORE-MGR-13
    @Test
    fun exitSettlesWithoutDeadlineWhenCleanupThrows() {
        assertUnsuccessfulCleanupSettles(exit = true, failure = IllegalStateException("cleanup"))
    }

    // Cases: CORE-MGR-11, CORE-MGR-13
    @Test
    fun throwingShutdownRequestStillWaitsForHeldCleanup() {
        val old = open()
        var shutdownCalls = 0
        old.onShutdown = {
            shutdownCalls++
            throw IllegalStateException("shutdown")
        }
        selectModule(second.id)
        awaitCheckpoint(old.cleanupEntered)
        assertTrue(shutdownCalls > 0)
        assertFalse(old.handle.isCurrent())
        assertFalse(old.cleanup.isCompleted)
        assertEquals(StreamingModuleManager.State.Opening, manager.state.value)
        assertNull(nextStart())
        destroyServiceAndReleaseCleanup(old)
        val replacement = deliver(awaitStartedService())
        assertEquals(second.id, replacement.instanceId.moduleId)
    }

    // Cases: CORE-MGR-11, CORE-MGR-14
    @Test
    fun synchronousReportsInsideShutdownCannotChangeReplacement() {
        val old = open()
        val admissionAtShutdown = mutableListOf<Boolean>()
        var reported = false
        old.onShutdown = {
            admissionAtShutdown.add(old.handle.isCurrent())
            old.handle.reportRunning(IDLE.copy(isStreaming = true), SystemClock.uptimeMillis())
            old.handle.reportFailed(123)
            reported = true
        }
        selectModule(second.id)
        assertTrue(reported)
        scheduler.runCurrent()
        assertFalse(old.handle.isCurrent())
        assertEquals(StreamingModuleManager.State.Opening, manager.state.value)
        assertNull(nextStart())
        destroyServiceAndReleaseCleanup(old)
        val replacement = deliver(awaitStartedService())
        assertTrue(admissionAtShutdown.isNotEmpty())
        assertTrue(admissionAtShutdown.none { it })
        assertEquals(StreamingModuleManager.State.Running(replacement.instanceId, IDLE), manager.state.value)
    }

    // Cases: CORE-MGR-02, CORE-MGR-03
    @Test
    fun competingSelectionsWaitForSettingsAndOnlyOneClaimsOpening() {
        val settingsScheduler = holdSettingsReads()
        val initial = testScope.async { manager.selectModule() }
        scheduler.runCurrent()
        assertFalse(initial.isCompleted)
        assertEquals(StreamingModuleManager.State.NoModule, manager.state.value)
        assertNull(nextStart())
        val competing = testScope.async { manager.selectModule(second.id) }
        scheduler.runCurrent()
        assertFalse(competing.isCompleted)
        assertEquals(StreamingModuleManager.State.NoModule, manager.state.value)
        assertNull(nextStart())
        val usedDefault = awaitCheckpoint(initial) { settingsScheduler.runCurrent() }
        assertFalse(awaitCheckpoint(competing) { settingsScheduler.runCurrent() })
        assertEquals(StreamingModuleManager.State.Opening, manager.state.value)
        val controller = deliverSelection()
        val winner = if (usedDefault) first.id else second.id
        assertEquals(winner, controller.instanceId.moduleId)
        assertNull(nextStart())

        manager.exit()
        destroyServiceAndReleaseCleanup(controller)
        awaitClosed()
        assertFalse(selectModule())
        assertEquals(winner, deliverSelection().instanceId.moduleId)
    }

    // Cases: CORE-MGR-02, CORE-MGR-03
    @Test
    fun cancellingAReadAllowsRetryAndCancellingAfterAdmissionLeavesTheOpeningIndependent() {
        val settingsScheduler = holdSettingsReads()
        val waiting = testScope.async { manager.selectModule(second.id) }
        scheduler.runCurrent()
        assertFalse(waiting.isCompleted)
        waiting.cancel()
        scheduler.runCurrent()
        assertTrue(waiting.isCancelled)
        assertEquals(StreamingModuleManager.State.NoModule, manager.state.value)
        assertNull(nextStart())

        val result = CompletableDeferred<Boolean>()
        var startBeforeCancellation: Intent? = null
        val retry = testScope.launch {
            val claimed = manager.selectModule()
            startBeforeCancellation = nextStart()
            cancel()
            result.complete(claimed)
        }
        assertTrue(awaitCheckpoint(result) { settingsScheduler.runCurrent() })
        assertNull(startBeforeCancellation)
        assertTrue(retry.isCancelled)
        assertEquals(StreamingModuleManager.State.Opening, manager.state.value)
        val controller = deliverSelection()
        assertEquals(first.id, controller.instanceId.moduleId)
        assertEquals(StreamingModuleManager.State.Running(controller.instanceId, IDLE), manager.state.value)
        assertNull(nextStart())
    }

    // Cases: CORE-MGR-03
    @Test
    fun eligibleSelectionReadFailureLeavesNoModuleAndAllowsRetry() {
        val failure = IllegalStateException("supplied settings read failure")
        val context = CoreSettingsTestContext(app, temporaryFolder.newFolder()).apply {
            filesDirFailure = { failure }
        }
        val settingsScheduler = holdSettingsReads(context)
        val failed = testScope.async { runCatching { manager.selectModule(second.id) } }
        val error = assertIs<IllegalStateException>(awaitCheckpoint(failed) { settingsScheduler.runCurrent() }.exceptionOrNull())
        assertTrue(generateSequence<Throwable>(error) { it.cause }.any { it === failure })
        assertEquals(StreamingModuleManager.State.NoModule, manager.state.value)
        assertNull(nextStart())

        context.filesDirFailure = null
        val retry = testScope.async { manager.selectModule() }
        assertTrue(awaitCheckpoint(retry) { settingsScheduler.runCurrent() })
        assertEquals(first.id, deliverSelection().instanceId.moduleId)
    }

    // Cases: CORE-MGR-03
    @Test
    fun waitingExplicitSelectionReplacesNewerChoiceAfterReadFailure() {
        val failedRead = CompletableDeferred<Unit>()
        val context = CoreSettingsTestContext(app, temporaryFolder.newFolder()).apply {
            filesDirFailure = {
                failedRead.complete(Unit)
                IllegalStateException("supplied settings read failure")
            }
        }
        val settingsScheduler = holdSettingsReads(context)
        val waitingScheduler = TestCoroutineScheduler()
        val waiting = testScope.async(StandardTestDispatcher(waitingScheduler)) { manager.selectModule(first.id) }
        waitingScheduler.runCurrent()
        awaitCheckpoint(failedRead, "waiting selection's settings read failure") { settingsScheduler.runCurrent() }
        assertFalse(waiting.isCompleted)
        assertEquals(StreamingModuleManager.State.NoModule, manager.state.value)
        assertNull(nextStart())

        context.filesDirFailure = null
        val newer = testScope.async { manager.selectModule(second.id) }
        assertFalse(awaitCheckpoint(newer) { settingsScheduler.runCurrent() })
        val current = deliverSelection()
        assertEquals(second.id, current.instanceId.moduleId)
        assertEquals(1, current.startCalls)
        assertSavedSelection(second.id) { settingsScheduler.runCurrent() }
        assertEquals(StreamingModuleManager.State.Running(current.instanceId, IDLE), manager.state.value)
        assertTrue(current.handle.isCurrent())
        assertFalse(waiting.isCompleted)
        assertNull(nextStart())

        assertFalse(awaitCheckpoint(waiting) {
            settingsScheduler.runCurrent()
            waitingScheduler.runCurrent()
        })
        assertEquals(StreamingModuleManager.State.Opening, manager.state.value)
        assertFalse(current.handle.isCurrent())
        assertTrue(current.shutdown.isCompleted)
        awaitCheckpoint(current.cleanupEntered, "current module cleanup to start")
        assertFalse(current.cleanup.isCompleted)
        assertNull(nextStart())

        destroyServiceAndReleaseCleanup(current)
        val replacement = deliver(awaitStartedService())
        assertEquals(first.id, replacement.instanceId.moduleId)
        assertNotEquals(current.instanceId, replacement.instanceId)
        assertEquals(1, replacement.startCalls)
        assertEquals(StreamingModuleManager.State.Running(replacement.instanceId, IDLE), manager.state.value)
        assertSavedSelection(first.id) { settingsScheduler.runCurrent() }
        assertNull(nextStart())
    }

    // Cases: CORE-MGR-02, CORE-MGR-12
    @Test
    fun exitDuringSettingsReadRejectsWaitingSelectionEvenAfterReopen() {
        val settingsScheduler = holdSettingsReads()
        // Let the new session reach Running before resuming the old request.
        val waitingDispatcher = StandardTestDispatcher(TestCoroutineScheduler())
        val waiting = testScope.async(waitingDispatcher) { manager.selectModule(second.id) }
        waitingDispatcher.scheduler.runCurrent()
        assertFalse(waiting.isCompleted)
        assertTrue(manager.exit())
        assertEquals(StreamingModuleManager.State.Closed, manager.state.value)
        assertNull(nextStart())

        val reopening = testScope.async { manager.selectModule() }
        assertTrue(awaitCheckpoint(reopening) { settingsScheduler.runCurrent() })
        val current = deliverSelection()
        assertEquals(first.id, current.instanceId.moduleId)

        assertFalse(awaitCheckpoint(waiting) {
            settingsScheduler.runCurrent()
            waitingDispatcher.scheduler.runCurrent()
        })
        assertEquals(StreamingModuleManager.State.Running(current.instanceId, IDLE), manager.state.value)
        assertNull(nextStart())
    }

    // Cases: CORE-MGR-03, CORE-MGR-12
    @Test
    fun exitSupersedesAFailedSettingsReadEvenAfterReopen() {
        val failedRead = CompletableDeferred<Unit>()
        val context = CoreSettingsTestContext(app, temporaryFolder.newFolder()).apply {
            filesDirFailure = {
                failedRead.complete(Unit)
                IllegalStateException("supplied settings read failure")
            }
        }
        val settingsScheduler = holdSettingsReads(context)
        val waitingScheduler = TestCoroutineScheduler()
        val waiting = testScope.async(StandardTestDispatcher(waitingScheduler)) { manager.selectModule(second.id) }
        waitingScheduler.runCurrent()
        awaitCheckpoint(failedRead) { settingsScheduler.runCurrent() }
        assertFalse(waiting.isCompleted)
        assertTrue(manager.exit())
        assertEquals(StreamingModuleManager.State.Closed, manager.state.value)
        assertNull(nextStart())

        context.filesDirFailure = null
        val reopening = testScope.async { manager.selectModule() }
        assertTrue(awaitCheckpoint(reopening) { settingsScheduler.runCurrent() })
        val current = deliverSelection()
        assertEquals(first.id, current.instanceId.moduleId)

        assertFalse(awaitCheckpoint(waiting) {
            settingsScheduler.runCurrent()
            waitingScheduler.runCurrent()
        })
        assertEquals(StreamingModuleManager.State.Running(current.instanceId, IDLE), manager.state.value)
        assertNull(nextStart())
    }

    // Cases: CORE-MGR-11, CORE-MGR-12
    @Test
    fun exitDuringHeldReplacementPreventsItsServiceStart() {
        val old = open()
        selectModule(second.id)
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Opening, manager.state.value)
        assertNull(nextStart())
        manager.exit()
        assertEquals(StreamingModuleManager.State.Closing, manager.state.value)
        destroyServiceAndReleaseCleanup(old)
        awaitClosed()
        assertEquals(StreamingModuleManager.State.Closed, manager.state.value)
        assertNull(nextStart())
        assertEquals(second.id, open().instanceId.moduleId)
    }

    // Cases: CORE-MGR-03, CORE-MGR-09, CORE-MGR-12
    @Test
    fun heldExitDropsCommandsAndRepeatedExitDoesNotExtendOriginalDeadline() {
        val old = open()
        assertTrue(manager.exit())
        scheduler.runCurrent()
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(2000))
        scheduler.advanceTimeBy(2000.milliseconds)
        scheduler.runCurrent()
        assertFalse(manager.exit())
        assertFalse(selectModule())
        manager.requestStreamStart(old.instanceId)
        manager.requestStreamStop(StreamingModule.CaptureAttemptId(old.instanceId))
        manager.requestRecovery(old.instanceId, Uuid.random())
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Closing, manager.state.value)
        assertTrue(old.commands.isEmpty())
        assertNull(nextStart())
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(1000))
        scheduler.advanceTimeBy(1000.milliseconds)
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Closing, manager.state.value)
        assertFalse(selectModule(second.id))
        assertNull(nextStart())
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(1))
        scheduler.advanceTimeBy(1.milliseconds)
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Closed, manager.state.value)
        assertFalse(old.cleanup.isCompleted)
        assertNull(nextStart())
        selectModule()
        scheduler.runCurrent()
        val start = checkNotNull(nextStart())
        assertEquals(ComponentName(app, first.serviceClass), start.component)
        assertEquals(StreamingModuleManager.State.Opening, manager.state.value)
        assertEquals(listOf(old), controllers)
        releaseCleanup(old)
        awaitCleanupReportDrained(old)
        assertEquals(StreamingModuleManager.State.Opening, manager.state.value)
        assertNull(nextStart())
    }

    // Cases: CORE-MGR-10, CORE-MGR-12
    @Test
    fun exitUsesExpiredShutdownDeadlineBeforeApplyingWorkerFailure() = runBlocking {
        val old = open()
        withTimeout(5.seconds) {
            withContext(Dispatchers.Default) { old.handle.reportFailed(123) }
        }
        assertTrue(old.shutdown.isCompleted)
        assertFalse(old.handle.isCurrent())

        ShadowSystemClock.advanceBy(Duration.ofMillis(3001))
        assertEquals(StreamingModuleManager.State.Running(old.instanceId, IDLE), manager.state.value)
        assertTrue(manager.exit())
        assertEquals(StreamingModuleManager.State.Closed, manager.state.value)
        assertFalse(old.cleanup.isCompleted)

        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Closed, manager.state.value)
    }

    // Cases: CORE-MGR-09
    @Test
    fun throwingCommandsPreserveAdmissionAndLaterCommandsStillRoute() {
        val controller = open()
        val running = StreamingModuleManager.State.Running(controller.instanceId, IDLE)
        val attempt = StreamingModule.CaptureAttemptId(controller.instanceId)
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
            controller.onStartRequest = fail
            controller.onStopRequest = fail
            controller.onRecovery = fail
            manager.requestStreamStart(controller.instanceId)
            scheduler.runCurrent()
            assertTrue(uncaught.isEmpty(), "Unexpected uncaught command failures: $uncaught")
            assertEquals(1, failedCalls)
            assertEquals(running, manager.state.value)
            assertTrue(controller.handle.isCurrent())
            manager.requestStreamStop(attempt, true)
            assertEquals(2, failedCalls)
            assertEquals(running, manager.state.value)
            assertTrue(controller.handle.isCurrent())
            manager.requestRecovery(controller.instanceId, token)
            scheduler.runCurrent()
            assertTrue(uncaught.isEmpty(), "Unexpected uncaught command failures: $uncaught")
            assertEquals(3, failedCalls)
            assertEquals(running, manager.state.value)
            assertTrue(controller.handle.isCurrent())
            controller.onStartRequest = {}
            controller.onStopRequest = {}
            controller.onRecovery = {}
            manager.requestStreamStart(controller.instanceId)
            manager.requestStreamStop(attempt, true)
            manager.requestRecovery(controller.instanceId, token)
            assertEquals(listOf<Command>(Command.Stop(attempt, true)), controller.commands)
            scheduler.runCurrent()
            assertTrue(uncaught.isEmpty(), "Unexpected uncaught command failures: $uncaught")
            assertEquals(3, controller.commands.size)
            assertEquals(setOf(Command.Stop(attempt, true), Command.Start, Command.Recover(token)), controller.commands.toSet())
            assertEquals(running, manager.state.value)
            assertTrue(controller.handle.isCurrent())
        } finally {
            commandThread.uncaughtExceptionHandler = previousHandler
        }
    }

    // Cases: CORE-MGR-04, CORE-MGR-06
    // Supplied defensive dispatch failure, not qualification of Android ordinary-start restrictions.
    @Test
    fun platformStartDispatchFailureSettlesOpeningAndExactRestartCanSucceed() {
        assertStartDispatchFailureSettlesOpeningAndExactRestartCanSucceed {
            throw IllegalStateException("Service start rejected")
        }
    }

    // Cases: CORE-MGR-04, CORE-MGR-06
    @Test
    fun nullServiceDispatchSettlesOpeningAndExactRestartCanSucceed() {
        assertStartDispatchFailureSettlesOpeningAndExactRestartCanSucceed { null }
    }

    private fun assertStartDispatchFailureSettlesOpeningAndExactRestartCanSucceed(rejectDispatch: () -> ComponentName?) {
        var rejectStart = true
        var ordinaryStarts = 0
        var foregroundStarts = 0
        val context = object : ContextWrapper(app) {
            override fun startService(service: Intent): ComponentName? {
                ordinaryStarts++
                return if (rejectStart) rejectDispatch() else checkNotNull(super.startService(service))
            }

            override fun startForegroundService(service: Intent): ComponentName {
                foregroundStarts++
                throw IllegalStateException("Unexpected foreground Service dispatch")
            }
        }
        manager = newManager(listOf(first, second), context)
        val before = SystemClock.elapsedRealtime()
        selectModule(first.id)
        scheduler.runCurrent()
        val failed = assertIs<StreamingModuleManager.State.Failed>(manager.state.value)
        assertEquals(1, ordinaryStarts)
        assertEquals(0, foregroundStarts)
        assertEquals(first.id, failed.instanceId.moduleId)
        assertNull(failed.messageResource)
        assertTrue(controllers.isEmpty())
        assertNull(nextStart())
        assertEquals(before, SystemClock.elapsedRealtime())
        rejectStart = false
        manager.restartModule(failed.instanceId)
        val restarted = deliver(awaitStartedService())
        assertNotEquals(failed.instanceId, restarted.instanceId)
        assertEquals(first.id, restarted.instanceId.moduleId)
        assertEquals(StreamingModuleManager.State.Running(restarted.instanceId, IDLE), manager.state.value)
        assertEquals(2, ordinaryStarts)
        assertEquals(0, foregroundStarts)
        assertEquals(before, SystemClock.elapsedRealtime())
    }

    // Cases: CORE-MGR-06
    // Supplied ordinary dispatch rejection after the Activity stops during preparation.
    @Test
    fun suppliedDispatchRejectionWhenActivityStopsBeforeServiceStartFailsWithoutRetry() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val statesAtDispatch = mutableListOf<Lifecycle.State>()
            var foregroundStarts = 0
            val context = object : ContextWrapper(app) {
                override fun startService(service: Intent): ComponentName {
                    statesAtDispatch.add(activity.get().lifecycle.currentState)
                    throw IllegalStateException("Supplied ordinary Service dispatch rejection")
                }

                override fun startForegroundService(service: Intent): ComponentName {
                    foregroundStarts++
                    error("Expected ordinary Service dispatch")
                }
            }
            manager = newManager(listOf(first, second), context)
            assertEquals(Lifecycle.State.RESUMED, activity.get().lifecycle.currentState)
            selectModule(first.id)
            assertEquals(StreamingModuleManager.State.Opening, manager.state.value)
            assertTrue(statesAtDispatch.isEmpty())

            activity.pause().stop()
            scheduler.runCurrent()

            assertEquals(listOf(Lifecycle.State.CREATED), statesAtDispatch)
            assertEquals(0, foregroundStarts)
            val failed = assertIs<StreamingModuleManager.State.Failed>(manager.state.value)
            assertEquals(first.id, failed.instanceId.moduleId)
            assertNull(failed.messageResource)
            assertTrue(controllers.isEmpty())
            assertTrue(notifications.foregroundActions.isEmpty())
            assertNull(nextStart())
        } finally {
            activity.destroy()
        }
    }

    // Cases: CORE-MGR-06
    // Check at the late checkpoint that a null dispatch result leaves generic failure without an automatic retry.
    @Test
    fun nullStartDispatchResultLeavesGenericFailureByStartupDeadline() {
        var ordinaryStarts = 0
        var foregroundStarts = 0
        val context = object : ContextWrapper(app) {
            override fun startService(service: Intent): ComponentName? {
                ordinaryStarts++
                // Keep the shutdown deadline later than the startup deadline.
                ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(2))
                return null
            }

            override fun startForegroundService(service: Intent): ComponentName {
                foregroundStarts++
                error("Expected ordinary Service dispatch")
            }
        }
        manager = newManager(listOf(first, second), context)
        val beforeStart = SystemClock.elapsedRealtime()
        selectModule(first.id)
        scheduler.runCurrent()
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(2999))
        scheduler.advanceTimeBy(3001.milliseconds)
        scheduler.runCurrent()
        assertEquals(beforeStart + 3001, SystemClock.elapsedRealtime())
        val failed = assertIs<StreamingModuleManager.State.Failed>(manager.state.value)
        assertEquals(first.id, failed.instanceId.moduleId)
        assertNull(failed.messageResource)
        assertTrue(controllers.isEmpty())
        assertTrue(notifications.foregroundActions.isEmpty())
        assertEquals(1, ordinaryStarts)
        assertEquals(0, foregroundStarts)
        assertNull(nextStart())
        assertTrue(manager.exit())
        awaitClosed()
    }

    // Cases: CORE-MGR-05, CORE-MGR-06
    // Robolectric supplies admission after the Activity has stopped.
    @Test
    fun permittedServiceDeliveryCanOpenAfterActivityStops() {
        assertStartupAfterActivityStops(rejectPromotion = false)
    }

    // Cases: CORE-MGR-06
    // A supplied foreground rejection exercises Core's response to the dispatch/delivery gap.
    @Test
    fun suppliedPromotionRejectionAfterActivityStopsFailsWithoutRetry() {
        assertStartupAfterActivityStops(rejectPromotion = true)
    }

    private fun assertStartupAfterActivityStops(rejectPromotion: Boolean) {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            assertEquals(Lifecycle.State.RESUMED, activity.get().lifecycle.currentState)
            selectModule(first.id)
            val start = awaitStartedService()
            assertEquals(ComponentName(app, first.serviceClass), start.component)
            assertEquals(StreamingModuleManager.State.Opening, manager.state.value)

            activity.pause().stop()
            assertEquals(Lifecycle.State.CREATED, activity.get().lifecycle.currentState)
            val host = createHost(start)
            val service = shadowOf(host.get())
            if (rejectPromotion) service.setThrowInStartForeground(IllegalStateException("Supplied promotion rejection"))
            host.startCommand(0, 1)
            if (rejectPromotion) {
                scheduler.runCurrent()
                val failed = assertIs<StreamingModuleManager.State.Failed>(manager.state.value)
                assertEquals(first.id, failed.instanceId.moduleId)
                assertNull(failed.messageResource)
                assertTrue(controllers.isEmpty())
                assertTrue(service.isStoppedBySelf)
            } else {
                val controller = controllers.single()
                controller.handle.reportRunning(IDLE, SystemClock.uptimeMillis())
                scheduler.runCurrent()
                assertEquals(1, controller.startCalls)
                assertEquals(first.slot, service.lastForegroundNotificationId)
                assertEquals(StreamingModuleManager.State.Running(controller.instanceId, IDLE), manager.state.value)
            }
            assertNull(nextStart())
        } finally {
            activity.destroy()
        }
    }

    // Cases: CORE-MGR-14
    @Test
    fun notificationProviderCanExitDuringPublication() {
        val controller = open()
        val publicationEvents = mutableListOf<String>()
        var exitReturned = false
        notifications.onErrorUpdate = { content ->
            if (content == null) {
                publicationEvents.add("clear")
            } else {
                publicationEvents.add("warning entered")
                exitReturned = manager.exit()
                publicationEvents.add("warning returned")
            }
        }
        controller.handle.reportRunning(
            IDLE.copy(error = StreamingModule.Status.Error("operation")),
            SystemClock.uptimeMillis(),
        )
        scheduler.runCurrent()
        assertTrue(exitReturned)
        assertEquals(StreamingModuleManager.State.Closing, manager.state.value)
        assertFalse(controller.handle.isCurrent())
        assertTrue(controller.shutdown.isCompleted)
        val expectedPublicationEvents = listOf("warning entered", "warning returned", "clear")
        assertEquals(expectedPublicationEvents, publicationEvents)
        releaseCleanup(controller)
        awaitClosed()
        assertEquals(StreamingModuleManager.State.Closed, manager.state.value)
        assertEquals(expectedPublicationEvents, publicationEvents)
        assertNull(nextStart())
    }

    // Cases: CORE-MGR-15
    @Test
    fun warningEpisodeSuppressesDetailAndHealthChangesUntilRecovery() {
        val controller = open()
        notifications.errorUpdates.clear()
        notifications.errorDeliveryEnabled = false
        val deliveredWarnings = mutableListOf<StreamingModuleNotifications.ErrorContent>()
        notifications.onErrorUpdate = { content ->
            if (content != null && notifications.areNotificationsEnabled(StreamingModuleNotifications.Channel.Error)) {
                deliveredWarnings.add(content)
            }
        }
        val warning = StreamingModuleNotifications.ErrorContent.ModuleProblem()
        val warningUpdate: Pair<Int, StreamingModuleNotifications.ErrorContent?> = NOTIFICATION_ID_MODULE_ERROR to warning
        val firstWarning = IDLE.copy(error = StreamingModule.Status.Error("first"))
        val changedWarning = IDLE.copy(error = StreamingModule.Status.Error("changed"))
        val freshWarning = IDLE.copy(error = StreamingModule.Status.Error("fresh heartbeat with error"))
        fun report(status: StreamingModule.Status) {
            controller.handle.reportRunning(status, SystemClock.uptimeMillis())
            scheduler.runCurrent()
        }

        report(firstWarning)
        assertEquals(StreamingModuleManager.State.Running(controller.instanceId, firstWarning), manager.state.value)
        assertEquals(listOf(warningUpdate), notifications.errorUpdates)
        assertTrue(deliveredWarnings.isEmpty())

        notifications.errorDeliveryEnabled = true
        report(changedWarning)
        assertEquals(StreamingModuleManager.State.Running(controller.instanceId, changedWarning), manager.state.value)
        ShadowSystemClock.advanceBy(Duration.ofMillis(3001))
        scheduler.advanceTimeBy(3001.milliseconds)
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Unresponsive(controller.instanceId, changedWarning), manager.state.value)
        assertEquals(listOf(warningUpdate), notifications.errorUpdates)

        report(freshWarning)
        assertEquals(StreamingModuleManager.State.Running(controller.instanceId, freshWarning), manager.state.value)
        assertEquals(listOf(warningUpdate), notifications.errorUpdates)
        assertTrue(deliveredWarnings.isEmpty())

        report(IDLE)
        report(IDLE.copy(error = StreamingModule.Status.Error("new episode")))
        assertEquals(
            listOf(warningUpdate, NOTIFICATION_ID_MODULE_ERROR to null, warningUpdate),
            notifications.errorUpdates,
        )
        assertEquals(listOf<StreamingModuleNotifications.ErrorContent>(warning), deliveredWarnings)
    }

    // Cases: CORE-MGR-15
    @Test
    fun terminalProblemReplacesWarningWithItsMessageResource() {
        val controller = open()
        notifications.errorUpdates.clear()
        controller.handle.reportRunning(IDLE.copy(error = StreamingModule.Status.Error("warning")), SystemClock.uptimeMillis())
        scheduler.runCurrent()
        controller.handle.reportFailed(123)
        scheduler.runCurrent()
        assertEquals(
            listOf<Pair<Int, StreamingModuleNotifications.ErrorContent?>>(
                1000 to StreamingModuleNotifications.ErrorContent.ModuleProblem(),
                1000 to StreamingModuleNotifications.ErrorContent.ModuleProblem(123)
            ),
            notifications.errorUpdates,
        )
        assertEquals(StreamingModuleManager.State.Failed(controller.instanceId, 123), manager.state.value)
    }

    // Cases: CORE-MGR-15
    @Test
    fun terminalProblemReplacesWarningWithSameGenericContent() {
        val controller = open()
        notifications.errorUpdates.clear()
        val warningStatus = IDLE.copy(error = StreamingModule.Status.Error("warning"))
        val genericUpdate: Pair<Int, StreamingModuleNotifications.ErrorContent?> =
            NOTIFICATION_ID_MODULE_ERROR to StreamingModuleNotifications.ErrorContent.ModuleProblem()
        controller.handle.reportRunning(warningStatus, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Running(controller.instanceId, warningStatus), manager.state.value)
        assertEquals(listOf(genericUpdate), notifications.errorUpdates)

        controller.handle.reportFailed()
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Failed(controller.instanceId, null), manager.state.value)
        assertEquals(listOf(genericUpdate, genericUpdate), notifications.errorUpdates)
    }

    // Cases: CORE-MGR-15
    @Test
    fun throwingProblemProviderIsNotRetriedUntilAnotherEpisode() {
        val controller = open()
        notifications.errorUpdates.clear()
        val warningUpdate: Pair<Int, StreamingModuleNotifications.ErrorContent?> =
            NOTIFICATION_ID_MODULE_ERROR to StreamingModuleNotifications.ErrorContent.ModuleProblem()
        val clearUpdate = NOTIFICATION_ID_MODULE_ERROR to null
        notifications.onErrorUpdate = { if (it != null) throw IllegalStateException("delivery") }
        val error = IDLE.copy(error = StreamingModule.Status.Error("warning"))
        controller.handle.reportRunning(error, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Running(controller.instanceId, error), manager.state.value)
        assertTrue(controller.handle.isCurrent())
        controller.handle.reportRunning(error.copy(error = StreamingModule.Status.Error("changed")), SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(listOf(warningUpdate), notifications.errorUpdates)

        notifications.onErrorUpdate = { if (it == null) throw IllegalStateException("cancellation") }
        controller.handle.reportRunning(IDLE, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Running(controller.instanceId, IDLE), manager.state.value)
        assertEquals(listOf(warningUpdate, clearUpdate), notifications.errorUpdates)

        val changedHealthyStatus = IDLE.copy(hasConsumer = true)
        controller.handle.reportRunning(changedHealthyStatus, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Running(controller.instanceId, changedHealthyStatus), manager.state.value)
        assertEquals(listOf(warningUpdate, clearUpdate), notifications.errorUpdates)

        notifications.onErrorUpdate = {}
        controller.handle.reportRunning(error, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        controller.handle.reportRunning(IDLE, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(
            listOf(warningUpdate, clearUpdate, warningUpdate, clearUpdate),
            notifications.errorUpdates,
        )
    }

    // Cases: CORE-MGR-15
    @Test
    fun replacementAndExitClearTheOriginalProblem() {
        val original = open()
        original.handle.reportRunning(IDLE.copy(error = StreamingModule.Status.Error("old")), SystemClock.uptimeMillis())
        scheduler.runCurrent()
        notifications.errorUpdates.clear()
        selectModule(second.id)
        assertEquals(listOf<Pair<Int, StreamingModuleNotifications.ErrorContent?>>(1000 to null), notifications.errorUpdates)
        destroyServiceAndReleaseCleanup(original)
        val replacement = deliver(awaitStartedService())
        replacement.handle.reportRunning(IDLE.copy(error = StreamingModule.Status.Error("new")), SystemClock.uptimeMillis())
        scheduler.runCurrent()
        notifications.errorUpdates.clear()
        manager.exit()
        assertEquals(listOf<Pair<Int, StreamingModuleNotifications.ErrorContent?>>(1000 to null), notifications.errorUpdates)
    }

    // Cases: CORE-MGR-05, CORE-MGR-06
    @Test
    fun waitingNotificationConstructionFailureCanBeRetriedExplicitly() {
        assertWaitingForegroundFailure(buildFailure = true)
    }

    // Cases: CORE-MGR-05, CORE-MGR-06
    @Test
    fun waitingPlatformPromotionFailureCanBeRetriedExplicitly() {
        assertWaitingForegroundFailure(buildFailure = false)
    }

    private fun assertWaitingForegroundFailure(buildFailure: Boolean) {
        selectModule(first.id)
        scheduler.runCurrent()
        val host = createHost(checkNotNull(nextStart()))
        val failure = IllegalStateException("waiting foreground")
        if (buildFailure) notifications.buildFailure = failure else shadowOf(host.get()).setThrowInStartForeground(failure)
        host.startCommand(0, 1)
        scheduler.runCurrent()
        val failed = assertIs<StreamingModuleManager.State.Failed>(manager.state.value)
        assertEquals(first.id, failed.instanceId.moduleId)
        assertNull(failed.messageResource)
        assertTrue(controllers.isEmpty())
        assertTrue(shadowOf(host.get()).isStoppedBySelf)
        assertFalse(host.get().enterCaptureForeground(StreamingModule.CaptureAttemptId(failed.instanceId), requiresMicrophoneType = false))
        notifications.buildFailure = null
        destroyHost(host)
        manager.restartModule(failed.instanceId)
        scheduler.runCurrent()
        val restarted = deliver(awaitStartedService())
        assertNotEquals(failed.instanceId, restarted.instanceId)
        assertEquals(first.id, restarted.instanceId.moduleId)
        assertEquals(StreamingModuleManager.State.Running(restarted.instanceId, IDLE), manager.state.value)
    }

    // Cases: CORE-MGR-12
    @Test
    fun exactExitDuringStartupClosesAdmissionBeforeLateStatus() {
        val controller = open(report = false)
        assertTrue(controller.handle.isCurrent())
        notifications.errorUpdates.clear()
        controller.handle.reportRunning(
            IDLE.copy(isStreaming = true, error = StreamingModule.Status.Error("old")),
            SystemClock.uptimeMillis(),
        )
        assertEquals(StreamingModuleManager.State.Opening, manager.state.value)
        assertTrue(manager.exit(controller.instanceId))
        assertFalse(controller.handle.isCurrent())
        assertTrue(controller.shutdown.isCompleted)
        assertEquals(StreamingModuleManager.State.Closing, manager.state.value)
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Closing, manager.state.value)
        controller.handle.reportRunning(IDLE, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        assertEquals(StreamingModuleManager.State.Closing, manager.state.value)
        releaseCleanup(controller)
        awaitClosed()
        assertEquals(StreamingModuleManager.State.Closed, manager.state.value)
        assertNull(nextStart())
        assertEquals(emptyList(), notifications.errorUpdates.mapNotNull { it.second })
    }

    // Cases: CORE-MGR-08, CORE-MGR-09
    @Test
    fun unresponsiveControllerReceivesExactStopAndRecoveryWithoutNotificationOrigin() {
        val controller = open()
        ShadowSystemClock.advanceBy(Duration.ofMillis(3001))
        scheduler.advanceTimeBy(3001.milliseconds)
        scheduler.runCurrent()
        assertIs<StreamingModuleManager.State.Unresponsive>(manager.state.value)
        val attempt = StreamingModule.CaptureAttemptId(controller.instanceId)
        val token = Uuid.random()
        manager.requestStreamStop(attempt)
        manager.requestRecovery(controller.instanceId, token)
        assertEquals(listOf<Command>(Command.Stop(attempt, false)), controller.commands)
        scheduler.runCurrent()
        assertEquals(listOf(Command.Stop(attempt, false), Command.Recover(token)), controller.commands)
        assertTrue(controller.handle.isCurrent())
    }

    private fun newManager(descriptors: List<StreamingModule>, context: Context = app): StreamingModuleManagerImpl =
        StreamingModuleManagerImpl(descriptors, context, settings, notifications, dispatcher)

    private fun newController(
        handle: StreamingModule.Controller.ManagerHandle,
        instanceId: StreamingModule.InstanceId = handle.instanceId,
    ): FakeController = FakeController(handle, instanceId).also(controllers::add)

    private fun nextStart(): Intent? = shadowOf(app).nextStartedService

    private fun createHost(intent: Intent): ServiceController<ManagerHost> {
        check(services.none { it.get() is ManagerHost }) { "Deliver to the live Service or destroy it before creating another" }
        return Robolectric.buildService(ManagerHost::class.java, intent).create().also { services.add(it) }
    }

    private fun deliverAdditionalStart(host: ServiceController<out StreamingModuleService>, intent: Intent, startId: Int) {
        val mainLooper = shadowOf(Looper.getMainLooper())
        mainLooper.runPaused { host.get().onStartCommand(intent, 0, startId) }
        mainLooper.idleIfPaused()
    }

    private fun destroyHost(host: ServiceController<out StreamingModuleService>) {
        check(services.remove(host)) { "Service host was already destroyed" }
        host.destroy()
    }

    private fun selectModule(moduleId: StreamingModule.Id? = null): Boolean =
        runBlocking { withTimeout(5.seconds) { manager.selectModule(moduleId) } }

    private fun open(report: Boolean = true): FakeController {
        selectModule()
        return deliverSelection(report)
    }

    private fun deliverSelection(report: Boolean = true): FakeController {
        scheduler.runCurrent()
        return deliver(checkNotNull(nextStart()), report)
    }

    private fun deliver(intent: Intent, report: Boolean = true): FakeController {
        val previouslyCreated = controllers.size
        createHost(intent).startCommand(0, 1)
        check(controllers.size == previouslyCreated + 1) { "Expected a Controller for the delivered start" }
        val controller = controllers.last()
        if (report) controller.handle.reportRunning(IDLE, SystemClock.uptimeMillis())
        scheduler.runCurrent()
        return controller
    }

    private fun restartAfterCleanup(original: FakeController): FakeController {
        val originalIdentity = original.instanceId
        manager.restartModule(originalIdentity.copy())
        assertEquals(StreamingModuleManager.State.Opening, manager.state.value)
        assertFalse(original.handle.isCurrent())
        assertTrue(original.shutdown.isCompleted)
        scheduler.runCurrent()
        assertNull(nextStart())

        destroyServiceAndReleaseCleanup(original)
        val replacement = deliver(awaitStartedService())
        assertEquals(originalIdentity.moduleId, replacement.instanceId.moduleId)
        assertNotEquals(originalIdentity, replacement.instanceId)
        assertEquals(originalIdentity, original.handle.instanceId)
        assertEquals(StreamingModuleManager.State.Running(replacement.instanceId, IDLE), manager.state.value)
        return replacement
    }

    private fun holdSettingsReads(
        context: CoreSettingsTestContext = CoreSettingsTestContext(app, temporaryFolder.newFolder()),
    ): TestCoroutineScheduler {
        val settingsScheduler = TestCoroutineScheduler()
        settings = StreamingSettingsStore(context, StandardTestDispatcher(settingsScheduler))
        manager = newManager(listOf(first, second))
        return settingsScheduler
    }

    private fun assertSavedSelection(expected: StreamingModule.Id, pumpSettings: () -> Unit = {}) {
        val saved = testScope.async(Dispatchers.Default) {
            while (settings.read().selectedModuleId != expected) delay(1.milliseconds)
        }
        awaitCheckpoint(saved, "saved selection ${expected.value}", pumpSettings)
    }

    private fun assertUnsuccessfulCleanupSettles(exit: Boolean, failure: Exception? = null) {
        val old = open()
        val before = SystemClock.elapsedRealtime()
        if (exit) manager.exit() else selectModule(second.id)
        scheduler.runCurrent()
        assertFalse(old.handle.isCurrent())
        assertFalse(old.cleanup.isCompleted)
        assertNull(nextStart())
        destroyServiceAndReleaseCleanup(old, completed = false, failure = failure)
        val replacementStart = if (exit) {
            awaitClosed()
            null
        } else awaitStartedService()
        assertEquals(before, SystemClock.elapsedRealtime())
        val replacement = if (replacementStart == null) {
            assertEquals(StreamingModuleManager.State.Closed, manager.state.value)
            assertNull(nextStart())
            open()
        } else deliver(replacementStart)
        assertEquals(if (exit) first.id else second.id, replacement.instanceId.moduleId)
        assertEquals(StreamingModuleManager.State.Running(replacement.instanceId, IDLE), manager.state.value)
    }

    private fun awaitStartedService(): Intent = awaitManagerCheckpoint("ordinary Service dispatch", ::nextStart)

    private fun awaitClosed() {
        awaitManagerCheckpoint("Closed after Exit") {
            Unit.takeIf { manager.state.value == StreamingModuleManager.State.Closed }
        }
    }

    private fun <T : Any> awaitManagerCheckpoint(description: String, observe: () -> T?): T =
        checkNotNull(runBlocking {
            withTimeoutOrNull(5.seconds) {
                var observed: T?
                do {
                    scheduler.runCurrent()
                    observed = observe()
                    if (observed == null) delay(1.milliseconds)
                } while (observed == null)
                observed
            }
        }) { "Timed out waiting for $description, state=${manager.state.value}" }

    private fun <T> awaitCheckpoint(
        signal: Deferred<T>,
        description: String = "test checkpoint",
        runOtherTasks: () -> Unit = {},
    ): T {
        val result = runBlocking {
            withTimeoutOrNull(5.seconds) {
                while (!signal.isCompleted) {
                    runOtherTasks()
                    scheduler.runCurrent()
                    if (!signal.isCompleted) delay(1.milliseconds)
                }
            } ?: error("Timed out waiting for $description")
            signal.await()
        }
        scheduler.runCurrent()
        return result
    }

    private fun destroyServiceAndReleaseCleanup(controller: FakeController, completed: Boolean = true, failure: Exception? = null) {
        // The fixture supplies destruction separately from the Controller's cleanup outcome.
        destroyHost(services.single())
        assertEquals(1, controller.destructionCalls)
        releaseCleanup(controller, completed, failure)
    }

    private fun releaseCleanup(controller: FakeController, completed: Boolean = true, failure: Exception? = null) {
        awaitCheckpoint(controller.cleanupEntered, "fake cleanup to start for ${controller.instanceId}")
        if (failure == null) controller.cleanup.complete(completed)
        else controller.cleanup.completeExceptionally(failure)
    }

    private fun awaitCleanupReportDrained(controller: FakeController) {
        // The manager calls awaitCleanup directly on its cleanup worker, which submits Finished before its Job completes.
        // Drain the dispatcher after that completion signal because applying Finished can leave the public state unchanged.
        awaitCheckpoint(controller.cleanupWorkerFinished, "cleanup worker to finish for ${controller.instanceId}")
    }

    private data class Descriptor(
        val name: String,
        override val priority: Int,
        val slot: Int = 400,
        val service: Class<out StreamingModuleService> = ManagerHost::class.java,
    ) : StreamingModule {
        override val id = StreamingModule.Id(name)
        override val description = StreamingModule.Description(1, 1, 1, 1, 1, 1, 1)
        override val serviceClass get() = service
        override val foregroundSlot = object : StreamingModuleNotifications.ForegroundSlot {
            override val id = slot
        }
    }

    internal sealed interface Command {
        data object Start : Command
        data class Stop(val attempt: StreamingModule.CaptureAttemptId, val fromNotification: Boolean) : Command
        data class Recover(val token: Uuid) : Command
    }

    internal class FakeController(
        val handle: StreamingModule.Controller.ManagerHandle,
        override val instanceId: StreamingModule.InstanceId,
    ) : StreamingModule.Controller {
        val commands = mutableListOf<Command>()
        var startCalls = 0
        var onStart: () -> Unit = {}
        var onStartRequest: () -> Unit = {}
        var onStopRequest: () -> Unit = {}
        var onRecovery: () -> Unit = {}
        var onShutdown: () -> Unit = {}
        val shutdown = CompletableDeferred<Unit>()
        val cleanup = CompletableDeferred<Boolean>()
        val cleanupEntered = CompletableDeferred<Unit>()
        val cleanupWorkerFinished = CompletableDeferred<Unit>()
        var destructionCalls = 0
            private set

        override fun startModule() {
            startCalls++
            onStart()
        }

        override fun requestStreamStart() {
            onStartRequest()
            commands.add(Command.Start)
        }

        override fun requestStreamStop(attempt: StreamingModule.CaptureAttemptId, fromNotification: Boolean) {
            onStopRequest()
            commands.add(Command.Stop(attempt, fromNotification))
        }

        override fun requestRecovery(errorToken: Uuid) {
            onRecovery()
            commands.add(Command.Recover(errorToken))
        }

        override fun requestModuleShutdown() {
            shutdown.complete(Unit)
            onShutdown()
        }

        override suspend fun awaitCleanup(): Boolean {
            currentCoroutineContext().job.invokeOnCompletion { cause ->
                if (cause == null) {
                    cleanupWorkerFinished.complete(Unit)
                } else {
                    cleanupWorkerFinished.completeExceptionally(cause)
                }
            }
            cleanupEntered.complete(Unit)
            return cleanup.await()
        }

        override fun onServiceDestroyed() {
            destructionCalls++
        }

        @Composable
        override fun Content(layout: @Composable (StreamingModule.Ui) -> Unit) = Unit
    }

    private class Notifications : StreamingModuleNotifications {
        var onErrorUpdate: (StreamingModuleNotifications.ErrorContent?) -> Unit = {}
        var onForegroundBuilt: () -> Unit = {}
        var buildFailure: RuntimeException? = null
        var errorDeliveryEnabled = true
        val errorUpdates = mutableListOf<Pair<Int, StreamingModuleNotifications.ErrorContent?>>()
        val foregroundActions = mutableListOf<StreamingModuleNotifications.ForegroundAction>()

        override fun buildForeground(action: StreamingModuleNotifications.ForegroundAction): Notification {
            buildFailure?.let { throw it }
            foregroundActions.add(action)
            return Notification.Builder(RuntimeEnvironment.getApplication(), "test").setSmallIcon(1).build().also { onForegroundBuilt() }
        }

        override fun updateError(notificationId: Int, content: StreamingModuleNotifications.ErrorContent?) {
            errorUpdates.add(notificationId to content)
            onErrorUpdate(content)
        }

        override fun areNotificationsEnabled(channel: StreamingModuleNotifications.Channel) =
            channel != StreamingModuleNotifications.Channel.Error || errorDeliveryEnabled

        override fun channelSettingsIntent(channel: StreamingModuleNotifications.Channel): Intent? = null
    }

    private companion object {
        val IDLE = StreamingModule.Status(isStreaming = false, hasConsumer = false, captureAttempt = null, error = null)
    }
}

internal open class ManagerHost : StreamingModuleService() {
    override fun createController(managerHandle: StreamingModule.Controller.ManagerHandle): StreamingModule.Controller = factory(managerHandle)

    companion object {
        var factory: (StreamingModule.Controller.ManagerHandle) -> StreamingModule.Controller = { error("No factory") }
    }
}

internal class OtherManagerHost : StreamingModuleService() {
    override fun createController(managerHandle: StreamingModule.Controller.ManagerHandle): StreamingModule.Controller =
        ManagerHost.factory(managerHandle)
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
