package io.screenstream.core.module

import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.core.app.NotificationCompat
import io.screenstream.core.StreamingModuleManager
import io.screenstream.core.manager.StreamingModuleManagerImpl
import io.screenstream.core.settings.StreamingSettingsStore
import io.screenstream.core.settings.seedCoreSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.koin.core.context.loadKoinModules
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.shadow.api.Shadow
import java.io.File
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Uses the real Core manager, intercepted Service dispatch and a Robolectric-driven Service lifecycle.
 * The fixture supplies the controller’s cleanup result.
 */
internal class ServiceTestHost(private val directory: File) : AutoCloseable {
    val scheduler = TestCoroutineScheduler()
    val notifications = ServiceNotifications()
    lateinit var manager: StreamingModuleManagerImpl
        private set
    private lateinit var lifecycle: ServiceController<CoreServiceHost>
    var factoryCalls = 0
        private set
    var foregroundIdAtFactory: Int? = null
        private set
    var notificationAtFactory: Notification? = null
        private set
    val service: CoreServiceHost get() = lifecycle.get()
    val startIntent: Intent get() = lifecycle.getIntent()
    private var createdController: ServiceControllerProbe? = null
    val controllerCreated: Boolean get() = createdController != null
    val controller: ServiceControllerProbe get() = checkNotNull(createdController)
    val platform: ServicePlatformShadow get() = Shadow.extract(service)
    val posts: ServiceNotificationShadow get() = Shadow.extract(service.getSystemService(NotificationManager::class.java))
    val appOps: ServiceAppOpsShadow get() = Shadow.extract(service.getSystemService(AppOpsManager::class.java))
    var destroyed: Boolean = false
        private set

    inline fun <T> withService(startImmediately: Boolean = true, block: (ServiceTestHost) -> T): T = use { host ->
        host.start(startImmediately)
        block(host)
    }

    private fun start(startImmediately: Boolean) {
        val app: Context = RuntimeEnvironment.getApplication()
        val starts = ArrayDeque<Intent>()
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = directory
            override fun startService(service: Intent): ComponentName {
                starts.addLast(service)
                return checkNotNull(service.component)
            }

            override fun startForegroundService(service: Intent): ComponentName = error("Expected ordinary Service dispatch")
        }
        runBlocking {
            withTimeout(5.seconds) {
                seedCoreSettings(context, """{"selectedModuleId":{"value":"service-test"}}""")
            }
        }
        manager = StreamingModuleManagerImpl(
            listOf(ServiceDescriptor), context, StreamingSettingsStore(context), notifications, StandardTestDispatcher(scheduler),
        )
        loadKoinModules(module {
            single { manager }
            single<StreamingModuleManager> { manager }
            single<StreamingModuleNotifications> { notifications }
        })
        runBlocking { withTimeout(5.seconds) { check(!manager.openInitialModule()) } }
        scheduler.runCurrent()
        check(manager.state.value == StreamingModuleManager.State.Opening)
        lifecycle = Robolectric.buildService(CoreServiceHost::class.java, starts.single())
        service.factory = { handle ->
            factoryCalls++
            foregroundIdAtFactory = platform.lastForegroundNotificationId
            if (platform.isLastForegroundNotificationAttached) notificationAtFactory = platform.lastForegroundNotification
            ServiceControllerProbe(handle).also { createdController = it }
        }
        lifecycle.create()
        if (startImmediately) {
            deliverStart()
            check(controller.started)
        }
    }

    fun deliverStart() {
        lifecycle.startCommand(0, 1)
        scheduler.runCurrent()
    }

    fun attempt(): StreamingModule.CaptureAttemptId = StreamingModule.CaptureAttemptId(controller.instanceId)

    fun lastPostedAction(): StreamingModuleNotifications.ForegroundAction {
        val post = posts.successful.last()
        check(post.id == ServiceDescriptor.foregroundSlot.id)
        return notifications.actionsByTitle.getValue(checkNotNull(post.title))
    }

    fun foregroundEffectCounts(): List<Int> = listOf(
        notifications.buildAttempts.size, notifications.builtTitles.size, platform.promotionAttempts.size,
        posts.attempts.size, notifications.channelChecks.size,
    )

    fun drainMain() = shadowOf(Looper.getMainLooper()).idle()

    fun destroy() {
        if (destroyed) return
        destroyed = true
        lifecycle.destroy()
    }

    override fun close() {
        var failure: Throwable? = null
        fun cleanUp(step: () -> Unit) {
            try {
                step()
            } catch (cause: Throwable) {
                val first = failure
                if (first == null) failure = cause else if (first !== cause) first.addSuppressed(cause)
            }
        }

        cleanUp { createdController?.onDestroyed = {} }
        cleanUp { createdController?.onShutdown = {} }
        if (::lifecycle.isInitialized) {
            cleanUp { platform.stopFailure = null }
            cleanUp { appOps.unwatchFailure = null }
        }
        cleanUp { createdController?.cleanup?.complete(true) }
        if (::manager.isInitialized) cleanUp { manager.exit() }
        if (::lifecycle.isInitialized) cleanUp { destroy() }
        if (::manager.isInitialized) cleanUp { awaitClosed() }
        failure?.let { throw it }
    }

    fun awaitClosed() {
        // A deadline can close the manager before its cleanup worker has submitted its final report.
        val closed = runBlocking {
            withTimeoutOrNull(5.seconds) {
                scheduler.runCurrent()
                while (manager.state.value != StreamingModuleManager.State.Closed ||
                    (controllerCreated && controller.cleanupWorker?.isCompleted != true)
                ) {
                    yield()
                    scheduler.runCurrent()
                }
                scheduler.runCurrent()
            }
        }
        checkNotNull(closed) { "Timed out waiting for Service host manager to close, state=${manager.state.value}" }
    }
}

