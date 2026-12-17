package io.screenstream.core.manager

import android.app.Application
import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.Composable
import io.screenstream.core.CoreKoinTestRule
import io.screenstream.core.StreamingModuleManager
import io.screenstream.core.StreamingModuleManager.State
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModule.Status
import io.screenstream.core.module.StreamingModuleNotifications
import io.screenstream.core.module.StreamingModuleNotifications.ErrorContent
import io.screenstream.core.module.StreamingModuleService
import io.screenstream.core.settings.CoreSettingsTestContext
import io.screenstream.core.settings.StreamingSettingsStore
import io.screenstream.core.settings.seedCoreSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.koin.core.context.loadKoinModules
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

internal abstract class ManagerTestHost {
    @get:Rule(order = Int.MIN_VALUE)
    val koin = CoreKoinTestRule()

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    protected val scheduler = TestCoroutineScheduler()
    private val dispatcher = StandardTestDispatcher(scheduler)
    protected val testScope = CoroutineScope(SupervisorJob() + dispatcher)
    protected val notifications = ManagerNotifications()
    protected val services = mutableListOf<ServiceController<out StreamingModuleService>>()
    protected val controllers = mutableListOf<FakeController>()
    protected val app: Application get() = RuntimeEnvironment.getApplication()
    protected val first = Descriptor("first", 20)
    protected val second = Descriptor("second", 10)
    protected var descriptors: List<StreamingModule> = listOf(first, second)

    protected open val seedSelection = true
    protected val settingsContext by lazy { CoreSettingsTestContext(app, temporaryFolder.newFolder()) }
    protected val settingsDispatcher by lazy { SettingsDispatcher() }
    protected val settings by lazy { StreamingSettingsStore(settingsContext, settingsDispatcher) }
    protected val dispatch by lazy { StartRecorder(app) }
    private val activeManager = lazy {
        newManager(descriptors).also { instance ->
            loadKoinModules(module {
                single { instance }
                single<StreamingModuleManager> { instance }
                single<StreamingModuleNotifications> { notifications }
            })
        }
    }
    protected val manager by activeManager
    private lateinit var previousFactory: (StreamingModule.Controller.ManagerHandle) -> StreamingModule.Controller

    @Before
    fun setUpManager() {
        previousFactory = ManagerHost.factory
        ManagerHost.factory = { handle -> newController(handle) }
        if (seedSelection) {
            runBlocking { withTimeout(5.seconds) { seedCoreSettings(settingsContext, """{"selectedModuleId":{"value":"first"}}""") } }
        }
    }

    @After
    fun tearDownManager() {
        var failure: Throwable? = null
        fun cleanUp(step: () -> Unit) {
            try {
                step()
            } catch (cause: Throwable) {
                val first = failure
                if (first == null) failure = cause else if (first !== cause) first.addSuppressed(cause)
            }
        }

        notifications.onErrorUpdate = {}
        notifications.onForegroundBuilt = {}
        try {
            if (activeManager.isInitialized()) cleanUp { manager.exit() }
            controllers.forEach { cleanUp { it.cleanup.complete(true) } }
            if (activeManager.isInitialized()) {
                controllers.forEach { cleanUp { awaitCleanupReportDrained(it) } }
                cleanUp { awaitClosed() }
                cleanUp { drainSettings() }
            }
            cleanUp { testScope.cancel() }
            services.toList().asReversed().forEach { cleanUp { destroyHost(it) } }
            cleanUp { scheduler.runCurrent() }
        } finally {
            ManagerHost.factory = previousFactory
        }
        failure?.let { throw it }
    }

    protected fun newManager(modules: List<StreamingModule>): StreamingModuleManagerImpl =
        StreamingModuleManagerImpl(modules, dispatch, settings, notifications, dispatcher)

    protected fun newController(
        handle: StreamingModule.Controller.ManagerHandle,
        instanceId: StreamingModule.InstanceId = handle.instanceId,
    ): FakeController = FakeController(handle, instanceId).also(controllers::add)

    protected fun takeNextStartIntent(): Intent? = shadowOf(app).nextStartedService

    protected fun createHost(intent: Intent): ServiceController<ManagerHost> {
        check(services.none { it.get() is ManagerHost }) { "Deliver to the live Service or destroy it before creating another" }
        return Robolectric.buildService(ManagerHost::class.java, intent).create().also { services.add(it) }
    }

    protected fun deliverStartCommand(host: ServiceController<out StreamingModuleService>, intent: Intent, startId: Int) {
        val mainLooper = shadowOf(Looper.getMainLooper())
        mainLooper.runPaused { host.get().onStartCommand(intent, 0, startId) }
        mainLooper.idleIfPaused()
    }

    protected fun destroyHost(host: ServiceController<out StreamingModuleService>) {
        check(services.remove(host)) { "Service host was already destroyed" }
        host.destroy()
    }

