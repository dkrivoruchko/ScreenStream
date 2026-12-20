package io.screenstream.mjpeg

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.AssetManager
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.NotificationCompat
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.jpeg.JpegBackendMode
import io.screenstream.core.capture.ScreenCaptureAccess
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModule.CaptureAttemptId
import io.screenstream.core.module.StreamingModuleNotifications
import io.screenstream.core.module.StreamingModuleNotifications.ForegroundAction
import io.screenstream.mjpeg.http.HttpDelivery
import io.screenstream.mjpeg.http.KtorHttpDelivery
import io.screenstream.mjpeg.http.awaitHttpInfo
import io.screenstream.mjpeg.http.httpTestAddress
import io.screenstream.mjpeg.http.httpTestContext
import io.screenstream.mjpeg.http.requestHttpJpeg
import io.screenstream.mjpeg.http.stopHttpTestDelivery
import io.screenstream.mjpeg.networkaddress.AddressCategory
import io.screenstream.mjpeg.networkaddress.AddressFamily
import io.screenstream.mjpeg.networkaddress.InterfaceType
import io.screenstream.mjpeg.networkaddress.NetworkAddress
import io.screenstream.mjpeg.networkaddress.NetworkAddressFilter
import io.screenstream.mjpeg.networkaddress.NetworkAddressInventory
import io.screenstream.mjpeg.networkaddress.NetworkAddressMonitor
import io.screenstream.mjpeg.settings.AccessSettings
import io.screenstream.mjpeg.settings.IsolatedSettingsContext
import io.screenstream.mjpeg.settings.MjpegSettings
import io.screenstream.mjpeg.settings.NetworkSettings
import io.screenstream.mjpeg.settings.SecretValue
import io.screenstream.mjpeg.settings.StreamBehaviorSettings
import io.screenstream.mjpeg.settings.WebPageSettings
import io.screenstream.mjpeg.settings.readSavedSettingsJson
import io.screenstream.mjpeg.settings.seedSettings
import io.screenstream.mjpeg.ui.MjpegTestTheme
import io.screenstream.mjpeg.ui.UiController
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowArscAssetManager14
import org.robolectric.shadows.ShadowContextImpl
import org.robolectric.shadows.ShadowPowerManager
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.shadows.ShadowToast
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid
import io.screenstream.mjpeg.MjpegCaptureSession.State.Status as CaptureStatus

internal class RecordingManagerHandle : StreamingModule.Controller.ManagerHandle {
    data class Report(val status: StreamingModule.Status, val heartbeatAtUptimeMillis: Long)

    private val module = MjpegStreamingModule()
    override val instanceId = StreamingModule.InstanceId(module.id)
    override val foregroundSlot = module.foregroundSlot
    val reports = CopyOnWriteArrayList<Report>()
    val failed = CompletableDeferred<Unit>()

    @Volatile
    private var admitted = true

    override fun isAdmitted(): Boolean = admitted

    fun revokeAdmission() {
        admitted = false
    }

    override fun reportStatus(status: StreamingModule.Status, heartbeatAtUptimeMillis: Long) {
        reports += Report(status, heartbeatAtUptimeMillis)
    }

    override fun reportTerminalFailure(messageResource: Int?) {
        revokeAdmission()
        failed.complete(Unit)
    }
}

internal class ControlledAddressMonitor(holdClose: Boolean = false) : NetworkAddressMonitor {
    override val state = MutableStateFlow<NetworkAddressMonitor.State>(NetworkAddressMonitor.State.NotStarted)
    val started = MutableStateFlow(false)
    val startCount = AtomicInteger()
    val closeEntered = CompletableDeferred<Unit>()
    val closeSettled = CompletableDeferred<Unit>()
    val allowCloseToReturn = CompletableDeferred<Unit>().also { if (!holdClose) it.complete(Unit) }

    @Volatile
    var closeFailure: Throwable? = null

    fun failDiscovery() {
        closeFailure = IllegalStateException("Discovery failed")
        state.value = NetworkAddressMonitor.State.Failed
    }

    override fun start() {
        if (closeEntered.isCompleted) return
        startCount.incrementAndGet()
        started.value = true
    }

    override suspend fun close() {
        closeEntered.complete(Unit)
        try {
            allowCloseToReturn.await()
            closeFailure?.let {
                state.value = NetworkAddressMonitor.State.Failed
                throw it
            }
            check(state.value != NetworkAddressMonitor.State.Failed)
            state.value = NetworkAddressMonitor.State.Closed
        } finally {
            closeSettled.complete(Unit)
        }
    }
}

internal class ControlledCaptureAccess(private val onFinish: () -> Unit = {}) : ScreenCaptureAccess {
    val consentRequests = MutableStateFlow<List<CaptureAttemptId>>(emptyList())
    val projectionCreationFinishes = CopyOnWriteArrayList<CaptureAttemptId>()
    val savedGrants = CopyOnWriteArrayList<ScreenCaptureAccess.Grant>()
    private var nextGrant = CompletableDeferred<ScreenCaptureAccess.Grant?>()

    @Volatile
    var finishProjectionFailure: Throwable? = null

    @Synchronized
    fun grantNextConsent(): ScreenCaptureAccess.Grant {
        val grant = object : ScreenCaptureAccess.Grant {}
        check(nextGrant.complete(grant))
        return grant
    }

    override suspend fun requestConsent(
        attempt: CaptureAttemptId,
        attemptJob: Job,
        prepareForeground: () -> Boolean,
    ): ScreenCaptureAccess.ConsentResult {
        val pending = synchronized(this) {
            val response = nextGrant
            nextGrant = CompletableDeferred()
            consentRequests.value += attempt
            response
        }
        val grant = pending.await() ?: return ScreenCaptureAccess.ConsentResult.NotGranted(ScreenCaptureAccess.NoGrantReason.Declined)
        return if (withContext(Dispatchers.Main.immediate) { prepareForeground() }) ScreenCaptureAccess.ConsentResult.Granted(grant)
        else ScreenCaptureAccess.ConsentResult.NotGranted(ScreenCaptureAccess.NoGrantReason.ForegroundRejected)
    }

    override fun createProjection(grant: ScreenCaptureAccess.Grant, retryAfterRecentForegroundPreparation: Boolean): MediaProjection {
        check(!retryAfterRecentForegroundPreparation)
        return Shadow.newInstanceOf(MediaProjection::class.java)
    }

    override fun finishProjectionCreation(attempt: CaptureAttemptId) {
        projectionCreationFinishes += attempt
        onFinish()
        finishProjectionFailure?.let { throw it }
    }

    override fun saveConsentForReuse(grant: ScreenCaptureAccess.Grant) {
        savedGrants += grant
    }
}

internal class ControlledHttpDelivery(
    holdStop: Boolean = false,
    private val onStart: suspend () -> Unit = {},
    private val onJpeg: (Int, (ByteArray) -> Unit) -> Unit = { _, _ -> error("Unexpected JPEG") },
) : HttpDelivery {
    data class Configuration(val access: AccessSettings, val postStop: StreamBehaviorSettings.PostStopImage, val web: WebPageSettings)
    data class Plan(val addresses: List<NetworkAddress>, val port: Int)
    data class Capture(val id: CaptureAttemptId, val status: CaptureStatus)

    override val info = MutableStateFlow(HttpDelivery.Info())
    override val appliedToken: SecretValue? = null
    val initialConfiguration = CompletableDeferred<Configuration>()
    val configuration = MutableStateFlow<Configuration?>(null)
    val startCount = AtomicInteger()
    val configurationUpdates = AtomicInteger()
    val plans = MutableStateFlow<List<Plan>>(emptyList())
    val retryRequests = CopyOnWriteArrayList<Uuid>()
    val currentPlan: Plan get() = plans.value.last()
    val registrations = CopyOnWriteArrayList<CaptureAttemptId>()
    val acceptedAttempts = CopyOnWriteArrayList<CaptureAttemptId>()
    val capture = MutableStateFlow<Capture?>(null)
    val stopEntered = CompletableDeferred<Unit>()
    val stopSettled = CompletableDeferred<Unit>()
    val allowStopToReturn = CompletableDeferred<Unit>().also { if (!holdStop) it.complete(Unit) }

    @Volatile
    var closed = false
        private set

    @Volatile
    var acceptConfiguration = true

    @Volatile
    var onRegister: (CaptureAttemptId) -> Unit = {}

    @Volatile
    var onPlan: suspend () -> Unit = {}

    @Volatile
    var onConfiguration: () -> Unit = {}

    @Volatile
    var requestStopFailure: Throwable? = null

    @Volatile
    var stopFailure: Throwable? = null

    override suspend fun start(
        accessSettings: AccessSettings,
        postStopImage: StreamBehaviorSettings.PostStopImage,
        webSettings: WebPageSettings,
        logoBytes: ByteArray,
    ): Boolean {
        startCount.incrementAndGet()
        onStart()
        if (closed || configuration.value != null || !acceptConfiguration) return false
        val initial = Configuration(accessSettings, postStopImage, webSettings)
        configuration.value = initial
        initialConfiguration.complete(initial)
        return true
    }

    override suspend fun configureServers(addresses: List<NetworkAddress>, port: Int) {
        onPlan()
        if (!closed) plans.value += Plan(addresses.toList(), port)
    }

    override fun updateConfiguration(
        accessSettings: AccessSettings,
        postStopImage: StreamBehaviorSettings.PostStopImage,
        webSettings: WebPageSettings,
    ): Boolean {
        configurationUpdates.incrementAndGet()
        onConfiguration()
        if (closed || configuration.value == null || !acceptConfiguration) return false
        configuration.value = Configuration(accessSettings, postStopImage, webSettings)
        return true
    }

    override fun registerCapture(id: CaptureAttemptId, initialCaptureGeneration: Any): Boolean {
        registrations += id
        onRegister(id)
        if (closed || configuration.value == null) return false
        acceptedAttempts += id
        return true
    }

    override fun updateCaptureStatus(id: CaptureAttemptId, state: CaptureStatus, captureGeneration: Any?) {
        capture.value = Capture(id, state)
    }

    override fun offerJpeg(expectedCaptureGeneration: Any, byteCount: Int, copyTo: (ByteArray) -> Unit) = onJpeg(byteCount, copyTo)

    override fun retryServer(id: Uuid) {
        retryRequests += id
    }

    override fun requestStop() {
        if (closed) return
        closed = true
        requestStopFailure?.let { throw it }
    }

    override suspend fun stop() {
        requestStop()
        stopEntered.complete(Unit)
        try {
            allowStopToReturn.await()
            stopFailure?.let { throw it }
        } finally {
            stopSettled.complete(Unit)
        }
    }
}

internal class RecordingModuleNotifications : StreamingModuleNotifications {
    val actions = CopyOnWriteArrayList<ForegroundAction>()

    override fun buildForeground(action: ForegroundAction): Notification {
        actions += action
        val application = RuntimeEnvironment.getApplication()
        val channel = StreamingModuleNotifications.Channel.Streaming
        if (Build.VERSION.SDK_INT >= 26) {
            checkNotNull(application.getSystemService(NotificationManager::class.java))
                .createNotificationChannel(NotificationChannel(channel.id, "Capture", channel.defaultImportance))
        }
        return NotificationCompat.Builder(application, channel.id)
            .setSmallIcon(R.drawable.mjpeg_method_24px)
            .setContentTitle("Capture")
            .build()
    }

    override fun updateError(notificationId: Int, content: StreamingModuleNotifications.ErrorContent?) = Unit
    override fun areNotificationsEnabled(channel: StreamingModuleNotifications.Channel): Boolean = true
    override fun channelSettingsIntent(channel: StreamingModuleNotifications.Channel): Intent? = null
}

private val wifi = address()
private val vpn = address(2, InterfaceType.Vpn)
private val allIpv4 = NetworkAddressFilter(setOf(AddressFamily.Ipv4), InterfaceType.entries.toSet(), AddressCategory.entries.toSet())
private val vpnOnly = NetworkAddressFilter(setOf(AddressFamily.Ipv4), setOf(InterfaceType.Vpn), AddressCategory.entries.toSet())
private val serverFailure = HttpDelivery.ServerState.Failed(HttpDelivery.ServerFailure.AddressUnavailable, attempts = 3)

private fun address(id: Long = 1, type: InterfaceType = InterfaceType.Wifi, ip: String = "192.168.1.${id + 1}") =
    NetworkAddress(id, InetAddress.getByName(ip), "test$id", type)

private fun inventory(vararg addresses: NetworkAddress) =
    NetworkAddressMonitor.State.Observed(NetworkAddressInventory(addresses.groupBy { it.ipKey }))

private fun defaults() = MjpegSettings.Data(web = WebPageSettings(title = "Controller"))

private suspend fun <T> StateFlow<T>.awaitValue(predicate: (T) -> Boolean): T = withTimeout(5.seconds) { first(predicate) }
private suspend fun <T> Deferred<T>.awaitResult(): T = withTimeout(10.seconds) { await() }

