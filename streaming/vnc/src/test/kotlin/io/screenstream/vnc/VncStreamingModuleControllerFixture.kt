package io.screenstream.vnc

import android.content.Context
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjection
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkObject
import io.mockk.verify
import io.screenstream.analytics.StreamingSessionAnalyticsFactory
import io.screenstream.capture.ScreenCaptureDiagnosticEvent
import io.screenstream.capture.ScreenCaptureSession
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.core.capture.ScreenCaptureAccess
import io.screenstream.core.capture.ScreenCaptureAccess.ConsentResult
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModule.CaptureAttemptId
import io.screenstream.core.module.StreamingModule.Status
import io.screenstream.core.module.StreamingModuleNotifications
import io.screenstream.core.networkaddress.AddressCategory
import io.screenstream.core.networkaddress.AddressFamily
import io.screenstream.core.networkaddress.InterfaceType
import io.screenstream.core.networkaddress.NetworkAddress
import io.screenstream.core.networkaddress.NetworkAddressFilter
import io.screenstream.core.networkaddress.NetworkAddressMonitor
import io.screenstream.core.networkaddress.NetworkAddressMonitor.State
import io.screenstream.shared.logging.Logger
import io.screenstream.vnc.settings.NetworkSettings
import io.screenstream.vnc.settings.VncSettings
import io.screenstream.vnc.settings.VncSettings.EditPolicy
import io.screenstream.vnc.ui.UiController
import io.screenstream.vnc.ui.UiController.Action
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RuntimeEnvironment
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

internal class VncTestManager : StreamingModule.Controller.ManagerHandle {
    override val instanceId = StreamingModule.InstanceId(StreamingModule.Id("VNC"))
    override val foregroundSlot = StreamingModuleNotifications.ForegroundSlot(500)
    val reports = CopyOnWriteArrayList<Status>()
    val failures = CopyOnWriteArrayList<Int?>()
    val firstFailure = CompletableDeferred<Unit>()
    private val updates = Channel<Status>(Channel.UNLIMITED)

    @Volatile
    var admitted = true
    var onFailure: () -> Unit = {}

    override fun isAdmitted(): Boolean = admitted

    override fun reportStatus(status: Status, heartbeatAtUptimeMillis: Long) {
        reports.add(status)
        updates.trySend(status)
    }

    suspend fun awaitStatus(matches: (Status) -> Boolean): Status {
        while (true) {
            val status = updates.receive()
            if (matches(status)) return status
        }
    }

    override fun reportTerminalFailure(messageResource: Int?) {
        failures.add(messageResource)
        onFailure()
        firstFailure.complete(Unit)
    }
}

internal class VncTestMonitor(
    private val initial: State = State(),
    private val onClose: suspend () -> Unit = {},
) : NetworkAddressMonitor {
    override val state = MutableStateFlow(initial)
    val filters = CopyOnWriteArrayList<NetworkAddressFilter>()
    val closes = AtomicInteger()

    override fun updateFilter(filter: NetworkAddressFilter) {
        filters.add(filter)
        state.value = initial.copy(addresses = initial.addresses.filter(filter::matches))
    }

    override suspend fun close() {
        closes.incrementAndGet()
        state.value = State(isDiscovering = false, isClosed = true)
        onClose()
    }
}

internal object SilentVncLogger : Logger {
    override fun log(level: Logger.Level, tag: String, msg: String, cause: Throwable?) = Unit
}

internal fun vncHostBindings() = module {
    factory<Logger> { SilentVncLogger }
    single<StreamingSessionAnalyticsFactory> { mockk<StreamingSessionAnalyticsFactory>(relaxed = true) }
    // Core's Service requires this host binding even though the fixture mocks the Service.
    single<StreamingModuleNotifications> { mockk<StreamingModuleNotifications>() }
}

/** The store serializes transactions, but each collection can lag behind the last committed write. */
internal class VncControllerStore(port: Int) {
    class Write(val policy: EditPolicy, val proposed: VncSettings.Data) {
        val committed = CompletableDeferred<Boolean>()

        fun commit(cancelAfterCommit: Boolean = false) {
            committed.complete(cancelAfterCommit)
        }