    protected fun openInitialModule(): Boolean = withManagerPaused("initial opening") { manager.openInitialModule() }

    protected fun <T> withManagerPaused(description: String, operation: suspend () -> T): T = runBlocking {
        // The timeout must not own the request. An admitted edit needs both queues even after cancellation.
        val caller = StandardTestDispatcher()
        val request = testScope.async(caller) { operation() }
        suspend fun pumpUntilDone() = withTimeoutOrNull(5.seconds) {
            while (!request.isCompleted) {
                caller.scheduler.runCurrent()
                if (request.isCompleted) break
                settingsDispatcher.runCurrent()
                yield()
            }
            true
        } == true

        try {
            check(pumpUntilDone()) { "Timed out waiting for $description" }
            request.await()
        } finally {
            if (!request.isCompleted) {
                request.cancel()
                check(pumpUntilDone()) { "Timed out cleaning up $description" }
            }
        }
    }

    protected fun open(reportIdle: Boolean = true): FakeController {
        openInitialModule()
        return deliverSelection(reportIdle)
    }

    protected fun deliverSelection(reportIdle: Boolean = true): FakeController {
        scheduler.runCurrent()
        return deliver(checkNotNull(takeNextStartIntent()), reportIdle)
    }

    protected fun deliver(intent: Intent, reportIdle: Boolean = true): FakeController {
        val previouslyCreated = controllers.size
        createHost(intent).startCommand(0, 1)
        check(controllers.size == previouslyCreated + 1) { "Expected a Controller for the delivered start" }
        val controller = controllers.last()
        if (reportIdle) {
            check(controller.startCalls == 1 && controller.handle.isAdmitted()) {
                "Cannot report idle for ${controller.instanceId}: starts=${controller.startCalls}, admitted=${controller.handle.isAdmitted()}"
            }
            controller.handle.reportStatus(IDLE, SystemClock.uptimeMillis())
        }
        scheduler.runCurrent()
        return controller
    }

    protected fun restartAfterCleanup(original: FakeController): FakeController {
        val originalIdentity = original.instanceId
        manager.restartModule(originalIdentity.copy())
        assertEquals(State.Opening, manager.state.value)
        assertFalse(original.handle.isAdmitted())
        assertTrue(original.shutdownRequested.isCompleted)
        scheduler.runCurrent()
        assertNull(takeNextStartIntent())

        destroyServiceAndReleaseCleanup(original)
        val replacement = deliver(awaitStartIntent())
        assertEquals(originalIdentity.moduleId, replacement.instanceId.moduleId)
        assertNotEquals(originalIdentity, replacement.instanceId)
        assertEquals(originalIdentity, original.handle.instanceId)
        assertEquals(State.Running(replacement.instanceId, IDLE), manager.state.value)
        return replacement
    }

