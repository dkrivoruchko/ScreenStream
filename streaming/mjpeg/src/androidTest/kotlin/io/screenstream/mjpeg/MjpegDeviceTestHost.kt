package io.screenstream.mjpeg

import android.app.Activity
import android.app.ActivityManager
import android.app.Instrumentation
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.app.NotificationCompat
import androidx.datastore.preferences.core.PreferencesFileSerializer
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.ResultsReporter
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import io.screenstream.analytics.EntryPoint
import io.screenstream.analytics.SessionKey
import io.screenstream.analytics.StartFailGroup
import io.screenstream.analytics.StreamMode
import io.screenstream.analytics.StreamingAnalytics
import io.screenstream.analytics.StreamingAnalyticsEvent
import io.screenstream.analytics.StreamingSessionAnalyticsFactory
import io.screenstream.analytics.StreamingSessionAnalyticsTracker
import io.screenstream.core.StreamingKoinModule
import io.screenstream.core.StreamingModuleManager
import io.screenstream.core.capture.ConsentRequestObserver
import io.screenstream.core.compose.LocalRuntimePermissions
import io.screenstream.core.compose.ScreenCaptureConsentHost
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModuleNotifications
import io.screenstream.core.networkaddress.AddressCategory
import io.screenstream.core.networkaddress.AddressFamily
import io.screenstream.core.networkaddress.InterfaceType
import io.screenstream.core.networkaddress.NetworkAddressFilter
import io.screenstream.core.permission.PermissionState
import io.screenstream.core.permission.RuntimePermission
import io.screenstream.core.permission.RuntimePermissions
import io.screenstream.mjpeg.http.HttpDelivery
import io.screenstream.mjpeg.http.KtorHttpDelivery
import io.screenstream.mjpeg.http.media.MjpegMultipartConnection
import io.screenstream.mjpeg.http.media.readJpegPayload
import io.screenstream.mjpeg.settings.ImageSettings
import io.screenstream.mjpeg.settings.MjpegSettings
import io.screenstream.mjpeg.settings.NetworkSettings
import io.screenstream.mjpeg.settings.StreamBehaviorSettings
import io.screenstream.mjpeg.settings.WebPageSettings
import io.screenstream.shared.logging.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.core.qualifier.named
import org.koin.dsl.module
import org.koin.plugin.module.dsl.create
import org.koin.plugin.module.dsl.modules
import java.io.Closeable
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URL
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import android.graphics.Color as PixelColor

/** Only the test APK has this Activity; production module admission, Service and capture stay real. */
class MjpegCaptureTestActivity : ComponentActivity() {
    // Compare creation tokens across rotations without retaining destroyed Activities.
    internal val creationToken = Any()
    private lateinit var fixture: MjpegCaptureTestHost