private suspend fun MjpegServiceTestHost.awaitStatus(predicate: (StreamingModule.Status) -> Boolean): StreamingModule.Status =
    checkNotNull(managerObservation.status.awaitValue { it != null && predicate(it) })

private suspend fun MjpegServiceTestHost.awaitIdle() {
    controller.state.awaitValue { it.action is UiController.Action.Start && it.editPolicy == MjpegSettings.EditPolicy.All }
    awaitStatus { it.captureAttempt == null }
}

private suspend fun MjpegServiceTestHost.stopAndAwaitIdle(attempt: CaptureAttemptId) {
    controller.requestStreamStop(attempt)
    awaitIdle()
}

private fun ControlledHttpDelivery.publishServer(
    address: NetworkAddress = wifi,
    port: Int = 8080,
    state: HttpDelivery.ServerState = HttpDelivery.ServerState.Listening,
): Uuid {
    val serverId = Uuid.random()
    info.value = info.value.copy(servers = listOf(HttpDelivery.ServerInfo(serverId, address, port, state)))
    return serverId
}

private suspend fun MjpegServiceTestHost.observe(state: NetworkAddressMonitor.State) {
    check(monitor.state.value != state)
    val before = http.plans.value.size
    monitor.state.value = state
    http.plans.awaitValue { it.size > before }
}

private suspend fun MjpegServiceTestHost.awaitListener(address: NetworkAddress = wifi, port: Int = 8080) {
    http.initialConfiguration.awaitResult()
    awaitStatus { it.captureAttempt == null }
    monitor.state.value = inventory(address)
    http.plans.awaitValue { it.lastOrNull() == ControlledHttpDelivery.Plan(listOf(address), port) }
    val id = http.publishServer(address, port)
    controller.state.awaitValue { it.action == UiController.Action.Start(true) && it.addressServers.singleOrNull()?.serverId == id }
}

// The change is submitted after the command. A new HTTP snapshot alone may be read by an earlier turn.
private suspend fun MjpegServiceTestHost.settingsTurn(transform: MjpegSettings.Data.() -> MjpegSettings.Data = { this }) {
    val marker = Uuid.random().toString()
    settings.updateData { transform().let { it.copy(web = it.web.copy(title = marker)) } }
    http.configuration.awaitValue { it?.web?.title == marker }
}

private suspend fun MjpegServiceTestHost.awaitFailure() {
    managerObservation.failed.awaitResult()
    http.stopEntered.awaitResult()
    monitor.closeEntered.awaitResult()
    assertFalse(managerHandle.isAdmitted())
}

private suspend fun MjpegServiceTestHost.assertServiceStopPending() {
    // Let Main process stopSelf while the capture cleanup gate is still held.
    assertNull(withTimeoutOrNull(250.milliseconds) { awaitStopRequested() }, "Service stopped before capture cleanup")
}

// Used only by synchronous callbacks on worker threads. Never block Main on a latch.
private class HeldCall {
    val entered = CompletableDeferred<Unit>()
    private val release = CountDownLatch(1)

    fun hold() {
        entered.complete(Unit)
        check(release.await(15, TimeUnit.SECONDS)) { "Test did not release the operation" }
    }

    fun resume() = release.countDown()
}

private suspend fun MjpegServiceTestHost.duringConfiguration(block: suspend () -> Unit) {
    val update = HeldCall()
    http.onConfiguration = update::hold
    try {
        settings.updateData { copy(web = web.copy(title = Uuid.random().toString())) }
        update.entered.awaitResult()
        block()
    } finally {
        http.onConfiguration = {}
        update.resume()
    }
}

internal abstract class ControllerHostTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    protected open val ownsMain: Boolean = false

    protected suspend fun createSettings(data: MjpegSettings.Data): MjpegSettings {
        val context = IsolatedSettingsContext(RuntimeEnvironment.getApplication(), temporaryFolder.newFolder())
        seedSettings(context, Json.encodeToString(data))
        return MjpegSettings(context)
    }

    protected fun withHost(
        data: MjpegSettings.Data = defaults(),
        settings: MjpegSettings? = null,
        http: ControlledHttpDelivery = ControlledHttpDelivery(),
        monitor: ControlledAddressMonitor = ControlledAddressMonitor(),
        access: ControlledCaptureAccess = ControlledCaptureAccess(),
        engine: ControlledMjpegEngineSession? = null,
        engineFactory: MjpegEngineFactory = MjpegEngineFactory { _, _, _ -> checkNotNull(engine) },
        delivery: HttpDelivery = http,
        targetSdk: Int? = null,
        cleanupExpected: Boolean = true,
        controllerAdmission: (() -> Boolean)? = null,
        block: suspend MjpegServiceTestHost.() -> Unit,
    ): Unit = runBlocking {
        val host = MjpegServiceTestHost(
            settings = settings ?: createSettings(data),
            http = http, monitor = monitor, access = access, engineFactory = engineFactory,
            delivery = delivery, targetSdk = targetSdk,
            controllerAdmission = controllerAdmission,
            mainDispatcher = if (ownsMain) null else coroutineContext[ContinuationInterceptor] as CoroutineDispatcher,
        )
        val failures = MjpegTestFailures()
        failures.attempt { withTimeout(25.seconds) { host.block() } }
        engine?.releaseAllGates()
        failures.attempt { assertEquals(cleanupExpected, host.close(), "Controller cleanup") }
        failures.rethrow()
    }
}

internal abstract class ControllerButtonTest : ControllerHostTest() {
    override val ownsMain: Boolean = true

    // Install once around the entire Compose rule. Nested runBlocking calls share this thread's event loop.
    @get:Rule(order = Int.MIN_VALUE)
    @OptIn(ExperimentalCoroutinesApi::class)
    val mainRule: TestRule = TestRule { base, _ ->
        object : Statement() {
            override fun evaluate() = runBlocking {
                val eventLoop = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
                Dispatchers.setMain(testMain(eventLoop))
                try {
                    base.evaluate()
                } finally {
                    Dispatchers.resetMain()
                }
            }
        }
    }

    protected open fun testMain(eventLoop: CoroutineDispatcher): CoroutineDispatcher = eventLoop

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    protected fun MjpegServiceTestHost.showButton() {
        compose.setContent { MjpegTestTheme { controller.Content { it.CaptureActionButton() } } }
    }

