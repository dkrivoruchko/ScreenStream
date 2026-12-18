package io.screenstream.mjpeg

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import io.screenstream.core.StreamingKoinModule
import io.screenstream.core.StreamingModuleManager
import io.screenstream.core.capture.ConsentRequestObserver
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModuleNotifications
import io.screenstream.mjpeg.http.HttpDelivery
import io.screenstream.mjpeg.networkaddress.NetworkAddressMonitor
import io.screenstream.mjpeg.settings.IsolatedSettingsContext
import io.screenstream.mjpeg.settings.MjpegSettings
import io.screenstream.mjpeg.settings.seedSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.koin.dsl.module
import org.koin.plugin.module.dsl.modules
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
internal class MjpegStreamingModuleServiceTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun capturePromotionFailureShutsDownTheHostedInstance() = withRunningService { attempt ->
        val failure = SecurityException("Capture foreground promotion denied")
        shadowOf(service).setThrowInStartForeground(failure)
        val thrown = assertFailsWith<SecurityException> {
            service.enterCaptureForeground(attempt, requiresMicrophoneType = false)
        }
        assertTrue(generateSequence<Throwable>(thrown) { it.cause }.any { it === failure })
        awaitFailureAndResourceShutdown()
        verifyExpectedServiceStop()
    }

    @Test
    fun waitingForegroundFailureShutsDownTheHostedInstance() = withRunningService { attempt ->
        assertTrue(service.enterCaptureForeground(attempt, requiresMicrophoneType = false))
        val failure = SecurityException("Waiting foreground restoration denied")
        shadowOf(service).setThrowInStartForeground(failure)
        val thrown = assertFailsWith<SecurityException> { service.leaveCaptureForeground(attempt) }
        assertTrue(generateSequence<Throwable>(thrown) { it.cause }.any { it === failure })
        awaitFailureAndResourceShutdown()
        verifyExpectedServiceStop()
    }

    @Test
    fun destructionBeforeStopFailsCleanup() = withRunningService { attempt ->
        assertTrue(service.enterCaptureForeground(attempt, requiresMicrophoneType = false))
        assertFalse(shadowOf(service).isStoppedBySelf)
        destroy()
        awaitFailureAndResourceShutdown()
        assertFalse(withTimeout(5.seconds) { controller.awaitCleanup() })
    }

    private fun withRunningService(test: suspend MjpegServiceTestHost.(StreamingModule.CaptureAttemptId) -> Unit) = runBlocking {
        val context = IsolatedSettingsContext(RuntimeEnvironment.getApplication(), temporaryFolder.newFolder())
        val host = MjpegServiceTestHost(MjpegSettings(context))
        val failures = MjpegTestFailures()
        failures.attempt {
            withTimeout(5.seconds) {
                host.manager.state.first { it is StreamingModuleManager.State.Running && it.instanceId == host.controller.instanceId }
                host.monitor.started.first { it }
                host.http.initialConfiguration.await()
            }
            assertEquals(400, shadowOf(host.service).lastForegroundNotificationId)
            host.test(StreamingModule.CaptureAttemptId(host.controller.instanceId))
        }
        failures.attempt { host.close() }
        failures.rethrow()
    }

    private suspend fun MjpegServiceTestHost.awaitFailureAndResourceShutdown() {
        withTimeout(5.seconds) {
            manager.state.first { it is StreamingModuleManager.State.Failed && it.instanceId == controller.instanceId }
            http.stopSettled.await()
            monitor.closeSettled.await()
        }
        assertFalse(managerHandle.isAdmitted())
        assertTrue(http.closed)
        assertEquals(NetworkAddressMonitor.State.Closed, monitor.state.value)
    }

    private suspend fun MjpegServiceTestHost.verifyExpectedServiceStop() {
        awaitStopRequested()
        destroy()
        // These direct foreground calls did not create a capture session with its own cleanup result.
        assertTrue(withTimeout(5.seconds) { controller.awaitCleanup() })
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class MjpegServiceTestHost private constructor(
    val settings: MjpegSettings,
    val http: ControlledHttpDelivery,
    val monitor: ControlledAddressMonitor,
    val access: ControlledCaptureAccess,
    val delivery: HttpDelivery,
    private val controllerAdmission: (() -> Boolean)?,
) {
    val notifications = RecordingModuleNotifications()
    val service: MjpegStreamingModuleService get() = serviceController.get()
    lateinit var controller: MjpegStreamingModuleController
        private set
    lateinit var manager: StreamingModuleManager
        private set
    lateinit var managerHandle: StreamingModule.Controller.ManagerHandle
        private set
    lateinit var managerObservation: ManagerObservation
        private set

    private val coreFiles = TemporaryFolder()
    private lateinit var graph: MjpegTestKoin
    private lateinit var serviceController: ServiceController<MjpegStreamingModuleService>
    private var originalTargetSdk: Int? = null
    private var ownsMain = false
    private var destroyed = false

    companion object {
        /** By default use the calling runBlocking event loop. Pass null when a Compose rule owns Main. */
        suspend operator fun invoke(
            settings: MjpegSettings,
            http: ControlledHttpDelivery = ControlledHttpDelivery(),
            monitor: ControlledAddressMonitor = ControlledAddressMonitor(),
            access: ControlledCaptureAccess = ControlledCaptureAccess(),
            targetSdk: Int? = null,
            engineFactory: MjpegEngineFactory = DefaultMjpegEngineFactory,
            delivery: HttpDelivery = http,
            mainDispatcher: CoroutineDispatcher? = Dispatchers.Main,
            controllerAdmission: (() -> Boolean)? = null,
        ): MjpegServiceTestHost {
            val host = MjpegServiceTestHost(settings, http, monitor, access, delivery, controllerAdmission)
            try {
                if (mainDispatcher != null) {
                    val dispatcher = if (mainDispatcher === Dispatchers.Main) {
                        currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher
                    } else mainDispatcher
                    Dispatchers.setMain(dispatcher)
                    host.ownsMain = true
                }
                withTimeout(10.seconds) { host.open(targetSdk, engineFactory) }
                return host
            } catch (failure: Throwable) {
                host.release(failure)
                throw failure
            }
        }
    }

    private suspend fun open(targetSdk: Int?, engineFactory: MjpegEngineFactory) {
        coreFiles.create()
        val descriptor = MjpegStreamingModule()
        val base = IsolatedSettingsContext(RuntimeEnvironment.getApplication(), coreFiles.root)
        // Avoid a process-owned asynchronous write outliving this isolated settings directory.
        seedSettings(base, Json.encodeToString(mapOf("selectedModuleId" to descriptor.id)), name = "streaming_settings")
        val launched = CompletableDeferred<Intent>()
        val context = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun startService(service: Intent): ComponentName {
                launched.complete(service)
                return checkNotNull(service.component)
            }
        }
        graph = MjpegTestKoin {
            modules(StreamingKoinModule::class)
            modules(module {
                single<Context> { context }
                single<StreamingModule> { descriptor }
                single<StreamingModuleNotifications> { notifications }
                single<ConsentRequestObserver> { SilentConsentObserver }
                factory { parameters ->
                    managerHandle = parameters.get<StreamingModule.Controller.ManagerHandle>()
                    val originalService = parameters.get<MjpegStreamingModuleService>()
                    check(originalService === service)
                    MjpegStreamingModuleController(
                        managerHandle = controllerAdmission?.let { admitted ->
                            object : StreamingModule.Controller.ManagerHandle by managerHandle {
                                override fun isAdmitted(): Boolean = admitted() && managerHandle.isAdmitted()
                            }
                        } ?: managerHandle,
                        service = originalService,
                        settings = lazyOf(settings),
                        addressMonitor = monitor,
                        captureAccess = access,
                        http = delivery,
                        analyticsFactory = DiscardingSessionAnalyticsFactory,
                        engineFactory = engineFactory,
                    ).also { controller = it }
                }
            })
        }
        manager = graph.koin.get()
        withContext(Dispatchers.Main.immediate) {
            manager.openInitialModule()
            val intent = launched.await()
            check(intent.component == ComponentName(context, descriptor.serviceClass))
            serviceController = Robolectric.buildService(MjpegStreamingModuleService::class.java, intent)
            serviceController.create()
            if (targetSdk != null) {
                originalTargetSdk = service.applicationInfo.targetSdkVersion
                service.applicationInfo.targetSdkVersion = targetSdk
            }
            serviceController.startCommand(0, 1)
            check(::controller.isInitialized) { "No controller installed, manager state is ${manager.state.value}" }
            check(controller.instanceId.moduleId == descriptor.id)
            // Early failures can go straight to Failed. Each caller awaits its own startup milestone.
            managerObservation = ManagerObservation(managerHandle, manager)
        }
    }

    internal class ManagerObservation(
        handle: StreamingModule.Controller.ManagerHandle,
        manager: StreamingModuleManager,
    ) {
        private val instanceId = handle.instanceId
        private val latestStatus = MutableStateFlow<StreamingModule.Status?>(null)
        val status: StateFlow<StreamingModule.Status?> = latestStatus
        private val failure = CompletableDeferred<Unit>()
        val failed: Deferred<Unit> = failure
        private val observation = CoroutineScope(Dispatchers.Main.immediate).launch {
            manager.state.collect { state ->
                if (state.instanceId != instanceId) return@collect
                when (state) {
                    is StreamingModuleManager.State.Running -> latestStatus.value = state.status
                    is StreamingModuleManager.State.Unresponsive -> latestStatus.value = state.lastStatus
                    is StreamingModuleManager.State.Failed -> failure.complete(Unit)
                    else -> Unit
                }
            }
        }

        suspend fun stop() = observation.cancelAndJoin()
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        serviceController.destroy()
    }

    suspend fun awaitStopRequested() {
        if (!destroyed) awaitServiceStop(service)
    }

    suspend fun close(): Boolean = release(null)

    private suspend fun release(failure: Throwable?): Boolean = withContext(NonCancellable) {
        val failures = MjpegTestFailures(failure)
        var confirmed = false
        if (::manager.isInitialized) failures.attempt { withContext(Dispatchers.Main.immediate) { manager.exit() } }
        if (::controller.isInitialized) failures.attempt { controller.requestModuleShutdown() }
        http.allowStopToReturn.complete(Unit)
        monitor.allowCloseToReturn.complete(Unit)
        if (::controller.isInitialized) failures.attempt { awaitStopRequested() }
        if (::serviceController.isInitialized) failures.attempt { withContext(Dispatchers.Main.immediate) { destroy() } }
        if (::controller.isInitialized) failures.attempt {
            confirmed = withTimeout(10.seconds) { controller.awaitCleanup() }
        }
        if (::manager.isInitialized) failures.attempt {
            withTimeout(10.seconds) { manager.state.first { it == StreamingModuleManager.State.Closed } }
        }
        if (::managerObservation.isInitialized) failures.attempt { managerObservation.stop() }
        originalTargetSdk?.let { sdk -> failures.attempt { service.applicationInfo.targetSdkVersion = sdk } }
        if (::graph.isInitialized) failures.attempt { graph.close() }
        failures.attempt { coreFiles.delete() }
        if (ownsMain) failures.attempt { Dispatchers.resetMain() }
        failures.rethrow()
        confirmed
    }

    private object SilentConsentObserver : ConsentRequestObserver {
        override fun savedConsentTaken(attempt: StreamingModule.CaptureAttemptId) = Unit
        override fun systemConsentSubmitted(attempt: StreamingModule.CaptureAttemptId, educationAccepted: Boolean) = Unit
    }
}

internal suspend fun awaitServiceStop(service: MjpegStreamingModuleService) {
    // ShadowService's stopSelf flag is confined to the dispatcher that runs stopAndAwaitDestruction.
    withTimeout(10.seconds) {
        withContext(Dispatchers.Main) {
            while (!shadowOf(service).isStoppedBySelf) yield()
        }
    }
}