    @Suppress("DEPRECATION")
    @Deprecated("Test-only launch identity receipt preserves the production launcher")
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        // This isolated Activity launches only the production consent host's external Activity.
        // Retain identity/code only; never retain or log Android's consent Intent contents.
        fixture.consentLaunchReceipts += MjpegCaptureTestHost.ConsentLaunchReceipt(
            checkNotNull(fixture.systemConsentAttempts.lastOrNull()), requestCode,
        )
        super.startActivityForResult(intent, requestCode, options)
    }

    @Suppress("DEPRECATION")
    @Deprecated("Test-only receipt preserves the production ActivityResultRegistry dispatch")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val launch = checkNotNull(fixture.consentLaunchReceipts.lastOrNull { it.requestCode == requestCode }) {
            "Unrecognized Activity result in isolated consent fixture"
        }
        fixture.consentResultReceipts += MjpegCaptureTestHost.ConsentResultReceipt(
            launch.attempt, requestCode, resultCode, SystemClock.elapsedRealtime(),
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val fixture = checkNotNull(MjpegCaptureTestHost.current)
        this.fixture = fixture
        val manager = fixture.manager
        setContent {
            val managerState by manager.state.collectAsStateWithLifecycle()
            MaterialTheme {
                CompositionLocalProvider(LocalRuntimePermissions provides fixture.permissions) {
                    Column(Modifier.fillMaxSize()) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .weight(1f)
                        ) {
                            val instance = when (val state = managerState) {
                                is StreamingModuleManager.State.Running,
                                is StreamingModuleManager.State.Unresponsive -> state.instanceId

                                else -> null
                            }
                            if (instance != null) {
                                manager.InstanceContent(
                                    instanceId = instance,
                                    fallback = {},
                                ) { ui ->
                                    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                                        StreamingModule.Ui.ModalHost.Provide(DeviceModalHost) {
                                            LazyColumn(Modifier.weight(1f)) {
                                                items(ui.sections, key = { it.id }, contentType = { it.id }) { section ->
                                                    section.content()
                                                }
                                            }
                                        }
                                        ui.CaptureActionButton(allowStart = true, modifier = Modifier.padding(8.dp))
                                    }
                                }
                            }
                        }
                        // Large asymmetric blocks let decoded network frames identify the visible target.
                        Canvas(
                            Modifier
                                .fillMaxWidth()
                                .weight(2f)
                        ) {
                            drawRect(if (fixture.showGreenTarget.value) Color.Green else Color.Red)
                            drawRect(Color.Blue, size = Size(size.width / 4, size.height))
                            drawRect(Color.White, topLeft = Offset(size.width * 0.75f, 0f), size = Size(size.width / 4, size.height))
                        }
                    }
                    ScreenCaptureConsentHost()
                }
            }
        }
    }
}

internal const val DEVICE_MODAL_CLOSE = "mjpeg-test-dismiss"

private object DeviceModalHost : StreamingModule.Ui.ModalHost {
    @Composable
    override fun ContentDialog(onDismissRequest: () -> Unit, content: @Composable () -> Unit) {
        Dialog(onDismissRequest = onDismissRequest, content = content)
    }

    @Composable
    override fun Modal(title: String, onDismissRequest: () -> Unit, content: @Composable () -> Unit) {
        ContentDialog(onDismissRequest) {
            Surface(shape = MaterialTheme.shapes.large) {
                Column(Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                        TextButton(onClick = onDismissRequest, modifier = Modifier.testTag(DEVICE_MODAL_CLOSE)) {
                            Text(stringResource(android.R.string.ok))
                        }
                    }
                    Box(Modifier.weight(1f, fill = false)) { content() }
                }
            }
        }
    }
}

