package io.screenstream.capture

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import kotlinx.coroutines.channels.Channel
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Test-APK components resolve their exact run from the launch Intent, including after Activity recreation. */
internal object ProjectionTestRuns {
    const val RUN_ID: String = "projection.test.run"
    private val runs = ConcurrentHashMap<String, ProjectionTestRun>()

    fun add(run: ProjectionTestRun) {
        check(runs.putIfAbsent(run.id, run) == null)
    }

    fun find(intent: Intent?): ProjectionTestRun? = intent?.getStringExtra(RUN_ID)?.let { runs[it] }

    fun forActivity(intent: Intent?): ProjectionTestRun? = find(intent)?.takeUnless { it.closing }

    fun serviceInUse(): Boolean = runs.values.any { it.serviceStartPending || it.service != null }

    fun remove(run: ProjectionTestRun) {
        runs.remove(run.id, run)
    }
}

internal class ProjectionTestRun(val edgeToEdgeScene: Boolean) {
    val id: String = UUID.randomUUID().toString()
    val markerSeed: Long = UUID.fromString(id).leastSignificantBits
    val changes = Channel<Unit>(Channel.CONFLATED)
    val hostFailure = AtomicReference<Throwable?>(null)
    val receipts = CopyOnWriteArrayList<String>()
    val drawGeneration = AtomicLong()

    @Volatile
    var activity: ProjectionConsentActivity? = null

    @Volatile
    var sceneActivity: ProjectionSceneActivity? = null

    @Volatile
    var service: ProjectionForegroundService? = null

    @Volatile
    var serviceStartPending: Boolean = false

    @Volatile
    var session: ScreenCaptureSession? = null

    @Volatile
    var requestedSceneEpoch: Int = 0

    @Volatile
    var lastDrawnScene: ProjectionScene? = null

    @Volatile
    var lastDrawnTaskScene: ProjectionScene? = null

    @Volatile
    var closing: Boolean = false

    @Volatile
    var consentGranted: Boolean? = null
        private set

    @Volatile
    private var consentLaunched = false

    val consentPending: Boolean get() = consentLaunched && consentGranted == null

    private var consent: Pair<Int, Intent>? = null
    private var fixtureReleased = false

    // Main-looper callbacks may settle after the fixture's bounded wait has failed.
    fun releaseFixture() {
        consent = null
        fixtureReleased = true
        removeIfSettled()
    }

    fun removeIfSettled() {
        if (fixtureReleased && !serviceStartPending && service == null && activity == null && sceneActivity == null) {
            ProjectionTestRuns.remove(this)
        }
    }

    @Synchronized
    fun recordConsentLaunch() {
        check(!consentLaunched) { "A history must request consent exactly once" }
        consentLaunched = true
        recordReceipt("consent-launched")
    }

    @Synchronized
    fun recordConsentResult(resultCode: Int, data: Intent?): Boolean {
        check(consentPending)
        if (closing || resultCode != Activity.RESULT_OK || data == null) {
            consentGranted = false
            signal()
            return false
        }
        consent = resultCode to data
        consentGranted = true
        recordReceipt("consent-result=$resultCode") // Never log or persist token Intent contents.
        return true
    }

    @Synchronized
    fun takeConsent(): Pair<Int, Intent> = checkNotNull(consent).also { consent = null }

    fun recordReceipt(value: String) {
        receipts += "${SystemClock.elapsedRealtimeNanos()} $id $value"
        signal()
    }

    fun signal() {
        changes.trySend(Unit)
    }

    fun checkHostHealth() {
        hostFailure.get()?.let { throw AssertionError("Projection host failed", it) }
    }

    fun recordHostFailure(failure: Throwable) {
        hostFailure.compareAndSet(null, failure)
        signal()
    }
}

/** A separate recent task gives the app picker a selectable scene while the consent host remains out of Recents. */
class ProjectionSceneActivity : Activity() {
    private lateinit var run: ProjectionTestRun
    internal lateinit var sceneView: ProjectionSceneView
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        run = ProjectionTestRuns.forActivity(intent) ?: return finish()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        sceneView = ProjectionSceneView(this, run, taskScene = true)
        setContentView(sceneView)
        run.sceneActivity = this
        run.signal()
    }

    override fun onResume() {
        super.onResume()
        if (::sceneView.isInitialized) sceneView.invalidate()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (::run.isInitialized) run.signal()
    }

    override fun onDestroy() {
        if (::run.isInitialized && run.sceneActivity === this) {
            run.sceneActivity = null
            run.signal()
            run.removeIfSettled()
        }
        super.onDestroy()
    }
}

