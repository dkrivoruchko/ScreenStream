package io.screenstream.core.module

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.annotation.AnyThread
import androidx.annotation.MainThread
import androidx.core.app.ServiceCompat
import io.screenstream.core.manager.StreamingModuleActionReceiver
import io.screenstream.core.manager.StreamingModuleManagerImpl
import io.screenstream.shared.logging.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import org.koin.core.parameter.parametersOf

/**
 * Hosts one module instance's controller and foreground notification.
 *
 * The manager calls `startService` and ignores stale or duplicate starts. If this Service still hosts a
 * controller, the manager rejects a new admitted instance. After a delivery leaves this Service without a
 * controller, it calls `stopSelfResult(startId)` so a newer pending start can still reach it.
 *
 * For an admitted start, this Service requests foreground status with an Exit action while waiting for
 * capture. On API 34+ it verifies the `specialUse` type before calling [createController]. On earlier
 * versions, a normal return from the initial request does not confirm foreground status.
 *
 * The controller owns module work and cleanup, which may outlive this Service. It calls
 * [stopAndAwaitDestruction] during cleanup. Capture foreground ownership covers only the Service's
 * presentation. The controller remains responsible for media resources.
 *
 * If foreground promotion, type verification or posting an update from [updateCaptureNotification] fails,
 * this Service reports terminal failure and requests shutdown of any installed controller. On timeout it
 * first requests its own stop.
 *
 * Destruction ends capture foreground ownership before [StreamingModule.Controller.onServiceDestroyed].
 * Later or reentrant capture foreground calls have no effect and [enterCaptureForeground] returns `false`.
 * After the callback, even if it throws, this Service reports terminal failure and requests controller
 * shutdown. The manager ignores the report once shutdown has begun.
 *
 * Declare the concrete Service in the manager's process with `android:exported="false"`.
 * Declare `specialUse` and `mediaProjection` foreground types, adding `microphone` when used.
 * Supply `android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE` on the Service and declare
 * `FOREGROUND_SERVICE` and the applicable type permissions in the merged app manifest.
 * Binding is unsupported, and starts are not sticky.
 */
public abstract class StreamingModuleService : Service() {
    /**
     * Create an inert controller on Main for the instance identified by [managerHandle]. This Service has
     * already requested waiting foreground and, on API 34+, verified the `specialUse` type. Defer work and
     * resource acquisition to [StreamingModule.Controller.startModule].
     *
     * The manager verifies the controller's instance ID and starts it only while the instance remains
     * admitted. If admission has closed, it requests shutdown. A factory exception or mismatched ID triggers
     * a failure report.
     */
    protected abstract fun createController(managerHandle: StreamingModule.Controller.ManagerHandle): StreamingModule.Controller

    private val log: Logger by inject { parametersOf(this) }
    private val manager: StreamingModuleManagerImpl by inject(mode = LazyThreadSafetyMode.NONE)
    private val notifications: StreamingModuleNotifications by inject(mode = LazyThreadSafetyMode.NONE)
    private val gate: Any = Any()
    private var controller: StreamingModule.Controller? = null
    private var managerHandle: StreamingModule.Controller.ManagerHandle? = null
    private var foregroundAdmissionClosed: Boolean = false
    private var cachedForegroundNotification: Notification? = null

    // On Main, reserve capture foreground before promotion. Track the Stop action in the
    // notification content independently of delivery.
    private var captureForegroundOwner: StreamingModule.CaptureAttemptId? = null
    private var hasStopAction: Boolean = false
    private var cleanupStopRequested: Boolean = false
    private var timedOut: Boolean = false
    private val destruction: CompletableDeferred<Boolean> = CompletableDeferred()
    private val notificationHandler: Handler = Handler(Looper.getMainLooper())
    private val refreshNotification: Runnable = Runnable { refreshForegroundNotification() }
    private val notificationPermissionListener: AppOpsManager.OnOpChangedListener = AppOpsManager.OnOpChangedListener { _, changedPackage ->
        if (changedPackage == null || changedPackage == packageName) notificationHandler.post(refreshNotification)
    }