internal class MjpegCaptureTestHost(
    private val applicationContext: Context,
    val port: Int,
    private val networkFilter: NetworkAddressFilter = loopbackFilter(),
    private val imageSettings: ImageSettings = ImageSettings(),
) {
    companion object {
        @Volatile
        var current: MjpegCaptureTestHost? = null

        fun loopbackFilter(): NetworkAddressFilter = NetworkAddressFilter(
            families = setOf(AddressFamily.Ipv4),
            interfaceTypes = InterfaceType.entries.toSet(),
            categories = setOf(AddressCategory.Loopback),
        )
    }

    data class ConsentLaunchReceipt(val attempt: StreamingModule.CaptureAttemptId, val requestCode: Int)
    data class ConsentResultReceipt(
        val attempt: StreamingModule.CaptureAttemptId,
        val requestCode: Int,
        val resultCode: Int,
        val receivedAtElapsedMillis: Long,
    )

    val showGreenTarget = mutableStateOf(false)
    val systemConsentAttempts = CopyOnWriteArrayList<StreamingModule.CaptureAttemptId>()
    val reusedConsentAttempts = CopyOnWriteArrayList<StreamingModule.CaptureAttemptId>()
    val notificationErrors = CopyOnWriteArrayList<StreamingModuleNotifications.ErrorContent>()
    val consentLaunchReceipts = CopyOnWriteArrayList<ConsentLaunchReceipt>()
    val consentResultReceipts = CopyOnWriteArrayList<ConsentResultReceipt>()
    val httpDeliveries = CopyOnWriteArrayList<HttpDelivery>()
    private val controllers = CopyOnWriteArrayList<MjpegStreamingModuleController>()
    private val settingsDirectory = File(applicationContext.cacheDir, "mjpeg-pipeline-${System.nanoTime()}").apply { check(mkdirs()) }
    private val settingsContext = object : ContextWrapper(applicationContext) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = settingsDirectory
    }
    val preferencesFile: File = settingsContext.preferencesDataStoreFile("mjpeg")
    lateinit var manager: StreamingModuleManager
        private set
    lateinit var settings: MjpegSettings
        private set

    // The LAN test changes the real grant externally. This host never launches the app's request UI.
    val permissions: RuntimePermissions = object : RuntimePermissions {
        override fun state(permission: RuntimePermission) = MutableStateFlow(
            if (isGranted(permission)) PermissionState.Granted else PermissionState.Requestable,
        )

        override fun isGranted(permission: RuntimePermission): Boolean = permission.isGranted(applicationContext)
        override fun tryRequest(permission: RuntimePermission): Boolean = isGranted(permission)
    }

    fun start() {
        check(current == null && GlobalContext.getOrNull() == null) { "Another test owns the Koin context" }
        val seed = MjpegSettings.Data(
            image = imageSettings,
            network = NetworkSettings(
                filter = networkFilter,
                httpPort = port,
            ),
            web = WebPageSettings(title = "MJPEG capture pipeline test"),
            behavior = StreamBehaviorSettings(
                postStopImage = StreamBehaviorSettings.PostStopImage.Placeholder,
                stopOnScreenOff = false,
            ),
        )
        check(preferencesFile.parentFile!!.mkdirs() || preferencesFile.parentFile!!.isDirectory)
        runBlocking {
            preferencesFile.outputStream().use {
                PreferencesFileSerializer.writeTo(preferencesOf(stringPreferencesKey("DATA") to Json.encodeToString(seed)), it)
            }
        }
        try {
            startGraph()
            current = this
        } catch (failure: Throwable) {
            try {
                stopKoin()
            } catch (cleanupFailure: Throwable) {
                failure.addSuppressed(cleanupFailure)
            }
            throw failure
        }
    }

    private fun startGraph() {
        val koin = startKoin {
            androidContext(settingsContext)
            modules(StreamingKoinModule::class)
            modules(MjpegKoinModule::class)
            modules(module {
                factory<Logger> { SilentDeviceLogger }
                factory<HttpDelivery> { KtorHttpDelivery(get()).also { httpDeliveries.add(it) } }
                // Keep Koin's constructor injection, including the Service's runtime parameters.
                factory(named("hostedController")) { create(::MjpegStreamingModuleController) }
                factory { parameters ->
                    get<MjpegStreamingModuleController>(named("hostedController")) { parameters }.also { controllers.add(it) }
                }
                single<StreamingModuleNotifications> { RecordingDeviceNotifications(applicationContext, notificationErrors) }
                single<StreamingSessionAnalyticsFactory> { DiscardingSessionAnalyticsFactory }
                single<ConsentRequestObserver> {
                    object : ConsentRequestObserver {
                        override fun savedConsentTaken(attempt: StreamingModule.CaptureAttemptId) {
                            reusedConsentAttempts += attempt
                        }

                        override fun systemConsentSubmitted(attempt: StreamingModule.CaptureAttemptId, educationAccepted: Boolean) {
                            systemConsentAttempts += attempt
                        }
                    }
                }
            })
        }.koin
        manager = koin.get()
        settings = koin.get()
    }

    // Only after manager shutdown. Awaiting the lazy result earlier would start cleanup itself.
    fun awaitControllerCleanup(expectedInstanceId: StreamingModule.InstanceId? = null) {
        val owners = if (expectedInstanceId == null) controllers else listOf(controllers.single { it.instanceId == expectedInstanceId })
        owners.forEach { controller ->
            val success = runBlocking { withTimeout(15.seconds) { controller.awaitCleanup() } }
            controllers.remove(controller)
            assertTrue(success, "Controller cleanup failed for ${controller.instanceId}")
        }
    }

    fun closeGraph() {
        current = null
        stopKoin()
        // DataStore owns its private scope for this process; never reopen or mutate its file.
    }

    private class RecordingDeviceNotifications(
        private val context: Context,
        private val errors: MutableList<StreamingModuleNotifications.ErrorContent>,
    ) : StreamingModuleNotifications {
        private val notificationManager = checkNotNull(context.getSystemService(NotificationManager::class.java))

        init {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                notificationManager.createNotificationChannel(
                    NotificationChannel(StreamingModuleNotifications.Channel.Streaming.id, "MJPEG test", NotificationManager.IMPORTANCE_LOW),
                )
            }
        }

        override fun buildForeground(action: StreamingModuleNotifications.ForegroundAction): Notification {
            return NotificationCompat.Builder(context, StreamingModuleNotifications.Channel.Streaming.id)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("MJPEG pipeline test")
                .setOngoing(true)
                .addAction(0, if (action is StreamingModuleNotifications.ForegroundAction.StopStream) "Stop" else "Exit", action.pendingIntent)
                .build()
        }

        override fun updateError(notificationId: Int, content: StreamingModuleNotifications.ErrorContent?) {
            content?.let(errors::add)
        }

        override fun areNotificationsEnabled(channel: StreamingModuleNotifications.Channel): Boolean = notificationManager.areNotificationsEnabled()
        override fun channelSettingsIntent(channel: StreamingModuleNotifications.Channel): Intent? = null
    }

    private object DiscardingSessionAnalyticsFactory : StreamingSessionAnalyticsFactory {
        private val sink = object : StreamingAnalytics {
            override fun logEvent(event: StreamingAnalyticsEvent) = Unit
        }

        override fun beginConsent(key: SessionKey, streamMode: StreamMode, entryPoint: EntryPoint) =
            StreamingSessionAnalyticsTracker(sink, streamMode, entryPoint) {}

        override fun preflightFailed(streamMode: StreamMode, entryPoint: EntryPoint, startFailGroup: StartFailGroup) = Unit
    }
}