    protected fun advanceClock(millis: Long, deepSleep: Boolean = false) {
        if (deepSleep) ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(millis))
        else ShadowSystemClock.advanceBy(Duration.ofMillis(millis))
        scheduler.advanceTimeBy(millis.milliseconds)
        scheduler.runCurrent()
    }

    protected fun awaitStartIntent(): Intent = awaitResult("ordinary Service dispatch", ::takeNextStartIntent)

    protected fun awaitClosed() {
        awaitResult("Closed after Exit") { Unit.takeIf { manager.state.value == State.Closed } }
    }

    protected fun drainSettings() {
        // Each finished write can resume the next one on the manager queue.
        awaitResult("queued settings edits") {
            settingsDispatcher.runCurrent()
            scheduler.runCurrent()
            Unit.takeIf { settingsDispatcher.requests.all { it.isCompleted } }
        }
    }

    protected fun <T : Any> awaitResult(description: String, observe: () -> T?): T = runBlocking {
        withTimeoutOrNull(5.seconds) {
            var result: T?
            do {
                scheduler.runCurrent()
                result = observe()
                if (result == null) yield()
            } while (result == null)
            result
        } ?: error("Timed out waiting for $description, state=${manager.state.value}")
    }

    protected fun <T> awaitCheckpoint(
        signal: Deferred<T>,
        description: String = "test checkpoint",
        runOtherTasks: () -> Unit = {},
    ): T {
        awaitResult(description, {
            runOtherTasks()
            Unit.takeIf { signal.isCompleted }
        })
        scheduler.runCurrent()
        return runBlocking { signal.await() }
    }

    protected fun destroyServiceAndReleaseCleanup(controller: FakeController, cleanupConfirmed: Boolean = true, failure: Exception? = null) {
        // The fixture supplies destruction separately from the Controller's cleanup outcome.
        destroyHost(services.single())
        assertEquals(1, controller.destructionCalls)
        releaseCleanup(controller, cleanupConfirmed, failure)
    }

    protected fun releaseCleanup(controller: FakeController, cleanupConfirmed: Boolean = true, failure: Exception? = null) {
        awaitCheckpoint(controller.cleanupEntered, "fake cleanup to start for ${controller.instanceId}")
        if (failure == null) controller.cleanup.complete(cleanupConfirmed)
        else controller.cleanup.completeExceptionally(failure)
    }

    protected fun awaitCleanupReportDrained(controller: FakeController) {
        // The manager calls awaitCleanup directly on its cleanup worker, which submits Finished before its Job completes.
        // Drain the dispatcher after that completion signal because applying Finished can leave the public state unchanged.
        awaitCheckpoint(controller.cleanupWorkerFinished, "cleanup worker to finish for ${controller.instanceId}")
    }

    internal data class Descriptor(
        val name: String,
        override val priority: Int,
        val slot: Int = 400,
        val service: Class<out StreamingModuleService> = ManagerHost::class.java,
    ) : StreamingModule {
        override val id = StreamingModule.Id(name)
        override val description = StreamingModule.Description(1, 1, 1, 1, 1, 1, 1)
        override val serviceClass get() = service
        override val foregroundSlot = StreamingModuleNotifications.ForegroundSlot(slot)
    }

    internal sealed interface Command {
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
        var onStopRequest: () -> Unit = {}
        var onRecovery: () -> Unit = {}
        var onShutdown: () -> Unit = {}
        val shutdownRequested = CompletableDeferred<Unit>()
        val cleanup = CompletableDeferred<Boolean>()
        val cleanupEntered = CompletableDeferred<Thread>()
        val cleanupWorkerFinished = CompletableDeferred<Unit>()
        var destructionCalls = 0
            private set

        override fun startModule() {
            startCalls++
            onStart()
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
            shutdownRequested.complete(Unit)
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
            cleanupEntered.complete(Thread.currentThread())
            return cleanup.await()
        }

        override fun onServiceDestroyed() {
            destructionCalls++
        }

        @Composable
        override fun Content(layout: @Composable (StreamingModule.Ui) -> Unit) = Unit
    }

    internal class StartRecorder(base: Context) : ContextWrapper(base) {
        var onDispatch: ((Intent) -> ComponentName?)? = null
        val starts = mutableListOf<Intent>()
        var foregroundStarts = 0
            private set

        override fun startService(service: Intent): ComponentName? {
            starts.add(service)
            val handler = onDispatch ?: return super.startService(service)
            return handler(service)
        }

        override fun startForegroundService(service: Intent): ComponentName {
            foregroundStarts++
            error("Unexpected foreground Service dispatch")
        }
    }

    // Track each call entering the store from the test thread. Its withContext job ends after
    // the actual read or edit, even when the durable value is unchanged or the write fails.
    internal class SettingsDispatcher : CoroutineDispatcher() {
        private val queue = StandardTestDispatcher()
        private val owner = Thread.currentThread()
        private var pumping = false
        val requests = mutableListOf<Job>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (Thread.currentThread() === owner && !pumping) requests.add(context.job)
            queue.dispatch(context, block)
        }

        fun runCurrent() {
            pumping = true
            try {
                queue.scheduler.runCurrent()
            } finally {
                pumping = false
            }
        }
    }
}

internal val IDLE = Status(isStreaming = false, hasConsumer = false, captureAttempt = null, error = null)

internal class ManagerNotifications : StreamingModuleNotifications {
    var onErrorUpdate: (ErrorContent?) -> Unit = {}
    var onForegroundBuilt: () -> Unit = {}
    var buildFailure: RuntimeException? = null
    var errorDeliveryEnabled = true
    val errorUpdates = mutableListOf<Pair<Int, ErrorContent?>>()
    val foregroundActions = mutableListOf<StreamingModuleNotifications.ForegroundAction>()

    override fun buildForeground(action: StreamingModuleNotifications.ForegroundAction): Notification {
        foregroundActions.add(action)
        buildFailure?.let { throw it }
        return Notification.Builder(RuntimeEnvironment.getApplication(), "test").setSmallIcon(1).build().also { onForegroundBuilt() }
    }

    override fun updateError(notificationId: Int, content: ErrorContent?) {
        errorUpdates.add(notificationId to content)
        onErrorUpdate(content)
    }

    override fun areNotificationsEnabled(channel: StreamingModuleNotifications.Channel) =
        channel != StreamingModuleNotifications.Channel.Error || errorDeliveryEnabled

    override fun channelSettingsIntent(channel: StreamingModuleNotifications.Channel): Intent? = null
}

internal class ManagerHost : StreamingModuleService() {
    override fun createController(managerHandle: StreamingModule.Controller.ManagerHandle): StreamingModule.Controller = factory(managerHandle)

    companion object {
        var factory: (StreamingModule.Controller.ManagerHandle) -> StreamingModule.Controller = { error("No factory") }
    }
}

internal class OtherManagerHost : StreamingModuleService() {
    override fun createController(managerHandle: StreamingModule.Controller.ManagerHandle): StreamingModule.Controller =
        ManagerHost.factory(managerHandle)
}