        fun fail(cause: Throwable) {
            committed.completeExceptionally(cause)
        }
    }

    private val mutex = Mutex()
    private val writes = Channel<Write>(Channel.UNLIMITED)
    val collections = Channel<Channel<VncSettings.Data>>(Channel.UNLIMITED)
    val settings = mockk<VncSettings>()
    var saved = VncSettings.Data(
        network = NetworkSettings(
            filter = NetworkAddressFilter(setOf(AddressFamily.Ipv4), setOf(InterfaceType.Other), setOf(AddressCategory.Loopback)),
            port = port,
        )
    )
        private set

    init {
        every { settings.data } returns flow {
            val observations = Channel<VncSettings.Data>(Channel.UNLIMITED)
            collections.send(observations)
            for (item in observations) emit(item)
        }
        coEvery { settings.updateData(any(), any()) } coAnswers {
            val policy = firstArg<() -> EditPolicy>()
            val transform = secondArg<VncSettings.Data.() -> VncSettings.Data>()
            mutex.withLock {
                val proposed = saved.transform()
                val write = Write(policy(), proposed)
                writes.send(write)
                val cancelled = write.committed.await()
                saved = proposed
                if (cancelled) throw CancellationException("Committed before cancellation")
            }
        }
    }

    suspend fun nextWrite(expected: EditPolicy): Write = writes.receive().also { assertEquals(expected, it.policy) }
}

internal class VncTestConsent(val attempt: CaptureAttemptId, val job: Job, val published: UiController.State) {
    val result = CompletableDeferred<ConsentResult>()

    fun grant(): ScreenCaptureAccess.Grant {
        val grant = mockk<ScreenCaptureAccess.Grant>()
        result.complete(ConsentResult.Granted(grant))
        return grant
    }
}

internal class VncControllerEngine {
    val states = MutableStateFlow<ScreenCaptureState>(ScreenCaptureState.Starting)
    val stats = mockk<ScreenCaptureStats>()
    val stopRequested = CompletableDeferred<Unit>()
    val shutdown = CompletableDeferred<ScreenCaptureState.Terminal>()
    val session = mockk<ScreenCaptureSession> {
        every { state } returns states
        every { diagnosticEvents } returns MutableSharedFlow<ScreenCaptureDiagnosticEvent>()
        every { this@mockk.stats } returns MutableStateFlow(this@VncControllerEngine.stats)
        coEvery { start(any()) } coAnswers {
            states.value = mockk<ScreenCaptureState.Active>()
            ScreenCaptureStart.Ready
        }
        every { requestStop() } answers { stopRequested.complete(Unit) }
        coEvery { awaitStopped() } coAnswers { shutdown.await() }
    }

    fun finish(stopReason: ScreenCaptureStopReason = ScreenCaptureStopReason.Requested) {
        shutdown.complete(mockk<ScreenCaptureState.Stopped> { every { reason } returns stopReason })
    }
}

internal class VncControllerFixture(onMonitorClose: suspend () -> Unit) {
    val ip: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val address = NetworkAddress(ip, "lo", InterfaceType.Other)
    val monitor = VncTestMonitor(State(listOf(address), isDiscovering = false), onMonitorClose)
    val initialFilters = CopyOnWriteArrayList<NetworkAddressFilter>()
    var monitorFailure: Exception? = null
    val manager = VncTestManager()
    val store = VncControllerStore(ServerSocket(0, 1, ip).use { it.localPort })
    lateinit var observations: Channel<VncSettings.Data>
    val service = mockk<VncStreamingModuleService>()
    val serviceStopping = CompletableDeferred<Unit>()
    val access = mockk<ScreenCaptureAccess>()
    val consent = Channel<VncTestConsent>(Channel.UNLIMITED)
    val notifications = Channel<Pair<CaptureAttemptId, Boolean>>(Channel.UNLIMITED)
    private val engines = mutableListOf<VncControllerEngine>()
    val controller = VncStreamingModuleController(manager, service, lazyOf(store.settings), access) { _, filter ->
        monitorFailure?.let { throw it }
        initialFilters.add(filter)
        monitor
    }
    val state = controller.state