private object SilentDeviceLogger : Logger {
    override fun log(level: Logger.Level, tag: String, msg: String, cause: Throwable?) = Unit
}

/** Drives the library test Activity, real consent and loopback HTTP checks. */
internal class DeviceCaptureDriver(val compose: ComposeTestRule) {
    val instrumentation: Instrumentation = InstrumentationRegistry.getInstrumentation()
    val context: Context = instrumentation.targetContext
    val device: UiDevice = UiDevice.getInstance(instrumentation)
    val placeholder: ByteArray by lazy { context.assets.open("mjpeg/screenstream-logo.jpg").use { it.readBytes() } }
    private var consentObservationCount = 0
    private val evidenceRunId = UUID.randomUUID().toString()
    private val evidenceDirectory by lazy {
        File(context.cacheDir, "mjpeg-device-evidence/$evidenceRunId").apply { check(mkdirs()) }
    }
    private val resultsReporter by lazy { ResultsReporter("MJPEG $evidenceRunId") }

    fun openHost(
        networkFilter: NetworkAddressFilter = MjpegCaptureTestHost.loopbackFilter(),
        imageSettings: ImageSettings = ImageSettings(),
    ): CaptureHostFixture {
        assertEquals(37, context.applicationInfo.targetSdkVersion, "The fixture must exercise modern target-SDK behavior")
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val host = MjpegCaptureTestHost(context, port, networkFilter, imageSettings)
        var scenario: ActivityScenario<MjpegCaptureTestActivity>? = null
        try {
            host.start()
            scenario = ActivityScenario.launch(MjpegCaptureTestActivity::class.java)
            openModule(host)
            return CaptureHostFixture(host, scenario)
        } catch (failure: Throwable) {
            try {
                closeHost(host, scenario)
            } catch (cleanupFailure: Throwable) {
                failure.addSuppressed(cleanupFailure)
            }
            throw failure
        }
    }