    protected fun clickStart() {
        compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_stream_start_capture)).assertIsEnabled().performClick()
    }

    protected suspend fun MjpegServiceTestHost.startAttempt(
        grant: Boolean = false,
        awaitAdmission: Boolean = true,
    ): CaptureAttemptId {
        controller.state.awaitValue { it.action == UiController.Action.Start(true) }
        val previous = access.consentRequests.value.size
        if (grant) access.grantNextConsent()
        clickStart()
        val attempt = access.consentRequests.awaitValue { it.size > previous }.last()
        if (awaitAdmission) awaitStatus { it.captureAttempt == attempt }
        return attempt
    }

    protected suspend fun MjpegServiceTestHost.startStreaming(): CaptureAttemptId {
        val attempt = startAttempt(grant = true)
        awaitStatus { it.isStreaming && it.captureAttempt == attempt }
        return attempt
    }

    protected suspend fun MjpegServiceTestHost.ready(address: NetworkAddress = wifi) {
        awaitListener(address)
        showButton()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
internal class MjpegStreamingModuleControllerTest : ControllerHostTest() {
    @Test
    fun repeatedStartActivatesHttpAndDiscoveryOnce() = withHost {
        http.initialConfiguration.awaitResult()
        controller.startModule()
        controller.startModule()
        settingsTurn()
        assertEquals(1, http.startCount.get())
        assertEquals(1, monitor.startCount.get())
        assertTrue(http.registrations.isEmpty())
    }

    @Test
    fun shutdownBeforeStartSkipsActivation() = directController { controller, _, http, monitor ->
        controller.requestModuleShutdown()
        controller.startModule()
        http.stopEntered.awaitResult()
        assertFalse(monitor.started.value)
        assertEquals(0, http.startCount.get())
    }

    @Test
    fun revokedAdmissionPreventsActivation() = directController { controller, handle, http, monitor ->
        handle.revokeAdmission()
        controller.startModule()
        http.stopEntered.awaitResult()
        assertFalse(monitor.started.value)
        assertEquals(0, http.startCount.get())
    }

    @Test
    fun throwingStopRequestStillStartsCleanupWithoutAWaiter() = directController { controller, _, http, monitor ->
        val failure = IllegalStateException("HTTP stop request failed")
        http.requestStopFailure = failure
        assertSame(failure, assertFailsWith<IllegalStateException> { controller.requestModuleShutdown() })
        // awaitCleanup() would itself start the lazy cleanup.
        http.stopSettled.awaitResult()
        monitor.closeSettled.awaitResult()
    }

    @Test
    fun idleHeartbeatUsesUptimeAndStopsWhenAdmissionCloses() = directController(expectedReports = 3) { controller, handle, http, monitor ->
        controller.startModule()
        http.initialConfiguration.awaitResult()
        val initial = handle.reports.single()
        ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(5))
        monitor.state.value = inventory(wifi)
        http.plans.awaitValue { it.lastOrNull()?.addresses == listOf(wifi) }
        val id = http.publishServer()
        controller.state.awaitValue { it.addressServers.singleOrNull()?.serverId == id }
        assertEquals(listOf(initial), handle.reports)

        // Leave the queue quiet across two deadlines, even if a startup refresh is still in flight.
        repeat(2) { index ->
            ShadowSystemClock.advanceBy(Duration.ofMillis(1000))
            withTimeout(5.seconds) { while (handle.reports.size < index + 2) delay(10) }
            assertEquals(index + 2, handle.reports.size)
            assertEquals(initial.copy(heartbeatAtUptimeMillis = initial.heartbeatAtUptimeMillis + (index + 1) * 1000L), handle.reports.last())
        }
        handle.revokeAdmission()
        http.stopEntered.awaitResult()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun directController(
        expectedReports: Int = 0,
        block: suspend (MjpegStreamingModuleController, RecordingManagerHandle, ControlledHttpDelivery, ControlledAddressMonitor) -> Unit,
    ) = runBlocking {
        Dispatchers.setMain(coroutineContext[ContinuationInterceptor] as CoroutineDispatcher)
        try {
            withMjpegTestKoin {
                val handle = RecordingManagerHandle()
                val http = ControlledHttpDelivery()
                val monitor = ControlledAddressMonitor()
                val failures = MjpegTestFailures()
                val service = Robolectric.buildService(MjpegStreamingModuleService::class.java).create()
                var controller: MjpegStreamingModuleController? = null
                failures.attempt {
                    val created = MjpegStreamingModuleController(
                        handle, service.get(), lazyOf(createSettings(defaults())), monitor, ControlledCaptureAccess(), http,
                        DiscardingSessionAnalyticsFactory,
                    )
                    controller = created
                    block(created, handle, http, monitor)
                }
                controller?.let { owner ->
                    failures.attempt { owner.requestModuleShutdown() }
                    failures.attempt { awaitServiceStop(service.get()) }
                }
                failures.attempt { service.destroy() }
                controller?.let { owner ->
                    failures.attempt { assertTrue(withTimeout(10.seconds) { owner.awaitCleanup() }) }
                    failures.attempt {
                        assertEquals(expectedReports, handle.reports.size)
                        assertFalse(handle.failed.isCompleted)
                    }
                }
                failures.rethrow()
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun discoveryFailureSurvivesCloseAndFailsCleanup() = withHost(cleanupExpected = false) {
        http.initialConfiguration.awaitResult()
        monitor.failDiscovery()
        awaitFailure()
        monitor.closeSettled.awaitResult()
        assertEquals(NetworkAddressMonitor.State.Failed, monitor.state.value)
    }

    @Test
    fun unexpectedMonitorCloseEndsModuleDespiteSuccessfulCleanup() = withHost {
        http.initialConfiguration.awaitResult()
        monitor.state.value = NetworkAddressMonitor.State.Closed
        awaitFailure()
    }

    @Test
    fun fatalDeliveryCanStillCleanUpSuccessfully() = withHost {
        http.initialConfiguration.awaitResult()
        http.info.value = HttpDelivery.Info(fatalCause = IllegalStateException("Delivery stopped"))
        awaitFailure()
    }

    @Test
    fun rejectedInitialConfigurationClosesModule() = withHost(http = ControlledHttpDelivery().apply { acceptConfiguration = false }) {
        awaitFailure()
        assertEquals(1, http.startCount.get())
        assertNull(http.configuration.value)
    }

    @Test
    fun rejectedUpdateClosesModule() = withHost {
        val initial = http.initialConfiguration.awaitResult()
        http.acceptConfiguration = false
        settings.updateData { copy(web = web.copy(title = "Rejected")) }
        awaitFailure()
        assertEquals(initial, http.configuration.value)
    }

    @Test
    fun listenerPlanFailureClosesModule() = withHost {
        awaitListener()
        http.onPlan = { error("Plan failed") }
        settings.updateData { copy(network = network.copy(filter = vpnOnly)) }
        awaitFailure()
    }

    @Test
    @Config(shadows = [MissingMjpegLogoShadow::class])
    fun missingLogoClosesStartedDiscoveryBeforeHttpActivation() = withHost {
        awaitFailure()
        monitor.closeSettled.awaitResult()
        assertTrue(MissingMjpegLogoShadow.attempted.get())
        assertTrue(monitor.started.value)
        assertEquals(0, http.startCount.get())
    }

    @Test
    fun openingStoreFailurePreventsActivation() {
        val context = IsolatedSettingsContext(RuntimeEnvironment.getApplication(), temporaryFolder.newFolder())
        val denied = AtomicBoolean()
        val accessed = CompletableDeferred<Unit>()
        val restricted = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File {
                if (denied.get()) {
                    accessed.complete(Unit)
                    throw SecurityException("Settings unavailable")
                }
                return context.filesDir
            }
        }
        val data = defaults().copy(access = AccessSettings(pinEnabled = true, pin = SecretValue("123456")))
        runBlocking { seedSettings(context, Json.encodeToString(data)) }
        val settings = MjpegSettings(restricted)
        denied.set(true)
        withHost(settings = settings) {
            accessed.awaitResult()
            awaitFailure()
            assertEquals(0, http.startCount.get())
            assertFalse(monitor.started.value)
            assertEquals(data.access, Json.decodeFromString<MjpegSettings.Data>(readSavedSettingsJson(context)).access)
        }
    }
}

@Implements(value = AssetManager::class, minSdk = 34, maxSdk = 34)
internal class MissingMjpegLogoShadow : ShadowArscAssetManager14() {
    companion object {
        val attempted = AtomicBoolean()
    }

    @RealObject
    private lateinit var assetManager: AssetManager

    @Implementation
    protected fun open(fileName: String, accessMode: Int): InputStream {
        if (fileName == "mjpeg/screenstream-logo.jpg") {
            attempted.set(true)
            throw FileNotFoundException(fileName)
        }
        return Shadow.directlyOn(
            assetManager, AssetManager::class.java, "open",
            ClassParameter.from(String::class.java, fileName),
            ClassParameter.from(Int::class.javaPrimitiveType!!, accessMode),
        )
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
internal class MjpegControllerShutdownTest : ControllerHostTest() {
    private suspend fun MjpegServiceTestHost.assertCleanupWaitsFor(
        owner: String,
        expected: Boolean = true,
        release: () -> Unit,
    ) = coroutineScope {
        val releasing = AtomicBoolean()
        // Observe completion on the resuming thread so a queued Main continuation cannot hide an early return.
        val result = async(Dispatchers.Unconfined) {
            val success = controller.awaitCleanup()
            assertTrue(releasing.get(), "Cleanup returned while holding $owner")
            success
        }
        try {
            // The other owners have settled. Cancelling this second waiter must leave the first one pending.
            assertNull(withTimeoutOrNull(250.milliseconds) { controller.awaitCleanup() }, "Cleanup skipped $owner")
        } finally {
            releasing.set(true)
            release()
        }
        assertEquals(expected, result.awaitResult())
    }

    @Test
    fun shutdownWaitsForEnteredHttpStart() {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val http = ControlledHttpDelivery(onStart = {
            entered.complete(Unit)
            withContext(NonCancellable) { release.await() }
        })
        withHost(http = http) {
            try {
                entered.awaitResult()
                controller.requestModuleShutdown()
                assertTrue(http.closed)
                awaitNonCaptureCleanup()
                assertCleanupWaitsFor("HTTP start") { release.complete(Unit) }
                assertNull(http.configuration.value)
            } finally {
                release.complete(Unit)
            }
        }
    }

    @Test
    fun shutdownWaitsForAdmittedPinWrite() {
        val context = IsolatedSettingsContext(RuntimeEnvironment.getApplication(), temporaryFolder.newFolder())
        val original = SecretValue("000007")
        val data = defaults().copy(access = AccessSettings(true, AccessSettings.PinPolicy.NewOnModuleStart, original))
        runBlocking { seedSettings(context, Json.encodeToString(data)) }
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                entered.complete(Unit)
                release.invokeOnCompletion { Dispatchers.IO.dispatch(context, block) }
            }
        }
        withHost(settings = MjpegSettings(context, dispatcher)) {
            try {
                entered.awaitResult()
                controller.requestModuleShutdown()
                awaitNonCaptureCleanup()
                assertCleanupWaitsFor("PIN write") { release.complete(Unit) }
                val saved = Json.decodeFromString<MjpegSettings.Data>(readSavedSettingsJson(context))
                assertTrue(saved.access.pinEnabled && saved.access.pin != null && saved.access.pin != original)
                assertEquals(0, http.startCount.get())
                assertFalse(monitor.started.value)
            } finally {
                release.complete(Unit)
            }
        }
    }

    private suspend fun MjpegServiceTestHost.awaitNonCaptureCleanup() {
        http.stopSettled.awaitResult()
        monitor.closeSettled.awaitResult()
        awaitStopRequested()
        destroy()
    }

    @Test
    fun cancelledWaiterDoesNotAbandonHttpCleanup() = holdOwner(Owner.Http)

    @Test
    fun cleanupWaitsForMonitor() = holdOwner(Owner.Monitor)

    @Test
    fun cleanupWaitsForOriginalServiceDestruction() = holdOwner(Owner.Service)

    @Test
    fun httpFailureStillWaitsForMonitor() = holdOwner(Owner.Monitor, failing = Owner.Http)

    @Test
    fun monitorFailureStillWaitsForHttp() = holdOwner(Owner.Http, failing = Owner.Monitor)

    private enum class Owner { Http, Monitor, Service }

    private fun holdOwner(held: Owner, failing: Owner? = null) {
        val http = ControlledHttpDelivery(holdStop = held == Owner.Http)
        val monitor = ControlledAddressMonitor(holdClose = held == Owner.Monitor)
        if (failing == Owner.Http) http.stopFailure = IllegalStateException("HTTP cleanup failed")
        if (failing == Owner.Monitor) monitor.closeFailure = IllegalStateException("Monitor cleanup failed")
        withHost(http = http, monitor = monitor, cleanupExpected = failing == null) {
            controller.requestModuleShutdown()
            http.stopEntered.awaitResult()
            monitor.closeEntered.awaitResult()
            if (held != Owner.Http) http.stopSettled.awaitResult()
            if (held != Owner.Monitor) monitor.closeSettled.awaitResult()
            awaitStopRequested()
            if (held != Owner.Service) destroy()
            assertCleanupWaitsFor(held.name, expected = failing == null) {
                when (held) {
                    Owner.Http -> http.allowStopToReturn.complete(Unit)
                    Owner.Monitor -> monitor.allowCloseToReturn.complete(Unit)
                    Owner.Service -> destroy()
                }
            }
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class MjpegControllerAdmissionTest : ControllerButtonTest() {
    private val rediscoveredWifi = NetworkAddress(3L, wifi.ip, wifi.interfaceName, wifi.interfaceType)

    @Test
    fun queuedStartRequiresObservedInventory() = rejectQueuedStart { monitor.state.value = NetworkAddressMonitor.State.Loading }

    @Test
    fun queuedStartRejectsEmptySelection() = rejectQueuedStart { monitor.state.value = inventory() }

    @Test
    fun queuedStartRejectsRediscoveredAddressWithTheSameIp() = rejectQueuedStart { monitor.state.value = inventory(rediscoveredWifi) }

    @Test
    fun queuedStartRejectsPendingListener() = rejectQueuedStart { http.publishServer(state = HttpDelivery.ServerState.Pending) }

    @Test
    fun queuedStartRejectsFailedListener() = rejectQueuedStart { http.publishServer(state = serverFailure) }

    @Test
    fun queuedStartRequiresCurrentPort() = rejectQueuedStart { http.publishServer(port = 9000) }

    @Test
    fun queuedStartRequiresCurrentAddressId() = rejectQueuedStart { http.publishServer(rediscoveredWifi) }

    private fun rejectQueuedStart(change: MjpegServiceTestHost.() -> Unit) = withHost {
        ready()
        duringConfiguration {
            clickStart()
            change()
        }
        settingsTurn()
        controller.state.awaitValue { it.action == UiController.Action.Start(false) }
        assertTrue(http.registrations.isEmpty())
        assertTrue(access.consentRequests.value.isEmpty())

        awaitListener()
        val recovered = startAttempt()
        assertEquals(listOf(recovered), http.registrations)
        assertEquals(listOf(recovered), access.consentRequests.value)
    }

    @Test
    fun queuedRetryKeepsTheDisplayedServerId() = withHost {
        awaitListener()
        val displayedId = http.publishServer(state = serverFailure)
        controller.state.awaitValue { it.addressServers.singleOrNull()?.serverId == displayedId }
        compose.setContent {
            MjpegTestTheme {
                controller.Content { ui -> ui.sections.single { it.id == "interfaces" }.content() }
            }
        }
        val url = "http://${wifi.ip.hostAddress}:${http.currentPlan.port}/"
        val retry = compose.onNodeWithContentDescription(service.getString(R.string.mjpeg_server_retry_description, url))
        duringConfiguration {
            retry.assertIsEnabled().performClick()
            assertNotEquals(displayedId, http.publishServer(state = serverFailure))
        }
        settingsTurn()
        assertEquals(listOf(displayedId), http.retryRequests)
        assertTrue(access.consentRequests.value.isEmpty())
    }

    @Test
    fun duplicateStartsAdmitOneAttemptAndOldStopsCannotEndItsSuccessor() = withHost {
        ready()
        duringConfiguration {
            clickStart()
            clickStart()
        }
        val first = access.consentRequests.awaitValue { it.isNotEmpty() }.single()
        awaitStatus { it.captureAttempt == first }
        controller.requestStreamStop(CaptureAttemptId(controller.instanceId))
        settingsTurn()
        assertEquals(listOf(first), http.registrations)
        assertTrue(access.projectionCreationFinishes.isEmpty())
        assertEquals(ControlledHttpDelivery.Capture(first, CaptureStatus.WaitingForPermission), http.capture.value)

        controller.requestStreamStop(first)
        controller.requestStreamStop(first)
        awaitIdle()
        val second = startAttempt()
        assertNotEquals(first, second)
        controller.requestStreamStop(first, fromNotification = true)
        settingsTurn()
        assertEquals(listOf(first), access.projectionCreationFinishes)
        assertEquals(ControlledHttpDelivery.Capture(second, CaptureStatus.WaitingForPermission), http.capture.value)
        assertEquals(second, managerObservation.status.value?.captureAttempt)
        stopAndAwaitIdle(second)
        assertEquals(listOf(first, second), access.projectionCreationFinishes)
        assertFalse(http.closed)
    }

    @Test
    fun pendingConsentCleanupPrecedesServiceStopButNotHttpOrMonitorCleanup() {
        val guard = HeldCall()
        val access = ControlledCaptureAccess(onFinish = guard::hold)
        withHost(access = access) {
            ready()
            val attempt = startAttempt()
            try {
                controller.requestModuleShutdown()
                guard.entered.awaitResult()
                http.stopSettled.awaitResult()
                monitor.closeSettled.awaitResult()
                assertServiceStopPending()
                assertEquals(listOf(attempt), access.projectionCreationFinishes)
            } finally {
                guard.resume()
            }
            awaitStopRequested()
            destroy()
            assertTrue(controller.awaitCleanup())
        }
    }

    @Test
    fun shutdownDuringRegistrationRetiresTheAdmittedAttempt() = withHost(data = screenOffSettings()) {
        ready()
        val registration = HeldCall()
        http.onRegister = { registration.hold() }
        coroutineScope {
            try {
                clickStart()
                registration.entered.awaitResult()
                assertEquals(1, screenOffReceivers().size)
                // Terminal failure closes Core admission before synchronously requesting controller shutdown.
                launch(Dispatchers.IO) { managerHandle.reportTerminalFailure() }
                withTimeout(5.seconds) { while (managerHandle.isAdmitted()) yield() }
            } finally {
                registration.resume()
            }
        }
        awaitFailure()
        awaitStopRequested()
        destroy()
        assertTrue(controller.awaitCleanup())
        assertTrue(screenOffReceivers().isEmpty())
        val admitted = http.acceptedAttempts.single()
        assertEquals(listOf(admitted), http.registrations)
        assertEquals(ControlledHttpDelivery.Capture(admitted, CaptureStatus.Stopped), http.capture.value)
        // Cancellation before the capture coroutine first runs acquires no projection guard.
        val requests = access.consentRequests.value
        if (requests.isNotEmpty()) assertEquals(listOf(admitted), requests)
        if (requests.isNotEmpty() || access.projectionCreationFinishes.isNotEmpty()) {
            assertEquals(listOf(admitted), access.projectionCreationFinishes)
        }
    }

    @Test
    fun projectionGuardCleanupFailureNeverAppliesDeferredPort() = withHost(cleanupExpected = false) {
        ready()
        val attempt = startAttempt()
        settingsTurn { copy(network = network.copy(httpPort = 9000)) }
        access.finishProjectionFailure = IllegalStateException("Guard failed")
        controller.requestStreamStop(attempt)
        awaitFailure()
        assertEquals(listOf(attempt), http.registrations)
        assertTrue(http.plans.value.none { it.port == 9000 })
        assertEquals(MjpegSettings.EditPolicy.LiveOnly, controller.state.value.editPolicy)
    }
}

private fun broadNetwork(): MjpegSettings.Data = defaults().copy(
    network = NetworkSettings(filter = allIpv4),
    behavior = StreamBehaviorSettings(addressLossTimeoutSeconds = 10),
)

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
internal class MjpegControllerNetworkTest : ControllerHostTest() {
    @Test
    fun loadingKeepsSelectionUntilTheNextInventory() = withHost(data = broadNetwork()) {
        awaitListener()
        // Loading after discovery is a boundary input. The production monitor only emits it at startup.
        observe(NetworkAddressMonitor.State.Loading)
        settingsTurn { copy(network = network.copy(filter = vpnOnly)) }
        assertEquals(listOf(wifi), http.currentPlan.addresses)
        observe(inventory(wifi, vpn))
        assertEquals(listOf(vpn), http.currentPlan.addresses)
        settingsTurn { copy(network = network.copy(filter = allIpv4)) }
        assertEquals(listOf(wifi, vpn), http.currentPlan.addresses)
        assertEquals(1, monitor.startCount.get())
    }

    @Test
    @Config(sdk = [24, 36])
    fun legacyRuntimeKeepsLocalAddresses() = permissionPlan(target = 37, localAllowed = true)

    @Test
    @Config(sdk = [37])
    fun legacyTargetKeepsLocalAddresses() = permissionPlan(target = 36, localAllowed = true)

    @Test
    @Config(sdk = [37])
    fun deniedPermissionDropsOnlyLocalInterfaces() = permissionPlan(target = 37, localAllowed = false)

    private fun permissionPlan(target: Int, localAllowed: Boolean) = withoutLanGrant {
        withHost(data = broadNetwork(), targetSdk = target) {
            http.initialConfiguration.awaitResult()
            val mobile = address(3, InterfaceType.Mobile)
            val loopback = address(4, InterfaceType.Other, "127.0.0.1")
            val all = listOf(wifi, vpn, mobile, loopback, address(5, InterfaceType.Ethernet), address(6, InterfaceType.Other))
            monitor.state.value = inventory(*all.toTypedArray())
            http.plans.awaitValue { it.lastOrNull()?.addresses?.isNotEmpty() == true }
            assertEquals(if (localAllowed) all else listOf(vpn, mobile, loopback), http.currentPlan.addresses)
            controller.state.awaitValue { it.addressServers.size == all.size }
        }
    }

    @Test
    @Config(sdk = [37])
    fun heartbeatRechecksGrantAndRevocationWithoutAnotherScan() = withoutLanGrant {
        withHost(data = broadNetwork(), targetSdk = 37) {
            http.initialConfiguration.awaitResult()
            awaitStatus { it.captureAttempt == null }
            monitor.state.value = inventory(wifi, vpn)
            http.plans.awaitValue { it.lastOrNull()?.addresses == listOf(vpn) }
            val app = shadowOf(RuntimeEnvironment.getApplication())
            app.grantPermissions(Manifest.permission.ACCESS_LOCAL_NETWORK)
            ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
            http.publishServer()
            http.plans.awaitValue { it.last().addresses == listOf(wifi, vpn) }
            http.publishServer()
            controller.state.awaitValue { it.action == UiController.Action.Start(true) }
            app.denyPermissions(Manifest.permission.ACCESS_LOCAL_NETWORK)
            ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
            http.publishServer()
            http.plans.awaitValue { it.last().addresses == listOf(vpn) }
            http.publishServer()
            val rows = controller.state.awaitValue { it.action == UiController.Action.Start(false) }.addressServers
            assertEquals(listOf(wifi.id, vpn.id), rows.map { it.addressId })
            assertEquals(permissionDenied, rows.first().status)
        }
    }
}

private val permissionDenied = UiController.ServerStatus.Failed(UiController.ServerFailureReason.PermissionDenied)

private fun withoutLanGrant(block: () -> Unit) {
    val app = RuntimeEnvironment.getApplication()
    val permission = Manifest.permission.ACCESS_LOCAL_NETWORK
    val originallyGranted = app.checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED
    shadowOf(app).denyPermissions(permission)
    try {
        block()
    } finally {
        if (originallyGranted) shadowOf(app).grantPermissions(permission) else shadowOf(app).denyPermissions(permission)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class MjpegControllerLanTest : ControllerButtonTest() {
    @Test
    fun reclassifiedAddressIsRejectedBeforeDiscoveryEventIsHandled() = withoutLanGrant {
        withHost(data = broadNetwork(), targetSdk = 37) {
            ready(vpn)
            val local = address(vpn.id, InterfaceType.Wifi)
            duringConfiguration {
                clickStart()
                monitor.state.value = inventory(local)
            }
            settingsTurn()
            val denied = controller.state.awaitValue { it.addressServers.singleOrNull()?.status == permissionDenied }
            assertNull(denied.addressServers.single().serverId)
            assertTrue(http.registrations.isEmpty())
            assertTrue(http.currentPlan.addresses.isEmpty())
            awaitListener(vpn)
            startAttempt()
        }
    }

    @Test
    fun freshVpnCannotOverrideProcessedDenialOfSameAddress() = withoutLanGrant {
        withHost(data = broadNetwork(), targetSdk = 37) {
            ready(vpn)
            val entered = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            http.onPlan = {
                entered.complete(Unit)
                resume.await()
            }
            try {
                // The new selection is processed, but the UI still displays the previous enabled action.
                monitor.state.value = inventory(address(vpn.id, InterfaceType.Wifi))
                entered.awaitResult()
                clickStart()
                monitor.state.value = inventory(vpn)
            } finally {
                http.onPlan = {}
                resume.complete(Unit)
            }
            settingsTurn()
            assertTrue(http.registrations.isEmpty())
            assertTrue(access.consentRequests.value.isEmpty())
            awaitListener(vpn)
            val recovered = startAttempt()
            assertEquals(listOf(recovered), http.registrations)
        }
    }

    @Test
    fun deniedButSelectedAddressDoesNotStartLossTimer() = withoutLanGrant {
        withHost(data = broadNetwork(), targetSdk = 37) {
            ready(vpn)
            val attempt = startAttempt()
            observe(inventory(wifi))
            settingsTurn()
            assertTrue(http.currentPlan.addresses.isEmpty())
            assertEquals(permissionDenied, controller.state.value.addressServers.single().status)
            advanceLossClock(20)
            assertPending(attempt)
        }
    }
}

private fun MjpegServiceTestHost.assertPending(attempt: CaptureAttemptId) {
    assertEquals(attempt, managerObservation.status.value?.captureAttempt)
    assertEquals(ControlledHttpDelivery.Capture(attempt, CaptureStatus.WaitingForPermission), http.capture.value)
    assertFalse(access.projectionCreationFinishes.contains(attempt))
}

private suspend fun MjpegServiceTestHost.beginLoss() {
    observe(inventory())
    // The plan is published before the loop establishes the onset on its next pass.
    settingsTurn()
}

private suspend fun MjpegServiceTestHost.advanceLossClock(seconds: Long) {
    ShadowSystemClock.advanceBy(Duration.ofSeconds(seconds))
    val now = SystemClock.elapsedRealtime()
    http.publishServer(state = serverFailure)
    controller.state.awaitValue { it.statistics.history.lastOrNull()?.atElapsedRealtimeMillis == now }
    // checkAddressLossTimeout runs after the UI publication and before the next settings turn.
    settingsTurn()
}

private suspend fun MjpegServiceTestHost.awaitLossStop(attempt: CaptureAttemptId) {
    awaitIdle()
    assertEquals(ControlledHttpDelivery.Capture(attempt, CaptureStatus.Stopped), http.capture.value)
    assertTrue(access.projectionCreationFinishes.contains(attempt))
    assertFalse(http.closed)
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [InertMjpegProjectionShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
internal class MjpegControllerAddressLossTest : ControllerButtonTest() {
    @Test
    fun failedBindIsNotLossAndRecoveryResetsTheDeadline() = withHost(data = broadNetwork()) {
        ready()
        val attempt = startAttempt()
        http.publishServer(state = serverFailure)
        settingsTurn()
        advanceLossClock(20)
        assertPending(attempt)
        beginLoss()
        advanceLossClock(8)
        observe(inventory(address(3)))
        beginLoss()
        advanceLossClock(9)
        assertPending(attempt)
        advanceLossClock(1)
        awaitLossStop(attempt)
    }

    @Test
    fun extendingTimeoutKeepsOriginalOnset() = withHost(data = broadNetwork()) {
        ready()
        val attempt = startAttempt()
        beginLoss()
        advanceLossClock(8)
        settingsTurn { copy(behavior = behavior.copy(addressLossTimeoutSeconds = 20)) }
        advanceLossClock(2)
        assertPending(attempt)
        advanceLossClock(9)
        assertPending(attempt)
        advanceLossClock(1)
        awaitLossStop(attempt)
    }

    @Test
    fun lossExpiresWithoutAnotherCommandOrDiscoveryEvent() = withHost(data = broadNetwork()) {
        ready()
        val attempt = startAttempt()
        beginLoss()
        ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(10))
        awaitLossStop(attempt)
    }

    @Test
    fun shorterDeadlineIncludesDeepSleepAndExpiresImmediately() = withHost(data = lossAfterTwentySeconds()) {
        ready()
        val attempt = startAttempt()
        beginLoss()
        ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(11))
        settingsTurn { copy(behavior = behavior.copy(addressLossTimeoutSeconds = 10)) }
        awaitLossStop(attempt)
    }

    @Test
    fun shorteningTimeoutPreservesRemainingTime() = withHost(data = lossAfterTwentySeconds()) {
        ready()
        val attempt = startAttempt()
        beginLoss()
        advanceLossClock(8)
        settingsTurn { copy(behavior = behavior.copy(addressLossTimeoutSeconds = 10)) }
        advanceLossClock(1)
        assertPending(attempt)
        advanceLossClock(1)
        awaitLossStop(attempt)
    }

    private fun lossAfterTwentySeconds() = defaults().copy(behavior = StreamBehaviorSettings(addressLossTimeoutSeconds = 20))

    @Test
    fun expiryRechecksRecoveredInventoryBeforeQueuedDiscovery() = recheckAtExpiry(inventory(address(3)), shouldStop = false)

    @Test
    fun missingEvidenceClearsAnExistingLoss() = recheckAtExpiry(NetworkAddressMonitor.State.Loading, shouldStop = false)

    @Test
    fun freshButFilteredInventoryStillRequiresStop() = recheckAtExpiry(inventory(vpn), shouldStop = true)

    @Test
    fun unchangedEmptyInventoryRequiresStop() = recheckAtExpiry(inventory(), shouldStop = true)

    private fun recheckAtExpiry(current: NetworkAddressMonitor.State, shouldStop: Boolean) =
        withHost(data = defaults().copy(behavior = StreamBehaviorSettings(addressLossTimeoutSeconds = 10))) {
            ready()
            val attempt = startAttempt()
            beginLoss()
            duringConfiguration {
                ShadowSystemClock.advanceBy(Duration.ofSeconds(10))
                monitor.state.value = current
            }
            settingsTurn()
            if (shouldStop) awaitLossStop(attempt) else assertPending(attempt)
        }

    @Test
    fun changingFilterStartsANewLossInterval() = withHost(data = broadNetwork()) {
        ready()
        val attempt = startAttempt()
        beginLoss()
        advanceLossClock(8)
        settingsTurn { copy(network = network.copy(filter = vpnOnly)) }
        settingsTurn()
        advanceLossClock(2)
        assertPending(attempt)
        advanceLossClock(8)
        awaitLossStop(attempt)
    }

    @Test
    fun replacementAttemptHasAnIndependentDeadline() = withHost(data = broadNetwork(), engine = ControlledMjpegEngineSession()) {
        ready()
        val first = startAttempt()
        beginLoss()
        advanceLossClock(8)
        stopAndAwaitIdle(first)
        awaitListener(address(3))
        val second = startStreaming()
        assertNotEquals(first, second)
        beginLoss()
        advanceLossClock(2)
        assertEquals(ControlledHttpDelivery.Capture(second, CaptureStatus.Active), http.capture.value)
        assertEquals(UiController.Action.Stop(second), controller.state.value.action)
        advanceLossClock(8)
        awaitLossStop(second)
        assertTrue(access.savedGrants.isEmpty())
    }
}

private val suspendedCapture = MjpegEngineState(MjpegEngineState.Phase.Suspended, ScreenCaptureProblem.CaptureUnavailable)
private val activeCapture = MjpegEngineState(MjpegEngineState.Phase.Active)

private suspend fun MjpegServiceTestHost.awaitCapture(status: CaptureStatus) {
    http.capture.awaitValue { it?.status == status }
}

private fun HttpDelivery.ServerInfo.client(id: Long = 1L, bytes: Long = 0L, slow: Boolean = false) =
    HttpDelivery.ClientInfo(id, "198.51.100.2", 4000 + id.toInt(), this.id, HttpDelivery.MediaFormat.Mjpeg, slow, bytes)

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [InertMjpegProjectionShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class MjpegControllerCaptureTest : ControllerButtonTest() {
    @Test
    fun captureAndConsumerLifetimesAreIndependent() {
        val engine = ControlledMjpegEngineSession(holdStart = true, holdStop = true)
        withHost(engine = engine) {
            ready()
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, service.foregroundServiceType)
            val attempt = startAttempt(grant = true)
            awaitCapture(CaptureStatus.Active)
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, service.foregroundServiceType)
            assertEquals(UiController.Action.Busy, controller.state.value.action)
            engine.publish(suspendedCapture)
            val paused = controller.state.awaitValue { it.suspensionProblem != null }
            assertEquals(UiController.Action.Stop(attempt), paused.action)
            assertFalse(checkNotNull(managerObservation.status.value).isStreaming)
            assertIs<ForegroundAction.Exit>(notifications.actions.last())

            engine.publish(activeCapture)
            controller.state.awaitValue { it.suspensionProblem == null && it.action == UiController.Action.Busy }
            engine.allowStartToReturn.complete(Unit)
            awaitStatus { it.isStreaming && it.captureAttempt == attempt }
            assertIs<ForegroundAction.StopStream>(notifications.actions.last())
            engine.publish(suspendedCapture)
            controller.state.awaitValue { it.suspensionProblem != null }
            assertEquals(UiController.Action.Stop(attempt), controller.state.value.action)
            assertIs<ForegroundAction.StopStream>(notifications.actions.last())
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, service.foregroundServiceType)
            val client = http.info.value.servers.single().client()
            http.info.value = http.info.value.copy(clients = listOf(client))
            assertTrue(awaitStatus { it.hasConsumer && it.captureAttempt == attempt }.isStreaming)

            controller.requestStreamStop(attempt)
            engine.stopEntered.awaitResult()
            val stopping = awaitStatus { !it.isStreaming && it.captureAttempt == attempt }
            assertTrue(stopping.hasConsumer)
            assertEquals(UiController.Action.Busy, controller.state.value.action)
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, service.foregroundServiceType)
            engine.allowStopToReturn.complete(Unit)
            awaitIdle()
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, service.foregroundServiceType)
            assertTrue(checkNotNull(managerObservation.status.value).hasConsumer)
            assertIs<ForegroundAction.Exit>(notifications.actions.last())
            http.info.value = http.info.value.copy(clients = listOf(client.copy(state = HttpDelivery.ClientInfo.State.Disconnected)))
            assertNull(awaitStatus { !it.hasConsumer }.captureAttempt)
            assertFalse(http.closed)
        }
    }

    @Test
    fun suspendedStartupOffersStopBeforeReadyWithoutReportingStreaming() {
        val engine = ControlledMjpegEngineSession(holdStart = true)
        withHost(engine = engine) {
            ready()
            val attempt = startAttempt(grant = true)
            awaitCapture(CaptureStatus.Active)
            engine.publish(suspendedCapture)
            val paused = controller.state.awaitValue { it.suspensionProblem != null }
            assertEquals(UiController.Action.Stop(attempt), paused.action)
            assertFalse(checkNotNull(managerObservation.status.value).isStreaming)
            assertIs<ForegroundAction.Exit>(notifications.actions.last())
            compose.onNodeWithText(service.getString(R.string.mjpeg_stream_stop_capture)).assertIsEnabled().performClick()
            awaitIdle()
            assertTrue(access.savedGrants.isEmpty())
        }
    }

    @Test
    fun exactStopCancelsUnconfirmedStartup() {
        val engine = ControlledMjpegEngineSession(holdStart = true)
        withHost(engine = engine) {
            ready()
            val attempt = startAttempt(grant = true)
            awaitCapture(CaptureStatus.Active)
            controller.requestStreamStop(CaptureAttemptId(controller.instanceId))
            settingsTurn()
            assertFalse(engine.stopEntered.isCompleted)
            stopAndAwaitIdle(attempt)
            assertTrue(engine.stopEntered.isCompleted)
            assertTrue(access.savedGrants.isEmpty())
        }
    }

    @Test
    fun confirmedRetryClearsEarlierFailure() {
        val first = ControlledMjpegEngineSession().apply { startFailure = IllegalStateException("Startup failed") }
        val second = ControlledMjpegEngineSession(holdStart = true)
        val engines = ArrayDeque(listOf(first, second))
        withHost(engine = second, engineFactory = { _, _, _ -> engines.removeFirst() }) {
            ready()
            startAttempt(grant = true, awaitAdmission = false)
            first.stopEntered.awaitResult()
            val failed = awaitStatus { it.captureAttempt == null && it.error != null }
            assertNull(failed.error?.message)
            startAttempt(grant = true)
            second.startEntered.awaitResult()
            assertNotNull(managerObservation.status.value?.error)
            second.allowStartToReturn.complete(Unit)
            awaitStatus { it.isStreaming && it.error == null }
        }
    }

    @Test
    fun invalidRequestHasSpecificMessageOnlyWhenRetryIsAvailable() {
        val engine = ControlledMjpegEngineSession(holdStart = true, activateOnStart = false)
        withHost(engine = engine) {
            ready()
            startAttempt(grant = true)
            engine.startEntered.awaitResult()
            engine.publish(MjpegEngineState(MjpegEngineState.Phase.Failed, ScreenCaptureProblem.InvalidRequest))
            val retryable = awaitStatus { it.captureAttempt == null && it.error != null }
            assertEquals(service.getString(R.string.mjpeg_error_start_invalid_request), retryable.error?.message)
            http.publishServer(state = serverFailure)
            awaitStatus { it.error != null && it.error?.message == null }
            assertEquals(UiController.Action.Start(false), controller.state.value.action)
        }
    }

    @Test
    fun mediaFailureClosesAdmissionWhileJpegCleanupIsPending() {
        val engine = ControlledMjpegEngineSession(holdConsumer = true).apply { stopFailure = IllegalStateException("Media stop failed") }
        withHost(engine = engine, cleanupExpected = false) {
            ready()
            val attempt = startStreaming()
            controller.requestStreamStop(attempt)
            engine.consumerUnregisterEntered.awaitResult()
            awaitFailure()
            assertServiceStopPending()
            assertEquals(listOf(attempt), http.acceptedAttempts)
            engine.allowConsumerUnregisterToReturn.complete(Unit)
            awaitStopRequested()
            destroy()
            assertFalse(controller.awaitCleanup())
        }
    }

    @Test
    fun delayedStopAppearsAtThreeSecondsAndClearsOnSuccess() = checkStopDelay(retainFailure = false)

    @Test
    fun failureTakesPrecedenceOverDelayedStop() = checkStopDelay(retainFailure = true)

    private fun checkStopDelay(retainFailure: Boolean) {
        val engine = ControlledMjpegEngineSession(holdStop = true)
        withHost(engine = engine) {
            ready()
            val attempt = startStreaming()
            if (retainFailure) engine.publish(MjpegEngineState(MjpegEngineState.Phase.Failed, ScreenCaptureProblem.InternalFailure))
            else controller.requestStreamStop(attempt)
            engine.stopEntered.awaitResult()
            val accepted = awaitStatus { !it.isStreaming && it.captureAttempt == attempt }
            assertEquals(retainFailure, accepted.error != null)
            assertFalse(accepted.hasConsumer)
            // Toggle consumer presence to distinguish each new Core report even when its error stays the same.
            val client = http.info.value.servers.single().client()
            ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(2999))
            http.info.value = http.info.value.copy(clients = listOf(client))
            val before = awaitStatus { it.hasConsumer && it.captureAttempt == attempt }
            assertEquals(accepted.error, before.error)
            ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(1))
            http.info.value = http.info.value.copy(clients = listOf(client.copy(state = HttpDelivery.ClientInfo.State.Disconnected)))
            val atDeadline = awaitStatus { !it.hasConsumer && it.captureAttempt == attempt }
            val error = assertNotNull(atDeadline.error)
            if (retainFailure) assertNull(error.message)
            else assertEquals(service.getString(R.string.mjpeg_stream_stop_delayed), error.message)
            engine.allowStopToReturn.complete(Unit)
            awaitIdle()
            assertEquals(retainFailure, managerObservation.status.value?.error != null)
        }
    }

    @Test
    fun revokedAdmissionBeforeShutdownPreventsConsentReuse() {
        val admitted = AtomicBoolean(true)
        val engine = ControlledMjpegEngineSession(holdStop = true)
        withHost(engine = engine, controllerAdmission = admitted::get) {
            ready()
            controller.requestStreamStop(startStreaming())
            engine.stopEntered.awaitResult()
            duringConfiguration {
                admitted.set(false)
                engine.allowStopToReturn.complete(Unit)
                awaitCapture(CaptureStatus.Stopped)
                assertFalse(http.closed)
                assertTrue(access.savedGrants.isEmpty())
            }
            http.stopEntered.awaitResult()
        }
    }

    @Test
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    fun subscriptionFailureClosesConsentReuseBeforeTheLoopProcessesIt() {
        val http = ControlledHttpDelivery()
        val subscribed = CompletableDeferred<Job>()
        val failSubscription = CompletableDeferred<Unit>()
        val delivery = object : HttpDelivery by http {
            override val info = object : StateFlow<HttpDelivery.Info> by http.info {
                override suspend fun collect(collector: FlowCollector<HttpDelivery.Info>): Nothing {
                    // Fail only the controller subscription. Direct reads must still see a healthy delivery.
                    val controllerSubscription = subscribed.complete(currentCoroutineContext().job)
                    coroutineScope {
                        if (controllerSubscription) launch {
                            failSubscription.await()
                            error("Subscription failed")
                        }
                        http.info.collect(collector)
                    }
                }
            }
        }
        val engine = ControlledMjpegEngineSession(holdStop = true)
        withHost(engine = engine, http = http, delivery = delivery) {
            ready()
            val subscription = subscribed.awaitResult()
            controller.requestStreamStop(startStreaming())
            engine.stopEntered.awaitResult()
            duringConfiguration {
                failSubscription.complete(Unit)
                // The outer collecting job finishes after the catch handler has enqueued the failure.
                withTimeout(5.seconds) { subscription.join() }
                engine.allowStopToReturn.complete(Unit)
                awaitCapture(CaptureStatus.Stopped)
                assertFalse(http.closed)
                assertTrue(access.savedGrants.isEmpty())
            }
            awaitFailure()
        }
    }

    @Test
    fun successfulUserStopOffersOnlyItsOwnGrant() = reuseAfterStop(Termination.None)

    @Test
    fun shutdownAfterUserStopPreventsConsentReuse() = reuseAfterStop(Termination.Shutdown)

    @Test
    fun deliveryFailureBeforeItsQueuedEventPreventsConsentReuse() = reuseAfterStop(Termination.Delivery)

    @Test
    fun discoveryFailureBeforeItsQueuedEventPreventsConsentReuse() = reuseAfterStop(Termination.Discovery)

    @Test
    fun monitorClosureBeforeItsQueuedEventPreventsConsentReuse() = reuseAfterStop(Termination.Closed)

    private enum class Termination { None, Shutdown, Delivery, Discovery, Closed }

    private fun reuseAfterStop(termination: Termination) {
        val engine = ControlledMjpegEngineSession(holdStop = true)
        withHost(engine = engine, cleanupExpected = termination != Termination.Discovery) {
            ready()
            val grant = access.grantNextConsent()
            val attempt = startAttempt()
            awaitStatus { it.isStreaming }
            controller.requestStreamStop(attempt)
            engine.stopEntered.awaitResult()
            awaitStatus { !it.isStreaming && it.captureAttempt == attempt }
            if (termination == Termination.Shutdown) {
                controller.requestModuleShutdown()
                engine.allowStopToReturn.complete(Unit)
                awaitStopRequested()
            } else {
                duringConfiguration {
                    when (termination) {
                        Termination.Delivery -> http.info.value = http.info.value.copy(fatalCause = IllegalStateException("Delivery failure"))
                        Termination.Discovery -> monitor.failDiscovery()
                        Termination.Closed -> monitor.state.value = NetworkAddressMonitor.State.Closed
                        Termination.None -> Unit
                        Termination.Shutdown -> error("Already closed")
                    }
                    engine.allowStopToReturn.complete(Unit)
                    awaitCapture(CaptureStatus.Stopped)
                }
                if (termination == Termination.None) awaitIdle() else awaitFailure()
            }
            if (termination == Termination.None) assertSame(grant, access.savedGrants.single())
            else assertTrue(access.savedGrants.isEmpty())
        }
    }

    @Test
    fun activeFpsInHistoryUsesEachAttemptsOwnBaselineAndDisappearsDuringSuspension() {
        val first = ControlledMjpegEngineSession().apply { jpegStats = jpegStatsWithPublications(5) }
        val second = ControlledMjpegEngineSession().apply { jpegStats = jpegStatsWithPublications(41) }
        val engines = ArrayDeque(listOf(first, second))
        val framesPerSample = AtomicInteger()
        withHost(engineFactory = { _, _, _ ->
            val engine = engines.removeFirst()
            object : MjpegEngineSession by engine {
                override fun snapshotJpegStats() = engine.run {
                    // Advance time and the counter together on each read, independent of worker scheduling.
                    val delta = framesPerSample.get()
                    if (delta > 0 && !mediaStopped) {
                        ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(2))
                        jpegStats = jpegStatsWithPublications(jpegStats.publishedFrameCount + delta)
                    }
                    jpegStats
                }
            }
        }) {
            ready()
            val attempt = startStreaming()
            val initial = controller.state.awaitValue { it.statistics.sessionStatistics?.jpegStats?.publishedFrameCount == 5L }
            assertNull(initial.statistics.currentFps)
            framesPerSample.set(6)
            val active = controller.state.awaitValue { it.statistics.sessionStatistics?.currentFps == 3.0 }
            assertEquals(3.0, active.statistics.currentFps)
            assertEquals(3.0, active.statistics.history.last().fps)

            first.publish(suspendedCapture)
            val paused = controller.state.awaitValue { it.suspensionProblem != null }
            assertEquals(3.0, paused.statistics.sessionStatistics?.currentFps)
            assertNull(paused.statistics.currentFps)
            assertNull(paused.statistics.history.last().fps)
            first.publish(activeCapture)
            val recovered = controller.state.awaitValue { it.suspensionProblem == null && it.statistics.currentFps == 3.0 }
            val point = recovered.statistics.history.last()
            assertEquals(3.0, point.fps)
            ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(1))
            stopAndAwaitIdle(attempt)
            framesPerSample.set(0)

            assertNotEquals(attempt, startStreaming())
            val baseline = controller.state.awaitValue { it.statistics.sessionStatistics?.jpegStats?.publishedFrameCount == 41L }
            assertNull(baseline.statistics.sessionStatistics?.currentFps)
            assertNull(baseline.statistics.currentFps)
            framesPerSample.set(14)
            val restarted = controller.state.awaitValue { it.statistics.sessionStatistics?.currentFps == 7.0 }
            assertEquals(7.0, restarted.statistics.currentFps)
            assertEquals(7.0, restarted.statistics.history.last().fps)
            assertTrue(point in restarted.statistics.history)
        }
    }

    @Test
    fun restartReplacesSessionStatisticsButKeepsModuleRatesAndHistory() {
        val engine = ControlledMjpegEngineSession().apply { jpegStats = jpegStatsWithPublications(5L) }
        withHost(engine = engine) {
            ready()
            publishSample(1000, 100, 40)
            ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(1))
            val point = publishSample(2000, 300, 140).history.last()
            ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(1))
            val first = startStreaming()
            val during = controller.state.awaitValue { it.statistics.sessionStatistics?.jpegStats?.publishedFrameCount == 5L }
            assertEquals(engine.captureStats.value, during.statistics.sessionStatistics?.captureStats)
            assertEquals(engine.jpegStats, during.statistics.sessionStatistics?.jpegStats)
            engine.jpegStats = jpegStatsWithPublications(9L)
            stopAndAwaitIdle(first)
            val final = controller.state.value.statistics
            assertEquals(engine.jpegStats, final.sessionStatistics?.jpegStats)
            assertEquals(engine.captureStats.value, final.sessionStatistics?.captureStats)
            assertNull(final.currentFps)
            assertFalse(http.closed)

            val second = startAttempt()
            assertNotEquals(first, second)
            val after = publishSample(3000, 700, 340)
            assertNull(after.sessionStatistics)
            assertNull(after.currentFps)
            assertEquals(400.0, after.outgoingBytesPerSecond)
            assertEquals(mapOf(1L to 200.0), after.clientBytesPerSecond)
            assertTrue(point in after.history)
            awaitStatus { !it.isStreaming && it.hasConsumer && it.captureAttempt == second }
        }
        withHost {
            awaitListener()
            val fresh = publishSample(4000, 9000, 9000)
            assertNull(fresh.outgoingBytesPerSecond)
            assertTrue(fresh.clientBytesPerSecond.isEmpty())
            assertNull(fresh.sessionStatistics)
            assertNull(fresh.currentFps)
            assertTrue(fresh.history.size <= 1)
        }
    }
}