    init {
        every { service.applicationContext } returns RuntimeEnvironment.getApplication()
        every { service.resources } returns RuntimeEnvironment.getApplication().resources
        every { service.getSystemService(DisplayManager::class.java) } returns null
        every { service.closeForegroundAdmission() } just runs
        coEvery { service.stopAndAwaitDestruction() } coAnswers {
            serviceStopping.complete(Unit)
            true
        }
        coEvery { service.leaveCaptureForeground(any()) } just runs
        coEvery { service.updateCaptureNotification(any(), any()) } coAnswers {
            notifications.send(firstArg<CaptureAttemptId>() to secondArg<Boolean>())
        }
        every { access.finishProjectionCreation(any()) } just runs
        every { access.saveConsentForReuse(any()) } just runs
        coEvery { access.requestConsent(any(), any(), any()) } coAnswers {
            val pending = VncTestConsent(firstArg(), secondArg(), state.value)
            consent.send(pending)
            pending.result.await()
        }
    }

    suspend fun open() {
        controller.startModule()
        val rotation = store.nextWrite(EditPolicy.All)
        assertNotNull(rotation.proposed.access.vncAuth.password)
        assertNotNull(rotation.proposed.access.x509Plain.password)
        rotation.commit()
        observations = store.collections.receive()
        assertTrue(initialFilters.isEmpty())
        observations.send(store.saved)
        awaitReady()
        assertEquals(listOf(store.saved.network.filter), initialFilters.toList())
    }

    suspend fun awaitReady(): UiController.State = state.first {
        it.setupEditable && it.attempt == null && it.action == Action.Start(true)
    }

    suspend fun startCapture(expectedError: Status.Error.Visible? = null): VncTestConsent {
        controller.start()
        val pending = consent.receive()
        // The controller publishes both the idle status and its replacement before asking for consent.
        assertEquals(expectedError, manager.reports.last { it.captureAttempt == null }.error)
        assertEquals(pending.attempt, manager.reports.last().captureAttempt)
        assertEquals(if (expectedError == null) null else Status.Error.Hidden, manager.reports.last().error)
        return pending
    }

    fun installEngine(): VncControllerEngine {
        if (engines.isEmpty()) mockkObject(ScreenCaptureSession.Companion)
        val engine = VncControllerEngine()
        engines.add(engine)
        every { access.createProjection(any(), any()) } returns mockk<MediaProjection>()
        every { ScreenCaptureSession.create(any<Context>(), any(), any()) } returns engine.session
        return engine
    }

    suspend fun startStream(): Pair<VncTestConsent, VncControllerEngine> {
        val engine = installEngine()
        val request = startCapture()
        request.grant()
        assertEquals(request.attempt to true, notifications.receive())
        state.first { it.action == Action.Stop(request.attempt) }
        return request to engine
    }

    suspend fun close(): Boolean {
        try {
            controller.requestModuleShutdown()
            engines.forEach { it.shutdown.cancel() }
            return withTimeout(10.seconds) { controller.awaitCleanup() }
        } finally {
            if (engines.isNotEmpty()) unmockkObject(ScreenCaptureSession.Companion)
        }
    }
}

internal fun withVncController(
    started: Boolean = true,
    terminalFailure: Boolean = false,
    cleanupExpected: Boolean = true,
    onMonitorClose: suspend () -> Unit = {},
    test: suspend CoroutineScope.(VncControllerFixture) -> Unit,
) = runBlocking {
    val fixture = VncControllerFixture(onMonitorClose)
    val hostBindings = vncHostBindings()
    startKoin { modules(hostBindings) }
    try {
        val cleaned: Boolean
        try {
            withTimeout(25.seconds) {
                if (started) fixture.open()
                test(fixture)
            }
        } finally {
            cleaned = fixture.close()
        }
        assertEquals(cleanupExpected, cleaned)
        assertEquals(fixture.initialFilters.size, fixture.monitor.closes.get())
        verify(exactly = 1) { fixture.service.closeForegroundAdmission() }
        coVerify(exactly = 1) { fixture.service.stopAndAwaitDestruction() }
        if (!terminalFailure) assertTrue(fixture.manager.failures.isEmpty())
    } finally {
        stopKoin()
    }
}
