package io.screenstream.core.module

import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.core.app.NotificationCompat
import io.screenstream.core.StreamingModuleManager
import io.screenstream.core.manager.StreamingModuleManagerImpl
import io.screenstream.core.settings.StreamingSettingsStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.context.loadKoinModules
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAppOpsManager
import org.robolectric.shadows.ShadowNotificationManager
import org.robolectric.shadows.ShadowService
import java.io.File
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Real manager delivery and Android lifecycle; the controller's cleanup result is a supplied input. */
internal class ServiceTestHost(private val directory: File) : AutoCloseable {
    val scheduler = TestCoroutineScheduler()
    val notifications = ServiceNotifications()
    lateinit var manager: StreamingModuleManagerImpl
        private set
    private lateinit var lifecycle: ServiceController<CoreServiceHost>
    private var previousFactory: ((StreamingModule.Controller.ManagerHandle) -> StreamingModule.Controller)? = null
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
        manager = StreamingModuleManagerImpl(
            listOf(ServiceDescriptor), context, StreamingSettingsStore(context), notifications, StandardTestDispatcher(scheduler),
        )
        loadKoinModules(module {
            single { manager }
            single<StreamingModuleManager> { manager }
            single<StreamingModuleNotifications> { notifications }
        })
        previousFactory = CoreServiceHost.factory
        CoreServiceHost.factory = { handle -> ServiceControllerProbe(handle).also { createdController = it } }
        runBlocking { withTimeout(5.seconds) { manager.selectModule(ServiceDescriptor.id) } }
        scheduler.runCurrent()
        lifecycle = Robolectric.buildService(CoreServiceHost::class.java, starts.removeFirst())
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
    fun drainRefresh() = shadowOf(Looper.getMainLooper()).idle()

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

        try {
            cleanUp { createdController?.onDestroyed = {} }
            if (::lifecycle.isInitialized) {
                cleanUp { platform.stopFailure = null }
                cleanUp { appOps.unwatchFailure = null }
            }
            cleanUp { createdController?.cleanup?.complete(true) }
            if (::manager.isInitialized) cleanUp { manager.exit() }
            if (::lifecycle.isInitialized) cleanUp { destroy() }
            if (::manager.isInitialized) cleanUp { awaitClosed() }
        } finally {
            previousFactory?.let { CoreServiceHost.factory = it }
        }
        failure?.let { throw it }
    }

    private fun awaitClosed() {
        // Keep both deadline clocks fixed so Closed follows the cleanup report from Dispatchers.Default.
        val closed = runBlocking {
            withTimeoutOrNull(5.seconds) {
                scheduler.runCurrent()
                while (manager.state.value != StreamingModuleManager.State.Closed) {
                    delay(1.milliseconds)
                    scheduler.runCurrent()
                }
            }
        }
        checkNotNull(closed) { "Timed out waiting for Service host manager to close, state=${manager.state.value}" }
    }
}

internal class CoreServiceHost : StreamingModuleService() {
    override fun createController(managerHandle: StreamingModule.Controller.ManagerHandle): StreamingModule.Controller = factory(managerHandle)

    companion object {
        var factory: (StreamingModule.Controller.ManagerHandle) -> StreamingModule.Controller = { error("No factory") }
    }
}

internal object ServiceDescriptor : StreamingModule {
    override val id = StreamingModule.Id("service-test")
    override val priority = 1
    override val description = StreamingModule.Description(1, 2, 3, 4, 5, 6, 7)
    override val serviceClass: Class<out StreamingModuleService> = CoreServiceHost::class.java
    override val foregroundSlot = object : StreamingModuleNotifications.ForegroundSlot {
        override val id = 417
    }
}

internal class ServiceControllerProbe(val handle: StreamingModule.Controller.ManagerHandle) : StreamingModule.Controller {
    override val instanceId = handle.instanceId
    var started = false
    val shutdown = CompletableDeferred<Unit>()
    val cleanup = CompletableDeferred<Boolean>()
    val destroyed = CompletableDeferred<Unit>()
    val stopRequests = mutableListOf<Pair<StreamingModule.CaptureAttemptId, Boolean>>()
    var onShutdown: () -> Unit = {}
    var onDestroyed: () -> Unit = {}
    override fun startModule() {
        started = true
        handle.reportRunning(StreamingModule.Status(isStreaming = false, hasConsumer = false, captureAttempt = null, error = null), SystemClock.uptimeMillis())
    }

