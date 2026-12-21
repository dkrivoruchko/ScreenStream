package io.screenstream.mjpeg

import android.content.BroadcastReceiver
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModule.CaptureAttemptId
import io.screenstream.core.networkaddress.AddressCategory
import io.screenstream.core.networkaddress.AddressFamily
import io.screenstream.core.networkaddress.InterfaceType
import io.screenstream.core.networkaddress.NetworkAddress
import io.screenstream.core.networkaddress.NetworkAddressFilter
import io.screenstream.core.networkaddress.NetworkAddressMonitor
import io.screenstream.mjpeg.http.HttpDelivery
import io.screenstream.mjpeg.settings.IsolatedSettingsContext
import io.screenstream.mjpeg.settings.MjpegSettings
import io.screenstream.mjpeg.settings.StreamBehaviorSettings
import io.screenstream.mjpeg.settings.WebPageSettings
import io.screenstream.mjpeg.settings.seedSettings
import io.screenstream.mjpeg.ui.MjpegTestTheme
import io.screenstream.mjpeg.ui.UiController
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.rules.TestRule
import org.junit.runners.model.Statement
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid
import io.screenstream.mjpeg.MjpegCaptureSession.State.Status as CaptureStatus

internal val wifi = address()
internal val allIpv4 = NetworkAddressFilter(setOf(AddressFamily.Ipv4), InterfaceType.entries.toSet(), AddressCategory.entries.toSet())
internal val vpnOnly = NetworkAddressFilter(setOf(AddressFamily.Ipv4), setOf(InterfaceType.Vpn), AddressCategory.entries.toSet())
internal val serverFailure = HttpDelivery.ServerState.Failed(HttpDelivery.ServerFailure.AddressUnavailable, attempts = 3)

internal fun address(index: Int = 1, type: InterfaceType = InterfaceType.Wifi, ip: String = "192.168.1.${index + 1}") =
    NetworkAddress(InetAddress.getByName(ip), "test$index", type)

internal fun snapshot(vararg addresses: NetworkAddress, discovering: Boolean = false) =
    NetworkAddressMonitor.State(addresses.toList(), isDiscovering = discovering)

internal fun defaults() = MjpegSettings.Data(web = WebPageSettings(title = "Controller"))

internal suspend fun <T> StateFlow<T>.awaitValue(predicate: (T) -> Boolean): T = withTimeout(5.seconds) { first(predicate) }
internal suspend fun <T> Deferred<T>.awaitResult(): T = withTimeout(10.seconds) { await() }

internal suspend fun MjpegServiceTestHost.awaitStatus(predicate: (StreamingModule.Status) -> Boolean): StreamingModule.Status =
    checkNotNull(managerObservation.status.awaitValue { it != null && predicate(it) })

internal suspend fun MjpegServiceTestHost.awaitIdle() {
    controller.state.awaitValue { it.action is UiController.Action.Start && it.editPolicy == MjpegSettings.EditPolicy.All }
    awaitStatus { it.captureAttempt == null }
}

internal suspend fun MjpegServiceTestHost.stopAndAwaitIdle(attempt: CaptureAttemptId) {
    controller.requestStreamStop(attempt)
    awaitIdle()
}

internal fun ControlledHttpDelivery.publishServer(
    address: NetworkAddress = wifi,
    port: Int = 8080,
    state: HttpDelivery.ServerState = HttpDelivery.ServerState.Listening,
): Uuid {
    val serverId = Uuid.random()
    info.value = info.value.copy(servers = listOf(HttpDelivery.ServerInfo(serverId, address.ipKey, port, state)))
    return serverId
}

/** Retry and bind progress belong to the existing incarnation. publishServer installs a replacement. */
internal fun ControlledHttpDelivery.updateServerState(state: HttpDelivery.ServerState) {
    val snapshot = info.value
    info.value = snapshot.copy(servers = listOf(snapshot.servers.single().copy(state = state)))
}

internal suspend fun MjpegServiceTestHost.awaitListener(address: NetworkAddress = wifi, port: Int = 8080) {
    http.initialConfiguration.awaitResult()
    awaitStatus { it.captureAttempt == null }
    monitor.publish(snapshot(address))
    http.plans.awaitValue { it.lastOrNull() == ControlledHttpDelivery.Plan(listOf(address), port) }
    val id = http.publishServer(address, port)
    controller.state.awaitValue { it.action == UiController.Action.Start(true) && it.addressServers.singleOrNull()?.serverId == id }
}

// The change is submitted after the command. A new HTTP snapshot alone may be read by an earlier turn.
internal suspend fun MjpegServiceTestHost.settingsTurn(transform: MjpegSettings.Data.() -> MjpegSettings.Data = { this }) {
    val marker = Uuid.random().toString()
    settings.updateData { transform().let { it.copy(web = it.web.copy(title = marker)) } }
    http.configuration.awaitValue { it?.web?.title == marker }
}

