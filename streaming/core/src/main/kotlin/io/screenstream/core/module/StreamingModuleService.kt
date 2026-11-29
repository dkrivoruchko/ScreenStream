package io.screenstream.core.module

import android.Manifest
import android.annotation.SuppressLint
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
 * Base Android Service that hosts one module instance's controller and foreground notification.
 *
 * The manager starts it with ordinary `startService`. For an admitted start, the Service requests waiting
 * foreground with an Exit action and confirms the `specialUse` type on API 34+ before calling
 * [createController]. An unowned Service stops unless a newer start is pending. It ignores stale and
 * duplicate starts and rejects a new admitted instance while hosting a previous controller. The controller
 * owns module work and cleanup, which can outlive this Service, and ends it through [stopAndAwaitDestruction].
 * A foreground failure reports instance failure and requests controller shutdown; an Android Service timeout first
 * requests this Service's stop, then does the same.
 * Capture-foreground ownership covers only this Service's presentation, not media. Destruction ends it
 * before the controller is notified, so later or reentrant capture-foreground calls do nothing and
 * [enterCaptureForeground] returns false. If the controller's destruction callback throws an [Exception],
 * the Service reports instance failure and requests controller shutdown.
 *
 * Declare the concrete Service in the manager's process with `android:exported="false"`.
 * Declare `specialUse` and `mediaProjection` foreground types, adding `microphone` when used.
 * Supply `android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE` on the Service and declare
 * `FOREGROUND_SERVICE` and the applicable type permissions in the merged app manifest.
 * Binding is unsupported, and starts are not sticky.
 */
public abstract class StreamingModuleService : Service() {
    /**
     * Creates the inert controller for [managerHandle]'s instance on Main after the Service requests
     * waiting foreground and, on API 34+, confirms the `specialUse` type. Defer module work and resource
     * acquisition to [StreamingModule.Controller.startModule]. The manager verifies the controller's identity
     * and starts it only if the instance is still admitted; otherwise it requests shutdown. A thrown
     * exception fails the instance.
     */
    protected abstract fun createController(managerHandle: StreamingModule.Controller.ManagerHandle): StreamingModule.Controller

    private val log: Logger by inject { parametersOf(this) }
    private val manager: StreamingModuleManagerImpl by inject(mode = LazyThreadSafetyMode.NONE)
    private val notifications: StreamingModuleNotifications by inject(mode = LazyThreadSafetyMode.NONE)
    private val gate: Any = Any()
    private var controller: StreamingModule.Controller? = null
    private var managerHandle: StreamingModule.Controller.ManagerHandle? = null
    private var foregroundAdmissionClosed: Boolean = false
    private var foregroundNotification: Notification? = null