internal suspend fun <T> ServiceTestHost.withQueuedWorker(
    operation: suspend () -> T,
    verify: suspend (Deferred<T>) -> Unit,
): Unit = coroutineScope {
    val scope = this
    var pending: Deferred<T>? = null
    var failure: Throwable? = null
    try {
        val worker = withTimeout(5.seconds) {
            withContext(Dispatchers.Default) {
                // Reach the first suspension on the worker. A timeout can discard the return value.
                scope.async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { operation() }.also { pending = it }
            }
        }
        verify(worker)
    } catch (cause: Throwable) {
        failure = cause
        throw cause
    } finally {
        try {
            pending?.cancel()
            // A NonCancellable operation queued on paused Main still needs the looper to run.
            drainMain()
            withContext(NonCancellable) { withTimeout(5.seconds) { pending?.join() } }
        } catch (cleanup: Throwable) {
            val original = failure ?: throw cleanup
            if (original !== cleanup) original.addSuppressed(cleanup)
        }
    }
}

internal class CoreServiceHost : StreamingModuleService() {
    lateinit var factory: (StreamingModule.Controller.ManagerHandle) -> StreamingModule.Controller

    override fun createController(managerHandle: StreamingModule.Controller.ManagerHandle): StreamingModule.Controller = factory(managerHandle)
}

internal object ServiceDescriptor : StreamingModule {
    override val id = StreamingModule.Id("service-test")
    override val priority = 1
    override val description = StreamingModule.Description(1, 2, 3, 4, 5, 6, 7)
    override val serviceClass: Class<out StreamingModuleService> = CoreServiceHost::class.java
    override val foregroundSlot = StreamingModuleNotifications.ForegroundSlot(417)
}

internal class ServiceControllerProbe(val handle: StreamingModule.Controller.ManagerHandle) : StreamingModule.Controller {
    override val instanceId = handle.instanceId
    var started = false

    @Volatile
    var cleanupWorker: Job? = null
        private set
    val shutdownRequested = CompletableDeferred<Unit>()
    val cleanup = CompletableDeferred<Boolean>()
    val destructionHookEntered = CompletableDeferred<Unit>()
    val stopRequests = mutableListOf<Pair<StreamingModule.CaptureAttemptId, Boolean>>()
    var onShutdown: () -> Unit = {}
    var onDestroyed: () -> Unit = {}

    override fun startModule() {
        started = true
        handle.reportStatus(StreamingModule.Status(isStreaming = false, hasConsumer = false, captureAttempt = null, error = null), SystemClock.uptimeMillis())
    }

    override fun requestStreamStop(attempt: StreamingModule.CaptureAttemptId, fromNotification: Boolean) {
        stopRequests.add(attempt to fromNotification)
    }

    override fun requestModuleShutdown() {
        shutdownRequested.complete(Unit)
        onShutdown()
    }

    override suspend fun awaitCleanup(): Boolean {
        cleanupWorker = currentCoroutineContext().job
        return cleanup.await()
    }

    override fun onServiceDestroyed() {
        destructionHookEntered.complete(Unit)
        onDestroyed()
    }

    @Composable
    override fun Content(layout: @Composable (StreamingModule.Ui) -> Unit) = Unit
}

internal class ServiceNotifications : StreamingModuleNotifications {
    val buildAttempts = mutableListOf<StreamingModuleNotifications.ForegroundAction>()
    val actionsByTitle = mutableMapOf<String, StreamingModuleNotifications.ForegroundAction>()
    val builtTitles: Set<String> get() = actionsByTitle.keys
    val channelChecks = mutableListOf<StreamingModuleNotifications.Channel>()
    var enabled = true
    var buildFailure: RuntimeException? = null
    var availabilityFailure: RuntimeException? = null
    var onNextForegroundBuild: (() -> Unit)? = null
    var onNextStreamingChannelCheck: (() -> Unit)? = null

    override fun buildForeground(action: StreamingModuleNotifications.ForegroundAction): Notification {
        buildAttempts.add(action)
        val callback = onNextForegroundBuild
        onNextForegroundBuild = null
        callback?.invoke()
        buildFailure?.let { throw it }
        val title = "Service ${builtTitles.size}"
        return NotificationCompat.Builder(RuntimeEnvironment.getApplication(), "service-test")
            .setSmallIcon(1).setContentTitle(title).build().also { actionsByTitle[title] = action }
    }

    override fun updateError(notificationId: Int, content: StreamingModuleNotifications.ErrorContent?) = Unit

    override fun areNotificationsEnabled(channel: StreamingModuleNotifications.Channel): Boolean {
        channelChecks.add(channel)
        availabilityFailure?.let { throw it }
        if (channel == StreamingModuleNotifications.Channel.Streaming) {
            val callback = onNextStreamingChannelCheck
            onNextStreamingChannelCheck = null
            callback?.invoke()
        }
        return enabled
    }

    override fun channelSettingsIntent(channel: StreamingModuleNotifications.Channel): Intent? = null
}

internal fun assertCause(expected: Throwable, actual: Throwable?) {
    assertNotNull(actual)
    assertTrue(generateSequence(actual) { it.cause }.any { it === expected })
}