    final override fun onBind(intent: Intent?): IBinder? = null

    final override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                val op = AppOpsManager.permissionToOp(Manifest.permission.POST_NOTIFICATIONS) ?: return
                getSystemService(AppOpsManager::class.java).startWatchingMode(op, packageName, notificationPermissionListener)
            } catch (failure: RuntimeException) {
                log.w("StreamingModuleService", "Could not watch notification permission", failure)
            }
        }
    }

    final override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            if (intent?.action == StreamingModuleManagerImpl.ACTION_START_MODULE) {
                manager.onServiceStart(service = this, existingController = controller, intent = intent) { handle ->
                    synchronized(gate) { managerHandle = handle }
                    check(tryEnterWaitingForeground(initial = true)) { "Initial foreground promotion rejected" }
                    val created = createController(handle)
                    synchronized(gate) { controller = created }
                    created
                }
            }
        } finally {
            // stopSelfResult keeps an unowned host alive when a newer start is pending.
            if (controller == null && stopSelfResult(startId)) {
                closeForegroundAdmission()
            }
        }
        return START_NOT_STICKY
    }

    /** Build an Exit presentation even when notification delivery is blocked. */
    @MainThread
    private fun buildExitNotification(): Notification {
        val pendingIntent = StreamingModuleActionReceiver.exitAction(this)
        return notifications.buildForeground(StreamingModuleNotifications.ForegroundAction.Exit(pendingIntent))
    }

    @MainThread
    @SuppressLint("InlinedApi")
    private fun tryEnterWaitingForeground(
        initial: Boolean = false,
        notification: Notification = buildExitNotification(),
    ): Boolean {
        @Suppress("DEPRECATION")
        val types = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE
        }
        return tryPromoteForeground(types, notification, initial = initial)
    }

    /**
     * Request capture foreground for [attempt] after consent and before acquiring the projection. Call on
     * Main from the attempt's serialized foreground work after rechecking the attempt, instance admission
     * and permissions. The Service requests `mediaProjection` on API 29+ and adds `microphone` on API 30+
     * when [requiresMicrophoneType] is true.
     *
     * Returns `false` without calling `startForeground` if the handle is missing, the attempt belongs to
     * another instance, the manager no longer admits the instance, or foreground admission is closed. Once
     * those checks pass, an existing owner causes [IllegalStateException], even for a repeat call by that
     * owner.
     *
     * The Service reserves ownership before building the notification. It returns `false` if the attempt
     * loses ownership or admission during construction. A construction failure propagates to the caller. A
     * `true` result means `startForeground` returned and Android reported the exact requested type mask on
     * API 29+. Notification visibility depends on delivery settings.
     *
     * A platform failure or type mismatch closes foreground admission, reports terminal failure and requests
     * controller shutdown. The original exception propagates for a platform failure. A type mismatch throws
     * [IllegalStateException].
     *
     * Complete rollback or cleanup after every entry attempt, even if no grant arrives. See
     * [leaveCaptureForeground] for the release requirements.
     */
    @MainThread
    @SuppressLint("InlinedApi")
    public fun enterCaptureForeground(attempt: StreamingModule.CaptureAttemptId, requiresMicrophoneType: Boolean): Boolean {
        synchronized(gate) {
            val handle = managerHandle ?: return false
            if (foregroundAdmissionClosed || handle.instanceId != attempt.instanceId || !handle.isAdmitted()) return false
            check(captureForegroundOwner == null) { "Another capture owns foreground" }
            captureForegroundOwner = attempt
            hasStopAction = false
        }
        val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                if (requiresMicrophoneType && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        return tryPromoteForeground(types, buildExitNotification(), captureAttempt = attempt)
    }

    /**
     * Updates [attempt]'s foreground notification on Main without changing its ID or foreground types. Set
     * [showStopAction] to `true` after capture is confirmed to offer Stop, or to `false` to restore Exit.
     *
     * Before building the notification and again before posting it, the Service checks that [attempt] owns
     * capture foreground, the requested action differs from the current one, foreground admission is open,
     * and the manager still admits the instance. If any check fails, the update ends. Posting also requires
     * a cached foreground notification.
     *
     * Construction failures propagate even if posting would be skipped. A posting failure closes foreground
     * admission, reports terminal failure, requests controller shutdown and propagates to the caller.
     */
    public suspend fun updateCaptureNotification(attempt: StreamingModule.CaptureAttemptId, showStopAction: Boolean): Unit =
        withContext(Dispatchers.Main.immediate) {
            synchronized(gate) {
                if (captureForegroundOwner != attempt || hasStopAction == showStopAction) return@withContext
                if (foregroundAdmissionClosed || managerHandle?.isAdmitted() != true) return@withContext
            }
            val notification = if (showStopAction) {
                val pendingIntent = StreamingModuleActionReceiver.stopAction(this@StreamingModuleService, attempt)
                notifications.buildForeground(StreamingModuleNotifications.ForegroundAction.StopStream(pendingIntent))
            } else buildExitNotification()
            updateForegroundNotification(attempt, showStopAction, notification)
        }

    /**
     * Releases [attempt]'s capture foreground on Main. To keep the module running, call this after
     * successful media cleanup or rollback and before accepting another attempt. The release waits for Main
     * even if the caller is cancelled.
     *
     * If required media cleanup or rollback fails, report terminal failure, skip this call and continue
     * independent cleanup. During shutdown, call [closeForegroundAdmission] and then
     * [stopAndAwaitDestruction] after cleanup. Destruction clears any remaining ownership.
     *
     * Release starts only if [attempt] owns capture foreground, foreground admission is open and the manager
     * admits the instance. After building Exit, the Service rechecks ownership and admission before
     * restoring waiting foreground. It verifies `NONE` on API 29–33 and `specialUse` on API 34+. Android can
     * also report `NONE` outside foreground.
     *
     * Once release starts, it clears this attempt's ownership even if restoration fails. If another attempt
     * takes over during construction, its ownership and presentation remain intact.
     *
     * Exit construction failures propagate even if admission has closed. If the same owner is still
     * admitted, the Service also closes foreground admission, reports terminal failure and requests
     * controller shutdown. Platform failures and type mismatches follow [enterCaptureForeground].
     */
    public suspend fun leaveCaptureForeground(attempt: StreamingModule.CaptureAttemptId): Unit = withContext(NonCancellable) {
        withContext(Dispatchers.Main.immediate) { releaseCaptureForeground(attempt) }
    }

    @MainThread
    private fun releaseCaptureForeground(attempt: StreamingModule.CaptureAttemptId) {
        val originalHandle = synchronized(gate) {
            if (captureForegroundOwner != attempt || foregroundAdmissionClosed) return
            val handle = managerHandle ?: return
            if (!handle.isAdmitted()) return
            handle
        }
        try {
            val notification = try {
                buildExitNotification()
            } catch (cause: Throwable) {
                val originalController = synchronized(gate) {
                    if (captureForegroundOwner != attempt || managerHandle !== originalHandle || foregroundAdmissionClosed || !originalHandle.isAdmitted()) throw cause
                    closeForegroundAdmissionLocked()
                    captureForegroundOwner = null
                    hasStopAction = false
                    controller
                }
                reportServiceFailure(originalHandle, originalController)
                throw cause
            }
            // The provider may have reentered and released this attempt while building Exit.
            val stillOwnsForeground = synchronized(gate) { captureForegroundOwner == attempt && managerHandle === originalHandle }
            if (stillOwnsForeground) tryEnterWaitingForeground(notification = notification)
        } finally {
            synchronized(gate) {
                if (captureForegroundOwner == attempt && managerHandle === originalHandle) {
                    captureForegroundOwner = null
                    hasStopAction = false
                }
            }
        }
    }

    /**
     * Permanently blocks new foreground promotions and notification posts from this Service and clears the
     * refresh cache. Notification construction that passed the admission check may still run and throw. This
     * call leaves the current Android foreground state unchanged.
     */
    @AnyThread
    public fun closeForegroundAdmission() {
        synchronized(gate) { closeForegroundAdmissionLocked() }
    }

    private fun closeForegroundAdmissionLocked() {
        foregroundAdmissionClosed = true
        cachedForegroundNotification = null
    }

    /**
     * Calls `startForeground` with the Service component's slot ID while foreground admission is open and
     * the manager admits the instance. A `false` result means the Service skipped `startForeground`.
     * Verifies the exact reported type mask on API 29+ for capture promotion and waiting restoration and on
     * API 34+ for the initial promotion. A platform failure or type mismatch closes admission, reports
     * instance failure, and throws.
     */
    @MainThread
    @SuppressLint("InlinedApi")
    private fun tryPromoteForeground(
        serviceTypes: Int,
        notification: Notification,
        initial: Boolean = false,
        captureAttempt: StreamingModule.CaptureAttemptId? = null,
    ): Boolean {
        var actualTypes: Int? = null
        val failure = synchronized(gate) {
            val handle = managerHandle ?: return false
            if (captureAttempt != null && captureForegroundOwner != captureAttempt) return false
            if (foregroundAdmissionClosed || !handle.isAdmitted()) return false
            try {
                ServiceCompat.startForeground(this, handle.foregroundSlot.id, notification, serviceTypes)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    (!initial || Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
                ) {
                    actualTypes = foregroundServiceType
                    check(actualTypes == serviceTypes) {
                        if (initial) "Initial foreground service type was not confirmed" else "Foreground service type was not confirmed"
                    }
                }
                cachedForegroundNotification = notification
                return true
            } catch (cause: Throwable) {
                closeForegroundAdmissionLocked()
                cause
            }
        }
        val attempt = captureForegroundOwner
        if (!initial && captureAttempt == null) {
            val restricted = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) getSystemService(ActivityManager::class.java)?.isBackgroundRestricted else null
            }.getOrNull()
            runCatching {
                log.w("StreamingModuleService", "FGS restore requested=$serviceTypes actual=${actualTypes ?: "unknown"} restricted=${restricted ?: "unknown"}")
            }
        }
        reportServiceFailure()
        if (attempt != null && (serviceTypes and ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION) != 0) {
            log.e(
                "StreamingModuleService",
                "Android capture foreground promotion failed: module=${attempt.instanceId.moduleId.value}, requestedServiceTypes=$serviceTypes",
                failure,
            )
        }
        throw failure
    }

    @MainThread
    private fun updateForegroundNotification(
        attempt: StreamingModule.CaptureAttemptId,
        showStopAction: Boolean,
        notification: Notification,
    ) {
        try {
            synchronized(gate) {
                val handle = managerHandle ?: return
                if (captureForegroundOwner != attempt || hasStopAction == showStopAction) return
                if (foregroundAdmissionClosed || cachedForegroundNotification == null || !handle.isAdmitted()) return
                getSystemService(NotificationManager::class.java).notify(handle.foregroundSlot.id, notification)
                cachedForegroundNotification = notification
                hasStopAction = showStopAction
            }
        } catch (failure: Throwable) {
            closeForegroundAdmission()
            reportServiceFailure()
            throw failure
        }
    }

    /**
     * After a permission change, rechecks delivery and admission before reposting the latest cached
     * notification. Failures are logged.
     */
    @MainThread
    private fun refreshForegroundNotification() {
        try {
            val originalHandle = synchronized(gate) {
                val handle = managerHandle ?: return
                if (foregroundAdmissionClosed || cachedForegroundNotification == null || !handle.isAdmitted()) return
                handle
            }
            if (!notifications.areNotificationsEnabled(StreamingModuleNotifications.Channel.Streaming)) return
            val notificationManager = getSystemService(NotificationManager::class.java)
            val slotId = originalHandle.foregroundSlot.id
            synchronized(gate) {
                if (managerHandle !== originalHandle || foregroundAdmissionClosed || !originalHandle.isAdmitted()) return
                val notification = cachedForegroundNotification ?: return
                notificationManager.notify(slotId, notification)
            }
        } catch (failure: Exception) {
            log.w("StreamingModuleService", "Could not refresh foreground notification", failure)
        }
    }

    /**
     * Call once during module shutdown after capture cleanup settles. The stop request itself does not revoke
     * manager admission. This call closes foreground admission synchronously and requests a stop on Main with
     * `stopSelf` unless destruction has already completed. Caller cancellation cannot skip the stop attempt.
     *
     * The subsequent wait for destruction has no timeout. Cancellation propagates even if the result is
     * already available. If `stopSelf` throws, the call still waits for destruction and returns `false`
     * unless cancelled.
     *
     * Returns `true` only if `stopSelf` returned normally and [onDestroy] observed the cleanup stop request
     * without a Service timeout. The original controller's destruction callback has finished by then, even
     * if it threw. The result does not establish why Android destroyed the Service or whether resource
     * cleanup finished.
     */
    @AnyThread
    public suspend fun stopAndAwaitDestruction(): Boolean {
        closeForegroundAdmission()
        var stopFailure: Throwable? = null
        val stopSucceeded = try {
            withContext(NonCancellable) {
                withContext(Dispatchers.Main.immediate) {
                    if (!destruction.isCompleted) {
                        synchronized(gate) { cleanupStopRequested = true }
                        try {
                            stopSelf()
                        } catch (cause: Throwable) {
                            stopFailure = cause
                            throw cause
                        }
                    }
                }
            }
            true
        } catch (_: Throwable) {
            stopFailure?.let { cause -> log.e("StreamingModuleService", "Android Service stop failed", cause) }
            false
        }
        val expectedStop = destruction.await()
        currentCoroutineContext().ensureActive()
        return stopSucceeded && expectedStop
    }

    final override fun onDestroy() {
        val (originalHandle, originalController, expectedStop) = synchronized(gate) {
            closeForegroundAdmissionLocked()
            captureForegroundOwner = null
            hasStopAction = false
            val hostedController = controller
            controller = null
            Triple(managerHandle, hostedController, cleanupStopRequested && !timedOut)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                getSystemService(AppOpsManager::class.java).stopWatchingMode(notificationPermissionListener)
            }
        } catch (failure: RuntimeException) {
            log.w("StreamingModuleService", "Could not stop watching notification permission", failure)
        } finally {
            notificationHandler.removeCallbacks(refreshNotification)
            try {
                super.onDestroy()
            } finally {
                try {
                    originalController?.onServiceDestroyed()
                } catch (failure: Exception) {
                    log.e("StreamingModuleService", "Controller destruction callback failed", failure)
                } finally {
                    try {
                        if (originalController != null) reportServiceFailure(originalHandle, originalController)
                    } finally {
                        synchronized(gate) { managerHandle = null }
                        destruction.complete(expectedStop)
                    }
                }
            }
        }
    }

    final override fun onTimeout(startId: Int) {
        stopTimedOutService()
    }

    final override fun onTimeout(startId: Int, fgsType: Int) {
        stopTimedOutService()
    }

    /** Request a stop for this Service before reporting terminal failure and requesting controller shutdown. */
    private fun stopTimedOutService() {
        synchronized(gate) { timedOut = true }
        closeForegroundAdmission()
        try {
            stopSelf()
        } catch (cause: Throwable) {
            log.e("StreamingModuleService", "Android Service timeout stop failed", cause)
        } finally {
            reportServiceFailure()
        }
    }

    private fun reportServiceFailure() {
        val (originalHandle, originalController) = synchronized(gate) { managerHandle to controller }
        reportServiceFailure(originalHandle, originalController)
    }

    /**
     * Call outside `gate` with the original handle and controller. Reporting failure can synchronously
     * reenter controller shutdown.
     */
    private fun reportServiceFailure(
        originalHandle: StreamingModule.Controller.ManagerHandle?,
        originalController: StreamingModule.Controller?,
    ) {
        try {
            originalHandle?.reportTerminalFailure()
        } catch (cause: Throwable) {
            log.e("StreamingModuleService", "Failed to report Service loss", cause)
        } finally {
            try {
                originalController?.requestModuleShutdown()
            } catch (cause: Throwable) {
                log.e("StreamingModuleService", "Failed to request module shutdown", cause)
            }
        }
    }
}