internal suspend fun MjpegServiceTestHost.awaitFailure() {
    managerObservation.failed.awaitResult()
    http.stopEntered.awaitResult()
    if (monitor.started.value) monitor.closeEntered.awaitResult()
    assertFalse(managerHandle.isAdmitted())
}

internal suspend fun MjpegServiceTestHost.assertServiceStopPending() {
    // Let Main process stopSelf while the capture cleanup gate is still held.
    assertNull(withTimeoutOrNull(250.milliseconds) { awaitStopRequested() }, "Service stopped before capture cleanup")
}

// Used only by synchronous callbacks on worker threads. Never block Main on a latch.
internal class HeldCall {
    val entered = CompletableDeferred<Unit>()
    private val release = CountDownLatch(1)

    fun hold() {
        entered.complete(Unit)
        check(release.await(15, TimeUnit.SECONDS)) { "Test did not release the operation" }
    }

    fun resume() = release.countDown()
}

internal suspend fun MjpegServiceTestHost.duringConfiguration(block: suspend () -> Unit) {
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

internal fun MjpegServiceTestHost.assertPending(attempt: CaptureAttemptId) {
    assertEquals(attempt, managerObservation.status.value?.captureAttempt)
    assertEquals(ControlledHttpDelivery.Capture(attempt, CaptureStatus.WaitingForPermission), http.capture.value)
    assertFalse(access.projectionCreationFinishes.contains(attempt))
}

internal val suspendedCapture = MjpegEngineState(MjpegEngineState.Phase.Suspended, ScreenCaptureProblem.CaptureUnavailable)
internal val activeCapture = MjpegEngineState(MjpegEngineState.Phase.Active)

internal suspend fun MjpegServiceTestHost.awaitCapture(status: CaptureStatus) {
    http.capture.awaitValue { it?.status == status }
}

internal fun HttpDelivery.ServerInfo.client(id: Long = 1L, bytes: Long = 0L, slow: Boolean = false) =
    HttpDelivery.ClientInfo(id, "198.51.100.2", 4000 + id.toInt(), this.id, HttpDelivery.MediaFormat.Mjpeg, slow, bytes)

internal fun screenOffSettings() = defaults().copy(behavior = StreamBehaviorSettings(stopOnScreenOff = true))

internal fun screenOffReceivers(): List<BroadcastReceiver> =
    shadowOf(RuntimeEnvironment.getApplication()).registeredReceivers.filter { it.intentFilter.hasAction(Intent.ACTION_SCREEN_OFF) }
        .map { it.broadcastReceiver }

internal suspend fun MjpegServiceTestHost.publishSample(
    at: Long,
    total: Long,
    bytes: Long,
    extraBytes: Long? = null,
): UiController.Statistics {
    val info = http.info.value
    val server = info.servers.single()
    val index = info.completedJpegs + 1
    val format = if (index % 2L == 0L) HttpDelivery.MediaFormat.Jpeg else HttpDelivery.MediaFormat.Mjpeg
    val clients = buildList {
        add(server.client(bytes = bytes).copy(format = format))
        if (extraBytes != null) add(server.client(2, extraBytes))
    }
    http.info.value = info.copy(
        clients = clients,
        completedJpegs = index,
        completedJpegBytes = total,
        sampledAtElapsedRealtimeMillis = at,
    )
    settingsTurn()
    return controller.state.awaitValue { it.statistics.clients == clients }.statistics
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

    // The lifecycle collector needs Main on the runBlocking event loop as well as Compose frames.
    protected suspend fun awaitUi(condition: () -> Boolean) = withTimeout(5.seconds) {
        do {
            yield()
            compose.waitForIdle()
        } while (!condition())
    }

    protected suspend fun MjpegServiceTestHost.showButton(withAccess: Boolean = false) {
        compose.setContent {
            MjpegTestTheme {
                controller.Content { ui ->
                    Column {
                        ui.CaptureActionButton(allowStart = true)
                        if (withAccess) ui.sections.firstOrNull { it.id == "settings-access" }?.content?.invoke()
                    }
                }
            }
        }
        if (withAccess) {
            val group = hasText(compose.activity.getString(R.string.mjpeg_pref_access_group))
            awaitUi { compose.onAllNodes(group).fetchSemanticsNodes().size == 1 }
            compose.onNode(group).performClick()
        }
    }

    protected fun togglePinProtection() {
        compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_access_protection)).performClick()
    }

    protected suspend fun MjpegServiceTestHost.awaitStart(enabled: Boolean) {
        val label = hasText(compose.activity.getString(R.string.mjpeg_stream_start_capture))
        val button = label and (if (enabled) isEnabled() else isNotEnabled())
        awaitUi {
            controller.state.value.action == UiController.Action.Start(enabled) &&
                    compose.onAllNodes(button).fetchSemanticsNodes().size == 1
        }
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