    // Main only: the attempt that owns capture foreground, and whether its notification shows Stop.
    private var foregroundAttempt: StreamingModule.CaptureAttemptId? = null
    private var showsCaptureStop: Boolean = false
    private var terminalStopRequested: Boolean = false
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
                val op = AppOpsManager.permissionToOp(Manifest.permission.POST_NOTIFICATIONS)
                if (op != null) getSystemService(AppOpsManager::class.java).startWatchingMode(op, packageName, notificationPermissionListener)
            } catch (failure: RuntimeException) {
                log.w("StreamingModuleService", "Could not watch notification permission", failure)
            }
        }
    }

    final override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            if (intent?.action == StreamingModuleManagerImpl.ACTION_START_MODULE) {
                manager.onServiceStart(service = this, existingController = controller, intent = intent) { originalManagerHandle ->
                    synchronized(gate) { managerHandle = originalManagerHandle }
                    check(tryEnterWaitingForeground(initial = true)) { "Initial foreground promotion rejected" }
                    createController(originalManagerHandle).also { created -> synchronized(gate) { controller = created } }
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
        val originalManagerHandle = synchronized(gate) { checkNotNull(managerHandle) }
        val action = StreamingModuleActionReceiver.exitAction(this, originalManagerHandle.instanceId)
        return notifications.buildForeground(StreamingModuleNotifications.ForegroundAction.Exit(action))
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
     * Promotes this Service to `mediaProjection` foreground (type on API 29+), adding `microphone` on
     * API 30+ when [requiresMicrophoneType], after consent and before projection acquisition. Call on
     * Main from the attempt's serialized foreground work after rechecking the attempt, admission, and
     * permissions.
     *
     * Returns false without requesting an Android promotion if there is no instance handle, the attempt belongs
     * to another instance, the instance is no longer current, foreground admission is closed, or the attempt
     * lost ownership during notification construction. True means `startForeground` returned and, on API 29+,
     * Android reported the exact requested type mask.
     * Notification visibility follows delivery settings. Throws when capture foreground already has an
     * owner, including a repeated call for the owning attempt. Notification construction failures propagate
     * to the caller, which still owns rollback. A platform failure or type mismatch closes foreground
     * admission and reports instance failure. The original platform failure is rethrown. A type mismatch
     * throws [IllegalStateException]. Once [attempt] has called this, its rollback or cleanup must call
     * [leaveCaptureForeground].
     */
    @MainThread
    @SuppressLint("InlinedApi")
    public fun enterCaptureForeground(attempt: StreamingModule.CaptureAttemptId, requiresMicrophoneType: Boolean): Boolean {
        synchronized(gate) {
            val original = managerHandle ?: return false
            if (foregroundAdmissionClosed || original.instanceId != attempt.instanceId || !original.isCurrent()) return false
            check(foregroundAttempt == null) { "Another capture owns foreground" }
            foregroundAttempt = attempt
            showsCaptureStop = false
        }
        val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                if (requiresMicrophoneType && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        return tryPromoteForeground(types, buildExitNotification(), captureAttempt = attempt)
    }

    /**
     * Switches [attempt]'s foreground notification on Main: true shows Stop after capture is confirmed;
     * false restores Exit. Returns early when [attempt] does not own capture foreground or the presentation
     * is unchanged. Otherwise it builds the content first, then posts it under the same ID, keeping the
     * foreground types. It skips the post if foreground admission closed, the instance is no longer current,
     * the attempt lost ownership, or the requested presentation is already current when construction returns.
     * Construction failures propagate even when posting would be skipped. A posting failure closes foreground
     * admission, reports instance failure, requests controller shutdown, and rethrows the failure.
     */
    public suspend fun updateCaptureNotification(attempt: StreamingModule.CaptureAttemptId, active: Boolean): Unit =
        withContext(Dispatchers.Main.immediate) {
            if (foregroundAttempt != attempt || showsCaptureStop == active) return@withContext
            val notification = if (active) {
                val action = StreamingModuleActionReceiver.stopAction(this@StreamingModuleService, attempt)
                notifications.buildForeground(StreamingModuleNotifications.ForegroundAction.StopStream(action))
            } else buildExitNotification()
            updateForegroundNotification(attempt, active, notification)
        }

    /**
     * Releases [attempt]'s capture foreground on Main after its media cleanup or rollback settles, even
     * when the caller is cancelled. The controller must invoke the release, which still waits for Main.
     * A release without a matching owner is ignored, including rollback for an attempt that never acquired
     * ownership. The owning attempt builds Exit even if admission has closed. It restores waiting foreground
     * only while both instance and foreground admission remain open. It verifies that Android reports
     * `NONE` on API 29–33 and `specialUse` on API 34+. Android can also report `NONE` outside foreground.
     *
     * If another attempt takes ownership during Exit construction, the earlier release leaves the new
     * owner and its presentation intact even if construction fails.
     *
     * Ownership is cleared even when restoration fails. An Exit construction failure while the same
     * owner is still admitted closes foreground admission, reports instance failure and requests controller
     * shutdown. The construction failure propagates even if admission has closed. A platform failure or
     * type mismatch is handled as in [enterCaptureForeground].
     */
    public suspend fun leaveCaptureForeground(attempt: StreamingModule.CaptureAttemptId): Unit = withContext(NonCancellable) {
        withContext(Dispatchers.Main.immediate) { releaseCaptureForeground(attempt) }
    }

    @MainThread
    private fun releaseCaptureForeground(attempt: StreamingModule.CaptureAttemptId) {
        val originalHandle = synchronized(gate) {
            if (foregroundAttempt != attempt) return
            managerHandle ?: return
        }
        try {
            val notification = try {
                buildExitNotification()
            } catch (cause: Throwable) {
                val originalController = synchronized(gate) {
                    if (foregroundAttempt != attempt || managerHandle !== originalHandle || foregroundAdmissionClosed || !originalHandle.isCurrent()) throw cause
                    foregroundAdmissionClosed = true
                    foregroundNotification = null
                    foregroundAttempt = null
                    showsCaptureStop = false
                    controller
                }
                reportServiceFailure(originalHandle, originalController)
                throw cause
            }
            // The provider may have reentered and released this attempt while building Exit.
            val stillOwnsForeground = synchronized(gate) { foregroundAttempt == attempt && managerHandle === originalHandle }
            if (stillOwnsForeground) tryEnterWaitingForeground(notification = notification)
        } finally {
            synchronized(gate) {
                if (foregroundAttempt == attempt && managerHandle === originalHandle) {
                    foregroundAttempt = null
                    showsCaptureStop = false
                }
            }
        }
    }

    /**
     * Permanently blocks later Android foreground promotions and content posts and clears the refresh cache.
     * An owning attempt can still reach notification construction. The current Android foreground state
     * remains until the Service stops.
     */
    @AnyThread
    public fun closeForegroundAdmission() {
        synchronized(gate) {
            foregroundAdmissionClosed = true
            foregroundNotification = null
        }
    }

    /**
     * Calls `startForeground` with the instance's slot ID while admission is open and the instance is
     * current. False means Android was not called. Verifies the exact reported type mask on API 29+
     * for capture promotion and waiting restoration and on API 34+ for the initial promotion.
     * A platform failure or type mismatch closes admission, reports instance failure, and throws.
     */
    @MainThread
    @SuppressLint("InlinedApi")
    private fun tryPromoteForeground(
        serviceTypes: Int,
        notification: Notification,
        initial: Boolean = false,
        captureAttempt: StreamingModule.CaptureAttemptId? = null,
    ): Boolean {
        var startForegroundReturned = false
        val failure = synchronized(gate) {
            val originalManagerHandle = managerHandle ?: return false
            if (captureAttempt != null && foregroundAttempt != captureAttempt) return false
            if (foregroundAdmissionClosed || serviceTypes < 0 || !originalManagerHandle.isCurrent()) return false
            try {
                ServiceCompat.startForeground(this, originalManagerHandle.foregroundSlot.id, notification, serviceTypes)
                startForegroundReturned = true
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    (!initial || Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
                ) {
                    check(foregroundServiceType == serviceTypes) {
                        if (initial) "Initial foreground service type was not confirmed" else "Foreground service type was not confirmed"
                    }
                }
                foregroundNotification = notification
                null
            } catch (cause: Throwable) {
                foregroundAdmissionClosed = true
                foregroundNotification = null
                cause
            }
        }
        if (failure == null) return true
        val attempt = foregroundAttempt
        reportServiceFailure()
        if (!startForegroundReturned && attempt != null && (serviceTypes and ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION) != 0) {
            log.e(
                "StreamingModuleService",
                "Android capture foreground promotion failed: module=${attempt.instanceId.moduleId.value}, requestedServiceTypes=$serviceTypes",
                failure,
            )
        }
        throw failure
    }

    /** Content-only update using the existing foreground type mask. */
    @MainThread
    private fun updateForegroundNotification(
        attempt: StreamingModule.CaptureAttemptId,
        active: Boolean,
        notification: Notification,
    ) {
        try {
            synchronized(gate) {
                val original = managerHandle ?: return
                if (foregroundAttempt != attempt || showsCaptureStop == active) return
                if (foregroundAdmissionClosed || foregroundNotification == null || !original.isCurrent()) return
                getSystemService(NotificationManager::class.java).notify(original.foregroundSlot.id, notification)
                foregroundNotification = notification
                showsCaptureStop = active
            }
        } catch (failure: Throwable) {
            closeForegroundAdmission()
            reportServiceFailure()
            throw failure
        }
    }

    /** Re-posts the current foreground notification after a notification-permission change; failures are logged. */
    @MainThread
    private fun refreshForegroundNotification() {
        try {
            val original = synchronized(gate) {
                val original = managerHandle ?: return
                if (foregroundAdmissionClosed || foregroundNotification == null || !original.isCurrent()) return
                original
            }
            if (!notifications.areNotificationsEnabled(StreamingModuleNotifications.Channel.Streaming)) return
            val notificationManager = getSystemService(NotificationManager::class.java)
            val slotId = original.foregroundSlot.id
            synchronized(gate) {
                if (managerHandle !== original || foregroundAdmissionClosed || !original.isCurrent()) return
                val notification = foregroundNotification ?: return
                notificationManager.notify(slotId, notification)
            }
        } catch (failure: Exception) {
            log.w("StreamingModuleService", "Could not refresh foreground notification", failure)
        }
    }

    /**
     * Closes foreground admission synchronously, then calls `stopSelf` on Main unless destruction has
     * already completed. Caller cancellation cannot skip this stop attempt. The subsequent wait for
     * destruction has no timeout and is cancellable, including when the result is already available.
     * Call once from the controller's cleanup, after capture cleanup settles.
     *
     * Returns true after `stopSelf` returned normally, destruction recorded the stop request without
     * a timeout, and the original controller's destruction callback exited, including by throwing.
     * A thrown stop call still waits for destruction, then returns false. Android's reason for
     * destroying the Service and final resource cleanup are outside the receipt's scope.
     */
    @AnyThread
    public suspend fun stopAndAwaitDestruction(): Boolean {
        closeForegroundAdmission()
        var stopFailure: Throwable? = null
        val stopSucceeded = try {
            withContext(NonCancellable) {
                withContext(Dispatchers.Main.immediate) {
                    if (!destruction.isCompleted) {
                        synchronized(gate) { terminalStopRequested = true }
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
            foregroundAdmissionClosed = true
            foregroundNotification = null
            foregroundAttempt = null
            showsCaptureStop = false
            val original = controller
            controller = null
            Triple(managerHandle, original, terminalStopRequested && !timedOut)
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
                    reportServiceFailure(originalHandle, originalController)
                } finally {
                    synchronized(gate) { managerHandle = null }
                    destruction.complete(expectedStop)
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

    /** Stop this exact platform Service before asking its controller to close ordinary work. */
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

    private fun reportServiceFailure(
        originalHandle: StreamingModule.Controller.ManagerHandle?,
        originalController: StreamingModule.Controller?,
    ) {
        try {
            originalHandle?.reportFailed()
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