/** Keeps the legacy Activity result API confined to the platform-only consent fixture. */
class ProjectionConsentActivity : Activity() {
    private lateinit var run: ProjectionTestRun
    internal lateinit var sceneView: ProjectionSceneView
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        run = ProjectionTestRuns.forActivity(intent) ?: return finish()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (run.edgeToEdgeScene) configureEdgeToEdgeScene()
        sceneView = ProjectionSceneView(this, run)
        setContentView(sceneView)
        run.activity = this
        run.recordReceipt("activity-created=${System.identityHashCode(this)} saved=${savedInstanceState != null}")
    }

    @Suppress("DEPRECATION")
    private fun configureEdgeToEdgeScene() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
        } else {
            window.decorView.systemUiVisibility = window.decorView.systemUiVisibility or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30) {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                } else {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
        }
    }

    internal fun requestConsent() {
        run.recordConsentLaunch()
        val manager = checkNotNull(getSystemService(MediaProjectionManager::class.java))
        @Suppress("DEPRECATION")
        startActivityForResult(manager.createScreenCaptureIntent(), CONSENT_REQUEST)
    }

    internal fun cancelConsent() {
        finishActivity(CONSENT_REQUEST)
    }

    @Deprecated("Platform-only test host preserves the real Activity result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != CONSENT_REQUEST || !::run.isInitialized) return
        try {
            if (!run.recordConsentResult(resultCode, data)) return
            val serviceIntent = Intent(this, ProjectionForegroundService::class.java)
                .putExtra(ProjectionTestRuns.RUN_ID, run.id)
            // Result delivery, service entry and the teardown fence all run on the main looper.
            checkNotNull(if (Build.VERSION.SDK_INT >= 26) startForegroundService(serviceIntent) else startService(serviceIntent))
            run.serviceStartPending = true
        } catch (failure: Exception) {
            run.recordHostFailure(failure)
        }
    }

    override fun onResume() {
        super.onResume()
        if (::run.isInitialized) {
            run.recordReceipt("activity-resumed=${System.identityHashCode(this)}")
            sceneView.invalidate()
        }
    }

    override fun onDestroy() {
        if (::run.isInitialized) {
            if (run.activity === this) run.activity = null
            run.recordReceipt("activity-destroyed=${System.identityHashCode(this)} changing=$isChangingConfigurations")
            run.removeIfSettled()
        }
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (::run.isInitialized) run.signal()
    }

    private companion object {
        const val CONSENT_REQUEST: Int = 42
    }
}

/** The test APK declares the MediaProjection foreground service and its permissions and owns the foreground lifetime. */
class ProjectionForegroundService : Service() {
    private var run: ProjectionTestRun? = null
    private var lastStartId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    internal fun stopFor(owner: ProjectionTestRun) {
        if (run === owner) stopSelf(lastStartId)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val owner = ProjectionTestRuns.find(intent)
        if (owner == null) {
            if (run?.closing != false) stopSelf(startId)
            return START_NOT_STICKY
        }
        try {
            if (run != null) {
                owner.recordHostFailure(IllegalStateException("Projection service already has an owner"))
                if (run?.closing == true) stopSelf(startId)
                return START_NOT_STICKY
            }
            run = owner
            owner.service = this
            val manager = checkNotNull(getSystemService(NotificationManager::class.java))
            val builder = if (Build.VERSION.SDK_INT >= 26) {
                manager.createNotificationChannel(NotificationChannel(CHANNEL, "Capture engine test", NotificationManager.IMPORTANCE_LOW))
                Notification.Builder(this, CHANNEL)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
            }
            val notification = builder.setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("Capture engine projection test").setOngoing(true).build()
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else {
                startForeground(NOTIFICATION, notification)
            }
            owner.recordReceipt("foreground-service-promoted")
            // A start accepted before the fence still needs foreground promotion and retirement.
            if (owner.closing) stopSelf(startId)
        } catch (failure: Exception) {
            owner.recordHostFailure(failure)
            stopSelf(startId)
        } finally {
            owner.serviceStartPending = false
            owner.signal()
            owner.removeIfSettled()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        run?.let { owner ->
            if (!owner.closing) {
                owner.recordHostFailure(IllegalStateException("Projection foreground service ended during its history"))
                owner.session?.requestStop()
            }
            if (owner.service === this) owner.service = null
            owner.recordReceipt("foreground-service-destroyed")
            owner.removeIfSettled()
        }
        super.onDestroy()
    }

    internal companion object {
        const val CHANNEL: String = "engine-projection-test"
        const val NOTIFICATION: Int = 4107
    }
}