    fun openModule(host: MjpegCaptureTestHost, afterExit: Boolean = false) {
        runBlocking {
            withTimeout(15.seconds) {
                withContext(Dispatchers.Main) {
                    if (afterExit) {
                        assertEquals(StreamingModuleManager.State.Closed, host.manager.state.value)
                        host.manager.enterApp()
                    }
                    assertEquals(StreamingModuleManager.State.NoModule, host.manager.state.value)
                    // The return value describes the saved selection, not readiness.
                    host.manager.openInitialModule()
                }
            }
        }
        awaitHostCondition(host, "running MJPEG instance") {
            runningModule(host)?.instanceId?.moduleId == StreamingModule.Id("MJPEG")
        }
        awaitHostCondition(host, "idle HTTP listener") { canConnect(host.port) }
        assertTrue(serviceIsRunning(), "The production Service must be running")
        awaitStartButton(host)
    }

    /** A no-op update joins earlier saves on a valid, prepared snapshot. Keep Compose running while waiting. */
    fun awaitSavedMjpegSettings(
        settings: MjpegSettings,
        transform: MjpegSettings.Data.() -> MjpegSettings.Data = { this },
    ): MjpegSettings.Data {
        // A runBlocking parent would wait past the timeout for a non-cancellable write.
        val scope = CoroutineScope(Dispatchers.IO)
        try {
            val saved = scope.async {
                settings.updateData(transform)
                settings.data.first()
            }
            compose.waitUntil(5_000) { saved.isCompleted }
            return runBlocking { saved.await() }
        } finally {
            scope.cancel()
        }
    }

    fun awaitStartButton(host: MjpegCaptureTestHost) {
        val start = hasText(context.getString(R.string.mjpeg_stream_start_capture)) and isEnabled()
        awaitHostCondition(host, "Start enabled") {
            compose.onAllNodes(start).fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
        }
    }

    inner class CaptureHostFixture(val host: MjpegCaptureTestHost, val scenario: ActivityScenario<MjpegCaptureTestActivity>) : Closeable {
        override fun close() {
            // Containment only. Tests establish their Exit/FD verdict before entering this method.
            closeHost(host, scenario)
        }
    }

    private fun closeHost(host: MjpegCaptureTestHost, scenario: ActivityScenario<MjpegCaptureTestActivity>?) {
        var failure: Throwable? = null
        fun attempt(action: () -> Unit) {
            try {
                action()
            } catch (cleanupFailure: Throwable) {
                val previous = failure
                if (previous == null) failure = cleanupFailure else previous.addSuppressed(cleanupFailure)
            }
        }
        if (MjpegCaptureTestHost.current === host) {
            attempt { compose.runOnUiThread { host.manager.exit() } }
            attempt {
                awaitHostCondition(host, "manager shutdown") { host.manager.state.value == StreamingModuleManager.State.Closed }
                host.awaitControllerCleanup()
            }
            attempt { awaitHostCondition(host, "failure containment") { !serviceIsRunning() && !canConnect(host.port) } }
        }
        attempt { scenario?.close() }
        if (MjpegCaptureTestHost.current === host) attempt { host.closeGraph() }
        failure?.let { throw it }
    }

    data class ConsentAdmission(val attempt: StreamingModule.CaptureAttemptId, val usesSystemConsent: Boolean)