    override fun requestStreamStart() = Unit
    override fun requestStreamStop(attempt: StreamingModule.CaptureAttemptId, fromNotification: Boolean) {
        stopRequests.add(attempt to fromNotification)
    }

    override fun requestModuleShutdown() {
        shutdown.complete(Unit)
        onShutdown()
    }

    override suspend fun awaitCleanup(): Boolean = cleanup.await()
    override fun onServiceDestroyed() {
        destroyed.complete(Unit)
        onDestroyed()
    }

    @Composable
    override fun Content(layout: @Composable (StreamingModule.Ui) -> Unit) = Unit
}

internal class ServiceNotifications : StreamingModuleNotifications {
    val actions = mutableListOf<StreamingModuleNotifications.ForegroundAction>()
    val builtTitles = mutableListOf<String>()
    val channelChecks = mutableListOf<StreamingModuleNotifications.Channel>()
    var enabled = true
    var buildFailure: RuntimeException? = null
    var availabilityFailure: RuntimeException? = null
    var onNextForegroundBuild: (() -> Unit)? = null
    var onNextStreamingChannelCheck: (() -> Unit)? = null
    override fun buildForeground(action: StreamingModuleNotifications.ForegroundAction): Notification {
        actions.add(action)
        val callback = onNextForegroundBuild
        onNextForegroundBuild = null
        callback?.invoke()
        buildFailure?.let { throw it }
        val title = "Service ${builtTitles.size}"
        return NotificationCompat.Builder(RuntimeEnvironment.getApplication(), "service-test")
            .setSmallIcon(1).setContentTitle(title).build().also { builtTitles.add(title) }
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

/** Records framework calls; failures and callback delivery are supplied inputs, not Android enforcement. */
@Implements(Service::class)
internal class ServicePlatformShadow : ShadowService() {
    data class Promotion(val id: Int, val notification: Notification, val types: Int?)

    val promotions = mutableListOf<Promotion>()
    val events = mutableListOf<String>()
    var stopFailure: RuntimeException? = null
    var ignoreTypedForegroundPromotion = false

    @Implementation
    override fun startForeground(id: Int, notification: Notification) {
        if (Build.VERSION.SDK_INT < 29) promotions.add(Promotion(id, notification, null))
        super.startForeground(id, notification)
    }

    @Implementation(minSdk = 29)
    override fun startForeground(id: Int, notification: Notification, foregroundServiceType: Int) {
        promotions.add(Promotion(id, notification, foregroundServiceType))
        if (!ignoreTypedForegroundPromotion) super.startForeground(id, notification, foregroundServiceType)
    }

    @Implementation
    override fun stopSelf() {
        events.add("stop")
        stopFailure?.let { throw it }
        super.stopSelf()
    }
}

@Implements(NotificationManager::class)
internal class ServiceNotificationShadow : ShadowNotificationManager() {
    data class Post(val id: Int, val title: String?)

    val posts = mutableListOf<Post>()
    var postFailure: RuntimeException? = null

    @Implementation
    override fun notify(id: Int, notification: Notification) {
        posts.add(Post(id, notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()))
        postFailure?.let { throw it }
        super.notify(id, notification)
    }
}

@Implements(AppOpsManager::class)
internal class ServiceAppOpsShadow : ShadowAppOpsManager() {
    data class Watch(val op: String, val packageName: String?, val listener: AppOpsManager.OnOpChangedListener)

    val watches = mutableListOf<Watch>()
    val removals = mutableListOf<AppOpsManager.OnOpChangedListener>()
    var unwatchFailure: RuntimeException? = null

    @Implementation
    fun startWatchingMode(op: String, packageName: String?, callback: AppOpsManager.OnOpChangedListener) {
        watches.add(Watch(op, packageName, callback))
        watchFailure?.let { throw it }
    }

    @Implementation
    override fun stopWatchingMode(callback: AppOpsManager.OnOpChangedListener) {
        removals.add(callback)
        unwatchFailure?.let { throw it }
        super.stopWatchingMode(callback)
    }

    fun emit(changedPackage: String?) {
        val watch = watches.single()
        watch.listener.onOpChanged(watch.op, changedPackage)
    }

    companion object {
        var watchFailure: Throwable? = null
    }
}
