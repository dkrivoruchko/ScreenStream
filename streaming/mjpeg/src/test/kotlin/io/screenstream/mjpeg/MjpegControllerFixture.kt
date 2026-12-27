package io.screenstream.mjpeg

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.media.projection.MediaProjection
import android.os.Build
import androidx.core.app.NotificationCompat
import io.screenstream.core.capture.ScreenCaptureAccess
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModule.CaptureAttemptId
import io.screenstream.core.module.StreamingModuleNotifications
import io.screenstream.core.module.StreamingModuleNotifications.ForegroundAction
import io.screenstream.core.networkaddress.IpKey
import io.screenstream.core.networkaddress.NetworkAddress
import io.screenstream.core.networkaddress.NetworkAddressFilter
import io.screenstream.core.networkaddress.NetworkAddressMonitor
import io.screenstream.mjpeg.http.HttpDelivery
import io.screenstream.mjpeg.network.AddressGroup
import io.screenstream.mjpeg.settings.AccessSettings
import io.screenstream.mjpeg.settings.SecretValue
import io.screenstream.mjpeg.settings.StreamBehaviorSettings
import io.screenstream.mjpeg.settings.WebPageSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadow.api.Shadow
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid
import io.screenstream.mjpeg.MjpegCaptureSession.State.Status as CaptureStatus

internal class RecordingManagerHandle : StreamingModule.Controller.ManagerHandle {
    data class Report(val status: StreamingModule.Status, val heartbeatAtUptimeMillis: Long)

    private val module = MjpegStreamingModule()
    override val instanceId = StreamingModule.InstanceId(module.id)
    override val foregroundSlot = module.foregroundSlot
    private val reportHistory = MutableStateFlow<List<Report>>(emptyList())
    val reports: List<Report> get() = reportHistory.value

    val failed = CompletableDeferred<Unit>()

    @Volatile
    private var admitted = true

    suspend fun awaitReportCount(count: Int) {
        reportHistory.awaitValue { it.size >= count }
    }

    override fun isAdmitted(): Boolean = admitted

    fun revokeAdmission() {
        admitted = false
    }

    override fun reportStatus(status: StreamingModule.Status, heartbeatAtUptimeMillis: Long) {
        reportHistory.update { it + Report(status, heartbeatAtUptimeMillis) }
    }

    override fun reportTerminalFailure(messageResource: Int?) {
        revokeAdmission()
        failed.complete(Unit)
    }
}

internal class ControlledAddressMonitor(holdClose: Boolean = false) : NetworkAddressMonitor {
    private var observed = NetworkAddressMonitor.State()
    private var filter = NetworkAddressFilter()
    override val state = MutableStateFlow(observed)
    val started = MutableStateFlow(false)
    val startCount = AtomicInteger()
    val closeEntered = CompletableDeferred<Unit>()
    val closeSettled = CompletableDeferred<Unit>()
    val allowCloseToReturn = CompletableDeferred<Unit>().also { if (!holdClose) it.complete(Unit) }

    @Volatile
    var closeFailure: Throwable? = null

    fun create(initialFilter: NetworkAddressFilter): NetworkAddressMonitor {
        startCount.incrementAndGet()
        updateFilter(initialFilter)
        started.value = true
        return this
    }

    @Synchronized
    override fun updateFilter(filter: NetworkAddressFilter) {
        this.filter = filter
        publish(observed)
    }

    @Synchronized
    fun publish(snapshot: NetworkAddressMonitor.State) {
        observed = snapshot
        state.value = snapshot.copy(addresses = snapshot.addresses.filter(filter::matches))
    }

    fun endDiscovery() = publish(NetworkAddressMonitor.State(isDiscovering = false, isClosed = true))

    fun failDiscovery() {
        closeFailure = IllegalStateException("Discovery failed")
        endDiscovery()
    }

    override suspend fun close() {
        endDiscovery()
        closeEntered.complete(Unit)
        try {
            allowCloseToReturn.await()
            closeFailure?.let { throw it }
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

/**
 * Tests publish listener state separately from recorded plans. This double forwards JPEG offers
 * without checking capture generations.
 */
internal class ControlledHttpDelivery(
    holdStop: Boolean = false,
    private val onStart: suspend () -> Unit = {},
    private val onJpeg: (Int, (ByteArray) -> Unit) -> Unit = { _, _ -> error("Unexpected JPEG") },
) : HttpDelivery {
    data class Configuration(val access: AccessSettings, val postStop: StreamBehaviorSettings.PostStopImage, val web: WebPageSettings)
    data class Plan(
        val addresses: List<NetworkAddress>,
        val port: Int,
        val owners: Map<IpKey, Set<String>> = addresses.associate { it.ipKey to setOf(it.interfaceName) },
    )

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

    override suspend fun configureServers(addresses: List<AddressGroup>, port: Int) {
        onPlan()
        if (!closed) {
            plans.value += Plan(addresses.map { it.representative }, port, addresses.associate { it.ip to it.interfaceNames })
        }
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

    override fun updateCaptureStatus(id: CaptureAttemptId, status: CaptureStatus, captureGeneration: Any?) {
        capture.value = Capture(id, status)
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