private fun screenOffSettings() = defaults().copy(behavior = StreamBehaviorSettings(stopOnScreenOff = true))

private fun screenOffReceivers(): List<BroadcastReceiver> =
    shadowOf(RuntimeEnvironment.getApplication()).registeredReceivers.filter { it.intentFilter.hasAction(Intent.ACTION_SCREEN_OFF) }
        .map { it.broadcastReceiver }

private fun MjpegServiceTestHost.screenOff(receiver: BroadcastReceiver) {
    receiver.onReceive(service, Intent(Intent.ACTION_SCREEN_OFF))
}

private suspend fun MjpegServiceTestHost.whileAsleep(block: suspend () -> Unit) {
    val power = shadowOf(service.getSystemService(PowerManager::class.java))
    power.turnScreenOn(false)
    try {
        block()
    } finally {
        power.turnScreenOn(true)
        shadowOf(Looper.getMainLooper()).idle()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [InertMjpegProjectionShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class MjpegControllerScreenOffTest : ControllerButtonTest() {
    @Test
    fun nonInteractiveDisplayRejectsStartBeforeHttpRegistration() = withHost(data = screenOffSettings()) {
        ready()
        whileAsleep {
            clickStart()
            settingsTurn()
            assertTrue(http.registrations.isEmpty())
            assertTrue(access.consentRequests.value.isEmpty())
        }
        startAttempt()
    }

    @Test
    fun priorAttemptReceiverCannotStopSuccessor() = withHost(data = screenOffSettings()) {
        ready()
        val first = startAttempt()
        val previous = screenOffReceivers().single()
        stopAndAwaitIdle(first)
        assertTrue(screenOffReceivers().isEmpty())
        val current = startAttempt()
        screenOff(previous)
        settingsTurn()
        assertPending(current)
        screenOff(screenOffReceivers().single())
        awaitIdle()
        assertTrue(screenOffReceivers().isEmpty())
        assertFalse(http.closed)
    }

    @Test
    fun disabledRegistrationRemainsStaleAfterReenablingWithinOneAttempt() = withHost(data = screenOffSettings()) {
        ready()
        val attempt = startAttempt()
        val obsolete = screenOffReceivers().single()
        settingsTurn { copy(behavior = behavior.copy(stopOnScreenOff = false)) }
        settingsTurn()
        assertTrue(screenOffReceivers().isEmpty())
        screenOff(obsolete)
        settingsTurn()
        assertPending(attempt)
        settingsTurn { copy(behavior = behavior.copy(stopOnScreenOff = true)) }
        settingsTurn()
        screenOff(obsolete)
        settingsTurn()
        assertPending(attempt)
        screenOff(screenOffReceivers().single())
        awaitIdle()
    }

    @Test
    fun enablingScreenOffWhileAsleepEndsPendingConsent() = withHost {
        ready()
        val attempt = startAttempt()
        whileAsleep {
            settings.updateData { copy(behavior = behavior.copy(stopOnScreenOff = true)) }
            awaitIdle()
        }
        assertEquals(listOf(attempt), access.projectionCreationFinishes)
        assertFalse(http.closed)
    }

    @Test
    fun enablingScreenOffWhileAsleepStopsConfirmedCaptureWithoutSavingConsent() =
        withHost(engine = ControlledMjpegEngineSession()) {
            ready()
            startStreaming()
            whileAsleep {
                settings.updateData { copy(behavior = behavior.copy(stopOnScreenOff = true)) }
                awaitIdle()
            }
            assertNull(managerObservation.status.value?.error)
            assertTrue(access.savedGrants.isEmpty())
            assertTrue(screenOffReceivers().isEmpty())
        }

    @Test
    fun screenOffEndsConfirmedCaptureWithoutOfferingConsentForReuse() =
        withHost(data = screenOffSettings(), engine = ControlledMjpegEngineSession()) {
            ready()
            startStreaming()
            screenOff(screenOffReceivers().single())
            awaitIdle()
            assertTrue(access.savedGrants.isEmpty())
            assertTrue(screenOffReceivers().isEmpty())
        }

    @Test
    fun rejectedHttpRegistrationRetiresReceiverWithoutRequestingConsent() = withHost(data = screenOffSettings()) {
        ready()
        val subscribed = CompletableDeferred<Boolean>()
        http.onRegister = {
            subscribed.complete(screenOffReceivers().size == 1)
            http.requestStop()
        }
        clickStart()
        assertTrue(subscribed.awaitResult())
        // Closing delivery cannot subsequently accept a retry. Wait for publication after rejection.
        val id = http.publishServer(state = serverFailure)
        controller.state.awaitValue { it.addressServers.singleOrNull()?.serverId == id }
        assertTrue(http.acceptedAttempts.isEmpty())
        assertTrue(access.consentRequests.value.isEmpty())
        assertTrue(screenOffReceivers().isEmpty())
    }

    @Test
    fun wakeLockFollowsConfirmedCaptureAndIsReleasedBySuccessfulCleanup() {
        ShadowPowerManager.clearWakeLocks()
        val engine = ControlledMjpegEngineSession(holdStart = true)
        withHost(data = defaults().copy(behavior = StreamBehaviorSettings(keepScreenAwake = true)), engine = engine) {
            ready()
            val attempt = startAttempt(grant = true)
            awaitCapture(CaptureStatus.Active)
            assertNull(ShadowPowerManager.getLatestWakeLock())
            engine.allowStartToReturn.complete(Unit)
            awaitStatus { it.isStreaming }
            compose.waitUntil(5_000) { ShadowPowerManager.getLatestWakeLock()?.isHeld == true }
            val lock = checkNotNull(ShadowPowerManager.getLatestWakeLock())
            settings.updateData { copy(behavior = behavior.copy(keepScreenAwake = false)) }
            compose.waitUntil(5_000) { !lock.isHeld }
            settings.updateData { copy(behavior = behavior.copy(keepScreenAwake = true)) }
            compose.waitUntil(5_000) { lock.isHeld }
            engine.publish(suspendedCapture)
            controller.state.awaitValue { it.suspensionProblem != null }
            assertTrue(lock.isHeld)
            stopAndAwaitIdle(attempt)
            settingsTurn()
            assertFalse(lock.isHeld)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [FallibleScreenOffContextShadow::class, InertMjpegProjectionShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class MjpegControllerReceiverFailureTest : ControllerButtonTest() {
    @After
    fun resetReceiverFailures() {
        FallibleScreenOffContextShadow.failRegistration = false
        FallibleScreenOffContextShadow.failRemoval = false
        FallibleScreenOffContextShadow.leaked?.let { (context, receiver) ->
            FallibleScreenOffContextShadow.leaked = null
            context.unregisterReceiver(receiver)
        }
    }

    @Test
    fun failedRegistrationRejectsOnlyCurrentStart() = withHost(data = screenOffSettings()) {
        ready()
        FallibleScreenOffContextShadow.failRegistration = true
        clickStart()
        assertNull(awaitStatus { it.error != null }.error?.message)
        assertTrue(http.registrations.isEmpty())
        assertTrue(access.consentRequests.value.isEmpty())
        FallibleScreenOffContextShadow.failRegistration = false
        startAttempt()
    }

    @Test
    fun failedRegistrationWhileEnablingEndsCurrentAttempt() = withHost {
        ready()
        val attempt = startAttempt()
        FallibleScreenOffContextShadow.failRegistration = true
        settings.updateData { copy(behavior = behavior.copy(stopOnScreenOff = true)) }
        val idle = awaitStatus { it.captureAttempt == null && it.error != null }
        assertNull(idle.error?.message)
        assertEquals(listOf(attempt), access.projectionCreationFinishes)
        assertFalse(http.closed)
    }

    @Test
    fun failedRegistrationWhileEnablingStopsConfirmedCaptureWithoutSavingConsent() =
        withHost(engine = ControlledMjpegEngineSession()) {
            ready()
            startStreaming()
            FallibleScreenOffContextShadow.failRegistration = true
            settings.updateData { copy(behavior = behavior.copy(stopOnScreenOff = true)) }
            awaitIdle()
            assertNull(assertNotNull(managerObservation.status.value?.error).message)
            assertTrue(access.savedGrants.isEmpty())
            assertTrue(screenOffReceivers().isEmpty())
        }

    @Test
    fun failedRemovalPreventsReregistrationAndFailsModuleCleanup() =
        withHost(data = screenOffSettings(), cleanupExpected = false) {
            ready()
            val attempt = startAttempt()
            FallibleScreenOffContextShadow.failRemoval = true
            stopAndAwaitIdle(attempt)
            assertNotNull(managerObservation.status.value?.error)
            FallibleScreenOffContextShadow.failRemoval = false
            clickStart()
            settingsTurn()
            assertEquals(listOf(attempt), http.registrations)
            assertEquals(listOf(attempt), access.consentRequests.value)
            assertTrue(managerHandle.isAdmitted())
        }

    @Test
    fun confirmationPreservesNewerReceiverRemovalFailure() {
        val engine = ControlledMjpegEngineSession(holdStart = true)
        withHost(data = screenOffSettings(), engine = engine, cleanupExpected = false) {
            ready()
            startAttempt(grant = true)
            engine.startEntered.awaitResult()
            FallibleScreenOffContextShadow.failRemoval = true
            settings.updateData { copy(behavior = behavior.copy(stopOnScreenOff = false)) }
            awaitStatus { it.error != null }
            engine.allowStartToReturn.complete(Unit)
            val streaming = awaitStatus { it.isStreaming }
            assertNull(assertNotNull(streaming.error).message)
            assertFalse(http.closed)
        }
    }
}

@Implements(className = "android.app.ContextImpl", isInAndroidSdk = false)
internal class FallibleScreenOffContextShadow : ShadowContextImpl() {
    companion object {
        @Volatile
        var failRegistration = false

        @Volatile
        var failRemoval = false

        @Volatile
        var leaked: Pair<Context, BroadcastReceiver>? = null
    }

    @RealObject
    private lateinit var context: Context
    private val registrations = mutableSetOf<BroadcastReceiver>()

    @Implementation
    protected override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter): Intent? {
        val screenOff = filter.hasAction(Intent.ACTION_SCREEN_OFF)
        if (screenOff && failRegistration) throw SecurityException("Registration denied")
        val result = super.registerReceiver(receiver, filter)
        if (screenOff && receiver != null) registrations += receiver
        return result
    }

    @Implementation
    protected override fun unregisterReceiver(receiver: BroadcastReceiver) {
        if (receiver in registrations && failRemoval) {
            leaked = context to receiver
            throw IllegalStateException("Receiver removal failed")
        }
        super.unregisterReceiver(receiver)
        registrations -= receiver
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [InertMjpegProjectionShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
internal class MjpegControllerWarningTest : ControllerButtonTest() {
    private val warningWorker = AtomicReference<Thread?>()
    private val beforeMain = HeldCall()

    override fun testMain(eventLoop: CoroutineDispatcher): CoroutineDispatcher = object : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (warningWorker.compareAndSet(Thread.currentThread(), null)) beforeMain.hold()
            eventLoop.dispatch(context, block)
        }
    }

    @Before
    fun resetWarnings() = ShadowToast.reset()

    private suspend fun MjpegServiceTestHost.startWithWarnings(): CaptureAttemptId {
        ready()
        val attempt = startStreaming()
        awaitCapture(CaptureStatus.Active)
        settingsTurn()
        return attempt
    }

    private suspend fun MjpegServiceTestHost.sample(afterMillis: Long, slow: Boolean, clientId: Long = 1L) {
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(afterMillis))
        val info = http.info.value
        val client = info.servers.single().client(id = clientId, slow = slow, bytes = info.completedJpegBytes + 1)
        http.info.value = info.copy(
            clients = listOf(client),
            completedJpegBytes = client.completedJpegBytes,
            sampledAtElapsedRealtimeMillis = SystemClock.elapsedRealtime(),
        )
        // Delivery coalesces changes to counters and slow flags. Trigger an actual controller turn.
        settingsTurn()
        controller.state.awaitValue { it.statistics.clients == listOf(client) }
    }

    @Test
    fun continuousSlownessWarnsOnlyOnceEvenBeyondCooldown() = withHost(engine = ControlledMjpegEngineSession()) {
        startWithWarnings()
        sample(0, slow = true)
        assertEquals(0, ShadowToast.shownToastCount())
        sample(1, slow = true)
        assertEquals(1, ShadowToast.shownToastCount())
        sample(31_000, slow = true, clientId = 2L)
        assertEquals(1, ShadowToast.shownToastCount())
        assertEquals(service.getString(R.string.mjpeg_stream_skipped_frames_warning), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun newEpisodeCanWarnAtThirtySecondsWithoutAnotherRecovery() = withHost(engine = ControlledMjpegEngineSession()) {
        startWithWarnings()
        sample(1, slow = true)
        sample(1, slow = false)
        sample(29_998, slow = true)
        assertEquals(1, ShadowToast.shownToastCount())
        sample(1, slow = true)
        assertEquals(2, ShadowToast.shownToastCount())
    }

    @Test
    fun reenabledWarningsRequireFreshSample() = withHost(engine = ControlledMjpegEngineSession()) {
        startWithWarnings()
        settingsTurn { copy(behavior = behavior.copy(notifySlowViewers = false)) }
        sample(1, slow = true)
        settingsTurn { copy(behavior = behavior.copy(notifySlowViewers = true)) }
        sample(0, slow = true)
        assertEquals(0, ShadowToast.shownToastCount())
        sample(1, slow = true)
        assertEquals(1, ShadowToast.shownToastCount())
    }

    @Test
    fun cooldownStartsAtDelayedToastAndSurvivesCaptureRestart() {
        val engines = ArrayDeque(listOf(ControlledMjpegEngineSession(), ControlledMjpegEngineSession()))
        withHost(engineFactory = { _, _, _ -> engines.removeFirst() }) {
            val first = startWithWarnings()
            whileWarningPending {
                ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(5))
            }
            controller.state.awaitValue { it.statistics.clients.singleOrNull()?.isSlow == true }
            assertEquals(1, ShadowToast.shownToastCount())
            val attemptedAt = SystemClock.elapsedRealtime()
            stopAndAwaitIdle(first)
            assertNotEquals(first, startStreaming())
            awaitCapture(CaptureStatus.Active)
            settingsTurn()
            // The triggering sample is over 30 seconds old, but the actual display attempt is still in cooldown.
            sample(attemptedAt + 29_999 - SystemClock.elapsedRealtime(), slow = true)
            assertEquals(1, ShadowToast.shownToastCount())
            sample(1, slow = true)
            assertEquals(2, ShadowToast.shownToastCount())
        }
    }

    @Test
    fun suppressionBeforeToastDoesNotConsumeCooldown() = checkDelayedWarning(recoverBeforeToast = false)

    @Test
    fun recoveryBeforeToastRejectsThePreviousGeneration() = checkDelayedWarning(recoverBeforeToast = true)

    private suspend fun MjpegServiceTestHost.whileWarningPending(block: suspend () -> Unit) {
        val server = http.info.value.servers.single()
        // Prime a consumer so changing only its slow flag does not enqueue a second refresh.
        sample(1, slow = false)
        http.onConfiguration = {
            http.onConfiguration = {}
            ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(1))
            http.info.value = http.info.value.copy(
                clients = listOf(server.client(slow = true)),
                sampledAtElapsedRealtimeMillis = SystemClock.elapsedRealtime(),
            )
            // From here the same turn dispatches its final warning check before publishing UI or status.
            warningWorker.set(Thread.currentThread())
        }
        try {
            settingsTurn()
            beforeMain.entered.awaitResult()
            block()
        } finally {
            beforeMain.resume()
        }
    }

    private fun checkDelayedWarning(recoverBeforeToast: Boolean) {
        val engine = ControlledMjpegEngineSession()
        withHost(engine = engine) {
            startWithWarnings()
            whileWarningPending {
                engine.publish(suspendedCapture)
                awaitCapture(CaptureStatus.Suspended)
                if (recoverBeforeToast) {
                    engine.publish(activeCapture)
                    awaitCapture(CaptureStatus.Active)
                }
            }
            if (recoverBeforeToast) {
                // The UI can skip suspension. The second turn waits for the first to set the new watermark.
                settingsTurn()
                settingsTurn()
            } else {
                controller.state.awaitValue { it.suspensionProblem != null }
                engine.publish(activeCapture)
                controller.state.awaitValue { it.suspensionProblem == null }
            }
            assertEquals(0, ShadowToast.shownToastCount())
            sample(1, slow = true)
            assertEquals(1, ShadowToast.shownToastCount())
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [InertMjpegProjectionShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class MjpegControllerSettingsTest : ControllerButtonTest() {
    @Test
    fun changingOnlyTheInactiveImageReconfiguresHttpDuringConsent() = withHost {
        ready()
        val attempt = startAttempt()
        val initial = http.initialConfiguration.awaitResult()
        val fallback = StreamBehaviorSettings.PostStopImage.LastAvailableFrame
        // settingsTurn also edits the page title, which would trigger an update on its own.
        settings.updateData { copy(behavior = behavior.copy(postStopImage = fallback)) }
        assertEquals(initial.copy(postStop = fallback), http.configuration.awaitValue { it?.postStop == fallback })
        assertEquals(1, http.configurationUpdates.get())
        stopAndAwaitIdle(attempt)
    }

    @Test
    fun rejectedDeferredAccessUpdateClosesModuleAfterCaptureCleanup() = withHost {
        ready()
        val attempt = startAttempt()
        val replacement = SecretValue("654321")
        settingsTurn { copy(access = access.copy(pinEnabled = true, pin = replacement)) }
        val beforeStop = checkNotNull(http.configuration.value)
        assertFalse(beforeStop.access.pinEnabled)
        val updates = http.configurationUpdates.get()

        // The marker was accepted during consent. Reject only the deferred update on cleanup.
        http.acceptConfiguration = false
        controller.requestStreamStop(attempt)
        awaitFailure()
        assertEquals(updates + 1, http.configurationUpdates.get())
        assertEquals(beforeStop, http.configuration.value)
        assertNull(controller.state.value.appliedPin)
        assertEquals(MjpegSettings.EditPolicy.LiveOnly, controller.state.value.editPolicy)
        assertEquals(replacement, settings.data.first().access.pin)
    }

    @Test
    fun consentDefersPortAndCredentialsWhileApplyingLiveSettings() {
        val initial = AccessSettings(true, AccessSettings.PinPolicy.Permanent, SecretValue("000007"))
        val replacement = SecretValue("001234")
        withHost(data = defaults().copy(access = initial)) {
            ready()
            val attempt = startAttempt()
            assertTrue(controller.state.value.hidePinOnCapture)
            settings.updateData { copy(access = access.copy(hidePinOnCaptureStart = false)) }
            controller.state.awaitValue { !it.hidePinOnCapture }
            assertEquals(0, http.configurationUpdates.get())
            settings.updateData {
                copy(
                    network = network.copy(filter = vpnOnly, httpPort = 9000),
                    access = access.copy(pin = replacement),
                    behavior = behavior.copy(postStopImage = StreamBehaviorSettings.PostStopImage.LastAvailableFrame),
                    web = web.copy(title = "Live"),
                )
            }
            val applied = checkNotNull(http.configuration.awaitValue { it?.web?.title == "Live" })
            assertEquals(StreamBehaviorSettings.PostStopImage.LastAvailableFrame, applied.postStop)
            assertTrue(applied.access.pin == initial.pin)
            assertEquals(ControlledHttpDelivery.Plan(emptyList(), 8080), http.currentPlan)
            assertTrue(controller.state.awaitValue { it.addressServers.isEmpty() }.appliedPin == initial.pin)
            stopAndAwaitIdle(attempt)
            assertTrue(controller.state.value.appliedPin == replacement)
            assertTrue(http.configuration.value?.access?.pin == replacement)
            assertEquals(9000, http.currentPlan.port)
        }
    }

    @Test
    fun latestDeferredSetupAppliesOnlyAfterSuccessfulCleanup() {
        val first = ControlledMjpegEngineSession(holdStop = true)
        val second = ControlledMjpegEngineSession()
        val modes = CopyOnWriteArrayList<JpegBackendMode>()
        val engines = ArrayDeque(listOf(first, second))
        withHost(engine = first, engineFactory = { _, _, mode ->
            modes += mode
            engines.removeFirst()
        }) {
            ready()
            val attempt = startStreaming()
            settingsTurn {
                copy(
                    image = image.copy(jpegQuality = 45, jpegBackendMode = JpegBackendMode.FrameworkOnly),
                    network = network.copy(httpPort = 9000),
                    access = access.copy(pinEnabled = true, pin = SecretValue("123456")),
                )
            }
            first.awaitQuality(45)
            assertEquals(MjpegSettings.EditPolicy.LiveOnly, controller.state.value.editPolicy)
            assertEquals(JpegBackendMode.Auto, modes.single())
            assertEquals(8080, http.currentPlan.port)
            assertFalse(checkNotNull(http.configuration.value).access.pinEnabled)
            controller.requestStreamStop(attempt)
            first.stopEntered.awaitResult()
            settingsTurn {
                copy(
                    image = image.copy(jpegQuality = 71),
                    network = network.copy(httpPort = 9100),
                    access = access.copy(pin = SecretValue("654321")),
                )
            }
            assertEquals(MjpegSettings.EditPolicy.LiveOnly, controller.state.value.editPolicy)
            assertEquals(8080, http.currentPlan.port)
            first.allowStopToReturn.complete(Unit)
            awaitIdle()
            assertFalse(71 in first.qualityUpdates)
            assertTrue(first.parameterUpdates.isEmpty())
            assertEquals(9100, http.currentPlan.port)
            assertTrue(http.configuration.value?.access?.pin == SecretValue("654321"))
            http.publishServer(port = 9100)
            startStreaming()
            assertEquals(71, second.qualityUpdates.single())
            assertEquals(JpegBackendMode.FrameworkOnly, modes.last())
        }
    }

    @Test
    fun newPinIsPreparedOnceBeforeFirstHttpConfiguration() {
        val old = SecretValue("000007")
        val initial = AccessSettings(true, AccessSettings.PinPolicy.NewOnModuleStart, old)
        withHost(data = defaults().copy(access = initial)) {
            ready()
            val prepared = assertNotNull(http.initialConfiguration.awaitResult().access.pin)
            assertTrue(prepared != old && settings.data.first().access.pin == prepared)
            stopAndAwaitIdle(startAttempt())
            startAttempt()
            settingsTurn()
            assertTrue(settings.data.first().access.pin == prepared)
            assertTrue(http.configuration.value?.access?.pin == prepared)
        }
    }

    @Test
    fun permanentPinReachesInitialConfigurationUnchanged() {
        val initial = AccessSettings(true, AccessSettings.PinPolicy.Permanent, SecretValue("000007"))
        withHost(data = defaults().copy(access = initial)) {
            assertEquals(initial, http.initialConfiguration.awaitResult().access)
            assertEquals(initial, settings.data.first().access)
        }
    }

    @Test
    fun enablingProtectionGeneratesMissingPin() = enableProtection(null)

    @Test
    fun enablingProtectionKeepsExistingPin() = enableProtection(SecretValue("000007"))

    private fun enableProtection(saved: SecretValue?) {
        val initial = AccessSettings(false, AccessSettings.PinPolicy.NewOnModuleStart, saved)
        withHost(data = defaults().copy(access = initial)) {
            assertEquals(initial, http.initialConfiguration.awaitResult().access)
            settings.updateData { copy(access = access.copy(pinEnabled = true)) }
            val appliedAccess = checkNotNull(http.configuration.awaitValue { it?.access?.pinEnabled == true }).access
            val pin = assertNotNull(appliedAccess.pin)
            if (saved != null) assertTrue(pin == saved)
            assertEquals(appliedAccess, settings.data.first().access)
        }
    }
}

private suspend fun MjpegServiceTestHost.publishSample(
    at: Long,
    total: Long,
    bytes: Long,
    extraBytes: Long? = null,
): UiController.Statistics {
    val info = http.info.value
    val server = info.servers.single()
    // Metadata triggers a refresh even when only the counters changed. Keep the listener and client identities stable.
    val index = info.completedJpegs + 1
    val address = NetworkAddress(wifi.id, wifi.ip, "sample$index", wifi.interfaceType)
    val format = if (index % 2L == 0L) HttpDelivery.MediaFormat.Jpeg else HttpDelivery.MediaFormat.Mjpeg
    val clients = buildList {
        add(server.client(bytes = bytes).copy(format = format))
        if (extraBytes != null) add(server.client(2, extraBytes))
    }
    http.info.value = info.copy(
        servers = listOf(server.copy(address = address)),
        clients = clients,
        completedJpegs = index,
        completedJpegBytes = total,
        sampledAtElapsedRealtimeMillis = at,
    )
    return controller.state.awaitValue { it.statistics.clients == clients }.statistics
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
internal class MjpegControllerStatisticsTest : ControllerHostTest() {
    @Test
    fun ratesRequireDistinctPositiveSamplesAndMatchingClients() = withHost {
        awaitListener()
        suspend fun sample(time: Long, total: Long, bytes: Long, expected: Double?, rates: Map<Long, Double>, extra: Long? = null) {
            val result = publishSample(time, total, bytes, extra)
            assertEquals(expected, result.outgoingBytesPerSecond)
            assertEquals(rates, result.clientBytesPerSecond)
        }

        sample(0, 100, 50, null, emptyMap())
        sample(1000, 300, 100, null, emptyMap())
        sample(1000, 900, 700, null, emptyMap())
        sample(2000, 500, 240, 200.0, mapOf(1L to 140.0))
        sample(2000, 999, 999, 200.0, mapOf(1L to 140.0))
        sample(0, 880, 880, 200.0, mapOf(1L to 140.0))
        sample(2500, 750, 300, 500.0, mapOf(1L to 120.0), extra = 50)
        sample(3500, 950, 350, 200.0, mapOf(1L to 50.0, 2L to 60.0), extra = 110)
        sample(4500, 1050, 400, 100.0, mapOf(1L to 50.0))
        sample(5500, 1250, 500, 200.0, mapOf(1L to 100.0), extra = 150)

        // Defensive inputs. Each distinct positive timestamp becomes the next baseline, even after regression.
        sample(5000, 1400, 550, null, emptyMap())
        sample(6000, 1550, 590, 150.0, mapOf(1L to 40.0))
        sample(7000, 1200, 620, null, mapOf(1L to 30.0))
        sample(8000, 1250, 10, 50.0, emptyMap())
        sample(9000, 1250, 10, 0.0, mapOf(1L to 0.0))
    }

    @Test
    fun historyReplacesSameSecondSkipsGapsAndExpiresAtSixtySeconds() = withHost {
        awaitListener()
        advance(1500L - SystemClock.elapsedRealtime() % 1000L)
        publishSample(1000, 100, 10)
        val first = publishSample(2000, 300, 20).history.last()
        assertEquals(200.0, first.outgoingBytesPerSecond)
        val changed = publishSample(3000, 700, 30).history
        val point = changed.single { it.atElapsedRealtimeMillis / 1000L == first.atElapsedRealtimeMillis / 1000L }
        assertEquals(400.0, point.outgoingBytesPerSecond)
        assertNull(point.fps)
        advance(5000)
        val gap = publishSample(4000, 1200, 40).history
        assertEquals(changed.size + 1, gap.size)
        assertEquals(5000L, gap.last().atElapsedRealtimeMillis - point.atElapsedRealtimeMillis)
        advance(54_999)
        assertTrue(point in publishSample(5000, 1800, 50).history)
        advance(1)
        val expired = publishSample(6000, 2500, 60).history
        assertFalse(point in expired)
        assertTrue(gap.last() in expired)
    }

    @Test
    fun historyKeepsOnlySixtyPointsEvenWithinOneMinute() = withHost {
        awaitListener()
        advance(1500L - SystemClock.elapsedRealtime() % 1000L)
        val first = publishSample(1000, 100, 10).history.last()
        val points = (1L..60L).map { index ->
            advance(if (index == 1L) 500L else 1000L)
            publishSample(1000 + index * 1000, 100 + index * 100, 10 + index * 10).history.last()
        }
        assertEquals(59_500L, points.last().atElapsedRealtimeMillis - first.atElapsedRealtimeMillis)
        assertEquals(points, controller.state.value.statistics.history)
    }

    private fun advance(millis: Long) = ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(millis))
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [InertMjpegProjectionShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class MjpegControllerCioTest : ControllerButtonTest() {
    @Test
    fun stopRestoresPlaceholderOnSameCioListener() {
        val engine = ControlledMjpegEngineSession()
        withCio(engine) { delivery, server, logo ->
            val attempt = startStreaming()
            val expected = byteArrayOf(-1, -40, 0x11, 0x22, -1, -39)
            val borrowed = expected.copyOf()
            engine.deliver(borrowed)
            borrowed.fill(0)
            val live = requestHttpJpeg(server.port)
            assertEquals(200, live.status)
            assertContentEquals(expected, live.bytes)
            stopAndAwaitIdle(attempt)
            assertEquals(listOf(server), delivery.info.value.servers)
            val placeholder = requestHttpJpeg(server.port)
            assertEquals(200, placeholder.status)
            assertContentEquals(logo, placeholder.bytes)
        }
    }

    @Test
    fun appliedLinkChangesOnlyAfterSuccessfulCleanup() {
        val engine = ControlledMjpegEngineSession(holdStop = true)
        val initial = AccessSettings(true, AccessSettings.PinPolicy.Permanent, SecretValue("123456"))
        withCio(engine, initial) { delivery, server, logo ->
            val endpoint = URI("http://127.0.0.1:${server.port}/jpeg")
            fun appliedUrl(): URI {
                val url = assertNotNull(controller.state.value.addressServers.single().accessUrl).value
                val token = assertNotNull(delivery.appliedToken)
                assertTrue(url == "http://127.0.0.1:${server.port}/?token=${token.value}")
                return URI(url)
            }

            fun exchange(link: URI): String {
                val response = requestViewer(link, logo.size)
                assertEquals(303, response.status)
                return assertNotNull(response.cookie).substringBefore(';')
            }

            val previous = appliedUrl()
            val cookie = exchange(previous)
            assertViewerJpeg(endpoint, logo, cookie)
            val attempt = startStreaming()
            assertTrue(controller.state.value.hidePinOnCapture)
            val replacement = SecretValue("654321")
            settings.updateData { copy(access = access.copy(pin = replacement, hidePinOnCaptureStart = false)) }
            val deferred = controller.state.awaitValue { it.action == UiController.Action.Stop(attempt) && !it.hidePinOnCapture }
            assertTrue(settings.data.first().access.pin == replacement)
            assertTrue(deferred.appliedPin == initial.pin)
            assertTrue(previous == appliedUrl())
            assertViewerJpeg(endpoint, logo, cookie)

            controller.requestStreamStop(attempt)
            engine.stopEntered.awaitResult()
            val stopping = controller.state.awaitValue { it.action == UiController.Action.Busy }
            assertTrue(stopping.appliedPin == initial.pin)
            assertTrue(previous == appliedUrl())
            val oldTokenRequest = endpoint.resolve("/jpeg?${previous.rawQuery}")
            assertViewerJpeg(oldTokenRequest, logo)
            engine.allowStopToReturn.complete(Unit)
            controller.state.awaitValue { it.action == UiController.Action.Start(true) && it.appliedPin == replacement }
            val successor = appliedUrl()
            assertTrue(previous != successor)
            assertEquals(403, requestViewer(oldTokenRequest, logo.size).status)
            assertEquals(403, requestViewer(endpoint, logo.size, cookie).status)
            assertViewerJpeg(endpoint, logo, exchange(successor))
        }
    }

    private fun withCio(
        engine: ControlledMjpegEngineSession,
        access: AccessSettings = AccessSettings(),
        block: suspend MjpegServiceTestHost.(KtorHttpDelivery, HttpDelivery.ServerInfo, ByteArray) -> Unit,
    ) {
        val loopback = InetAddress.getByName("127.0.0.1")
        val port = ServerSocket(0, 1, loopback).use { it.localPort }
        val data = defaults().copy(network = NetworkSettings(filter = allIpv4, httpPort = port), access = access)
        val realDelivery = KtorHttpDelivery(httpTestContext())
        try {
            withHost(data = data, engine = engine, delivery = realDelivery) {
                monitor.state.value = inventory(httpTestAddress())
                val listening = realDelivery.awaitHttpInfo { it.servers.singleOrNull()?.state == HttpDelivery.ServerState.Listening }
                controller.state.awaitValue { it.action == UiController.Action.Start(true) }
                showButton()
                val logo = service.assets.open("mjpeg/screenstream-logo.jpg").use { it.readBytes() }
                block(realDelivery, listening.servers.single(), logo)
                assertNull(realDelivery.info.value.fatalCause)
                assertFalse(managerObservation.failed.isCompleted)
            }
            // Only controller cleanup can have released this listener at this point.
            ServerSocket().use { socket ->
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(loopback, port))
            }
        } catch (failure: Throwable) {
            val failures = MjpegTestFailures(failure)
            runBlocking { failures.attempt { realDelivery.stopHttpTestDelivery() } }
            failures.rethrow()
        }
    }

    private fun assertViewerJpeg(url: URI, expected: ByteArray, cookie: String? = null) {
        val response = requestViewer(url, expected.size, cookie)
        assertEquals(200, response.status)
        assertContentEquals(expected, response.bytes)
    }

    private fun requestViewer(url: URI, maximumBodyBytes: Int, cookie: String? = null): ViewerResponse {
        val connection = url.toURL().openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 5_000
            connection.readTimeout = 5_000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Connection", "close")
            cookie?.let { connection.setRequestProperty("Cookie", it) }
            val status = connection.responseCode
            val input = if (status >= 400) connection.errorStream else connection.inputStream
            val bytes = input?.use { it.readNBytes(maximumBodyBytes + 1) } ?: byteArrayOf()
            check(bytes.size <= maximumBodyBytes)
            return ViewerResponse(status, connection.getHeaderField("Set-Cookie"), bytes)
        } finally {
            connection.disconnect()
        }
    }

    private class ViewerResponse(val status: Int, val cookie: String?, val bytes: ByteArray)
}