    fun submitCapture(host: MjpegCaptureTestHost): ConsentAdmission {
        val submissionsBefore = host.systemConsentAttempts.size
        val reusesBefore = host.reusedConsentAttempts.size
        compose.onNodeWithText(context.getString(R.string.mjpeg_stream_start_capture)).assertIsEnabled().performClick()
        val continueText = context.getString(io.screenstream.core.R.string.core_continue)
        awaitHostCondition(host, "capture education or consent admission") {
            host.systemConsentAttempts.size > submissionsBefore || host.reusedConsentAttempts.size > reusesBefore ||
                    compose.onAllNodesWithText(continueText).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        if (host.systemConsentAttempts.size == submissionsBefore && host.reusedConsentAttempts.size == reusesBefore &&
            compose.onAllNodesWithText(continueText).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        ) {
            compose.onNodeWithText(continueText).performClick()
        }
        awaitHostCondition(host, "consent source") {
            host.systemConsentAttempts.size > submissionsBefore || host.reusedConsentAttempts.size > reusesBefore
        }
        val submitted = host.systemConsentAttempts.drop(submissionsBefore)
        val reused = host.reusedConsentAttempts.drop(reusesBefore)
        val attempt = (submitted + reused).single()
        assertEquals(runningModule(host)?.instanceId, attempt.instanceId)
        return ConsentAdmission(attempt, usesSystemConsent = submitted.isNotEmpty())
    }

    fun awaitActivityResult(host: MjpegCaptureTestHost, attempt: StreamingModule.CaptureAttemptId, expected: Int) {
        awaitHostCondition(host, "Activity result for $attempt") { host.consentResultReceipts.any { it.attempt == attempt } }
        val launch = host.consentLaunchReceipts.single { it.attempt == attempt }
        val result = host.consentResultReceipts.single { it.attempt == attempt }
        assertEquals(launch.requestCode, result.requestCode)
        assertEquals(expected, result.resultCode)
    }

    fun startCapture(host: MjpegCaptureTestHost): StreamingModule.CaptureAttemptId {
        val admission = submitCapture(host)
        if (admission.usesSystemConsent) {
            approveSystemConsent()
            awaitActivityResult(host, admission.attempt, Activity.RESULT_OK)
        }
        awaitHostCondition(host, "real capture activation") {
            runningModule(host)?.status?.let { it.isStreaming && it.captureAttempt == admission.attempt } == true
        }
        return admission.attempt
    }

    fun isConsentDialogVisible(): Boolean = device.hasObject(By.res("android:id/button1").pkg("com.android.systemui"))

    fun awaitConsentDialog() {
        checkNotNull(device.wait(Until.findObject(By.res("android:id/button1").pkg("com.android.systemui")), 10_000)) {
            "Real MediaProjection dialog is unavailable; qualify the OS/OEM consent selectors"
        }
    }

    fun approveSystemConsent() {
        awaitConsentDialog()
        val consentEvidenceName = "consent-${++consentObservationCount}"
        saveUiEvidence("$consentEvidenceName-before-mode")
        val approveButton = checkNotNull(device.findObject(By.res("android:id/button1").pkg("com.android.systemui")))
        val legacyModeSelector = device.findObject(By.res("com.android.systemui:id/screen_share_mode_spinner"))
        val modeSelector = legacyModeSelector ?: device.findObject(By.res("com.android.systemui:id/screen_share_mode_options"))
        if (modeSelector != null) {
            // SystemUI's legacy/current delegates use different view and string resource names.
            val systemResources = context.packageManager.getResourcesForApplication("com.android.systemui")
            val entireScreenName = if (legacyModeSelector != null) {
                "screen_share_permission_dialog_option_entire_screen"
            } else {
                "media_projection_entry_app_permission_dialog_option_text_entire_screen"
            }
            val modeSelectorResource = if (legacyModeSelector != null) {
                "com.android.systemui:id/screen_share_mode_spinner"
            } else {
                "com.android.systemui:id/screen_share_mode_options"
            }
            val entireScreenId = systemResources.getIdentifier(
                entireScreenName, "string", "com.android.systemui",
            )
            check(entireScreenId != 0) { "SystemUI does not expose the whole-display consent option" }
            modeSelector.click()
            saveUiEvidence("$consentEvidenceName-expanded-mode")
            val entireScreenText = systemResources.getString(entireScreenId)
            checkNotNull(device.wait(Until.findObject(By.text(entireScreenText).pkg("com.android.systemui")), 5_000)).click()
            check(device.wait(Until.hasObject(By.res(modeSelectorResource).hasDescendant(By.text(entireScreenText))), 5_000)) {
                "SystemUI did not confirm the selected whole-display mode"
            }
            saveUiEvidence("$consentEvidenceName-selected-whole-display")
            checkNotNull(device.wait(Until.findObject(By.res("android:id/button1").pkg("com.android.systemui")), 5_000)).click()
        } else {
            check(Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                "Modern SystemUI has no qualified whole-display mode control; see $consentEvidenceName-before-mode.xml"
            }
            approveButton.click()
        }
    }

    fun declineSystemConsent() {
        awaitConsentDialog()
        checkNotNull(device.findObject(By.res("android:id/button2").pkg("com.android.systemui"))) {
            "SystemUI consent cancellation button unavailable"
        }.click()
    }

    fun exitAndAssertResourcesReleased(
        host: MjpegCaptureTestHost,
        stream: MjpegMultipartConnection,
        expectedInstanceId: StreamingModule.InstanceId,
    ) {
        compose.runOnUiThread {
            assertEquals(expectedInstanceId, runningModule(host)?.instanceId, "Exit targets the current instance")
            assertTrue(host.manager.exit(), "The manager did not accept Exit")
        }
        awaitHostCondition(host, "production Service destruction") { !serviceIsRunning() }
        stream.assertResponseEnded()
        awaitHostCondition(host, "listener closure") { !canConnect(host.port) }
        assertPortReusable(host.port)
        awaitHostCondition(host, "manager exit completion") { host.manager.state.value == StreamingModuleManager.State.Closed }
        host.awaitControllerCleanup(expectedInstanceId)
        assertTrue(host.notificationErrors.isEmpty(), "Unexpected module errors: ${host.notificationErrors}")
    }

    fun assertPortReusable(port: Int) {
        ServerSocket().use { socket ->
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
        }
    }

    fun saveJpegEvidence(name: String, bytes: ByteArray): File = writeEvidence(name, "jpg") { it.writeBytes(bytes) }

    fun saveTextEvidence(name: String, text: String): File = writeEvidence(name, "txt") { it.writeText(text) }

    fun saveUiEvidence(name: String) {
        writeEvidence(name, "xml") { device.dumpWindowHierarchy(it) }
        writeEvidence(name, "png") {
            check(device.takeScreenshot(it)) { "Could not save native UI evidence: $name" }
        }
    }

    private fun writeEvidence(name: String, extension: String, write: (File) -> Unit): File {
        require(name.matches(Regex("[a-z0-9-]+")))
        val file = File(evidenceDirectory, "$name.$extension")
        write(file)
        val reportedEvidence = resultsReporter.addNewFile("$evidenceRunId-$name-$extension.$extension", name)
        check(reportedEvidence.parentFile!!.mkdirs() || reportedEvidence.parentFile!!.isDirectory)
        file.copyTo(reportedEvidence, overwrite = true)
        // Publish each completed artifact while this test is still running, including failure
        // evidence. Studio can pull it before its runner uninstalls the library test APK.
        resultsReporter.reportToInstrumentation()
        return file
    }

    fun runningModule(host: MjpegCaptureTestHost): StreamingModuleManager.State.Running? =
        host.manager.state.value as? StreamingModuleManager.State.Running

    fun awaitHostCondition(host: MjpegCaptureTestHost, description: String, condition: () -> Boolean) {
        try {
            compose.waitUntil(15_000, condition)
        } catch (failure: ComposeTimeoutException) {
            throw AssertionError("Timed out waiting for $description; manager=${host.manager.state.value}; errors=${host.notificationErrors}", failure)
        }
    }

    @Suppress("DEPRECATION")
    fun serviceIsRunning(): Boolean =
        checkNotNull(context.getSystemService(ActivityManager::class.java)).getRunningServices(Int.MAX_VALUE)
            .any { it.service.className == MjpegStreamingModuleService::class.java.name }

    fun canConnect(port: Int): Boolean = try {
        java.net.Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 250) }
        true
    } catch (_: java.io.IOException) {
        false
    }

    fun requestJpeg(port: Int): ByteArray = openHttpConnection(port).let { connection ->
        try {
            assertEquals(200, connection.responseCode)
            assertEquals("image/jpeg", connection.contentType.substringBefore(';').trim())
            val length = connection.contentLength
            connection.inputStream.use { input -> readJpegPayload(input, length) }
        } finally {
            connection.disconnect()
        }
    }

    fun awaitJpegTarget(port: Int, green: Boolean): ByteArray = awaitJpeg(
        port = port,
        evidenceName = if (green) "target-green" else "target-red",
        description = "expectedGreen=$green",
        matches = { matchesTarget(it, green = green) },
    )

    fun awaitJpeg(
        port: Int,
        evidenceName: String,
        description: String,
        details: () -> String = { "" },
        matches: (ByteArray) -> Boolean,
    ): ByteArray {
        var result: ByteArray? = null
        var latest: ByteArray? = null
        try {
            compose.waitUntil(15_000) {
                requestJpeg(port).let { bytes ->
                    latest = bytes
                    matches(bytes).also { if (it) result = bytes }
                }
            }
        } catch (failure: Throwable) {
            // Preserve the actual received image and current native window before containment can
            // hide a rendering/foreground mismatch. Diagnostics never change the original verdict.
            fun record(action: () -> Unit) {
                try {
                    action()
                } catch (diagnosticFailure: Throwable) {
                    failure.addSuppressed(diagnosticFailure)
                }
            }

            val name = "$evidenceName-failure"
            record { latest?.let { saveJpegEvidence("$name-latest", it) } }
            record {
                val host = MjpegCaptureTestHost.current
                val report = saveTextEvidence(name, buildString {
                    appendLine(description)
                    appendLine("jpeg=${describeJpeg(latest)}")
                    appendLine("redTarget=${latest?.let { matchesTarget(it, green = false) }}")
                    appendLine("greenTarget=${latest?.let { matchesTarget(it, green = true) }}")
                    appendLine("manager=${host?.manager?.state?.value}")
                    appendLine("submittedConsents=${host?.systemConsentAttempts?.size}; reusedConsents=${host?.reusedConsentAttempts?.size}")
                    appendLine("resultReceipts=${host?.consentResultReceipts}")
                    appendLine("notificationErrors=${host?.notificationErrors}")
                    appendLine(details())
                })
                failure.addSuppressed(AssertionError("JPEG failure evidence: ${report.absolutePath}"))
            }
            record { saveUiEvidence("$name-window") }
            throw failure
        }
        return assertNotNull(result)
    }

    private fun describeJpeg(bytes: ByteArray?): String {
        if (bytes == null) return "no completed JPEG response received"
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return "${bytes.size} bytes; decode failed"
        return try {
            val y = bitmap.height * 3 / 4
            val points = listOf(bitmap.width / 8, bitmap.width / 2, bitmap.width * 7 / 8)
            "${bytes.size} bytes; ${bitmap.width}x${bitmap.height}; predicate row y=$y; " +
                    points.joinToString { x -> "($x,$y)=0x${Integer.toHexString(bitmap.getPixel(x, y))}" }
        } finally {
            bitmap.recycle()
        }
    }

    companion object {
        private fun openHttpConnection(port: Int): HttpURLConnection =
            (URL("http://127.0.0.1:$port/jpeg").openConnection() as HttpURLConnection).apply {
                connectTimeout = 2_000
                readTimeout = 5_000
                instanceFollowRedirects = false
                useCaches = false
            }

        fun matchesTarget(bytes: ByteArray, green: Boolean): Boolean {
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return false
            try {
                if (bitmap.width < 8 || bitmap.height < 8) return false
                val y = bitmap.height * 3 / 4
                val left = bitmap.getPixel(bitmap.width / 8, y)
                val center = bitmap.getPixel(bitmap.width / 2, y)
                val right = bitmap.getPixel(bitmap.width * 7 / 8, y)
                val blueBlock = PixelColor.blue(left) > 180 && PixelColor.red(left) < 80 && PixelColor.green(left) < 80
                val whiteBlock = PixelColor.red(right) > 180 && PixelColor.green(right) > 180 && PixelColor.blue(right) > 180
                val middle = if (green) {
                    PixelColor.green(center) > 180 && PixelColor.red(center) < 80 && PixelColor.blue(center) < 80
                } else {
                    PixelColor.red(center) > 180 && PixelColor.green(center) < 80 && PixelColor.blue(center) < 80
                }
                return blueBlock && whiteBlock && middle
            } finally {
                bitmap.recycle()
            }
        }
    }
}


internal fun MjpegMultipartConnection.awaitTarget(green: Boolean) {
    awaitFrame(if (green) "green captured target" else "red captured target") { DeviceCaptureDriver.matchesTarget(it, green) }
}
