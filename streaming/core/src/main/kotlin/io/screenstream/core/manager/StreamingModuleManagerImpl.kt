package io.screenstream.core.manager

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.annotation.MainThread
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.screenstream.core.StreamingModuleManager
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModuleNotifications
import io.screenstream.core.settings.StreamingSettingsStore
import io.screenstream.shared.logging.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import org.koin.core.annotation.Singleton
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.koin.core.parameter.parametersOf
import java.util.Collections
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/**
 * Main owns transitions and state publication. Each launch guards admission, pending reports and its
 * cleanup deadline under its own lock. A worker can revoke admission and request shutdown before Main
 * applies a failure.
 *
 * Startup and cleanup deadlines use elapsed realtime. Heartbeat age uses uptime. See
 * [StreamingModuleManager] and [StreamingModule.Controller.ManagerHandle.reportStatus] for the
 * timing rules.
 *
 * @param modules Registered modules in any order.
 * @param androidContext Application context used to start the Service and verify its component.
 * @param streamingSettings Store for the saved module selection.
 * @param notifications Provider for the generic problem notification.
 * @param dispatcher Main dispatcher for transitions, state publication and applying reports.
 */
@Singleton(binds = [StreamingModuleManager::class, StreamingModuleManagerImpl::class])
internal class StreamingModuleManagerImpl internal constructor(
    modules: List<StreamingModule>,
    private val androidContext: Context,
    private val streamingSettings: StreamingSettingsStore,
    notifications: StreamingModuleNotifications,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main,
) : StreamingModuleManager, KoinComponent {
    private val log: Logger by inject { parametersOf(this) }

    override val modules: List<StreamingModule> = Collections.unmodifiableList(modules.sortedByDescending { it.priority }).also {
        require(it.isNotEmpty()) { "At least one streaming module is required" }
        require(it.distinctBy { module -> module.priority }.size == it.size) { "Streaming module priorities must be unique" }
        require(it.all { module -> module.id.value.isNotBlank() }) { "Streaming module IDs must not be blank" }
    }

    private val moduleById: Map<StreamingModule.Id, StreamingModule> = this.modules.associateBy { it.id }.also {
        require(it.size == this.modules.size) { "Streaming module IDs must be unique" }
    }
    private val foregroundSlotByService: Map<Class<out Service>, StreamingModuleNotifications.ForegroundSlot> = buildMap {
        for (module in this@StreamingModuleManagerImpl.modules) {
            val foregroundSlot = module.foregroundSlot
            require(foregroundSlot.id > 0 && foregroundSlot.id != StreamingModuleNotifications.NOTIFICATION_ID_MODULE_ERROR) {
                "Foreground slots must be positive and distinct from the module error slot"
            }
            val previous = put(module.serviceClass, foregroundSlot)
            require(previous == null || previous.id == foregroundSlot.id) {
                "A Service component must use the same foreground slot for every module"
            }
        }
        require(values.distinctBy { it.id }.size == size) { "Different Service components must use different foreground slots" }
    }
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val errorNotification = ModuleErrorNotificationCoordinator(notifications)

    private var rememberedModuleId: StreamingModule.Id? = null
    private var currentInstance: LaunchRecord? = null
    private var transitionJob: Job? = null

    // Exit clears the token. A fresh token prevents old settings reads from taking effect after a return to NoModule.
    private var appEntryToken: Any? = Any()

    private val deadlineWake = Channel<Unit>(Channel.CONFLATED)
    private var lastSettingsWrite: Job? = null

    override val state: StateFlow<StreamingModuleManager.State>
        field = MutableStateFlow<StreamingModuleManager.State>(StreamingModuleManager.State.NoModule)

    @MainThread
    override fun enterApp() {
        if (state.value != StreamingModuleManager.State.Closed) return
        appEntryToken = Any()
        publishState()
    }

    @MainThread
    override suspend fun openInitialModule(): Boolean {
        if (transitionJob != null || currentInstance != null) return false
        val requestEntryToken = appEntryToken ?: return false
        val rememberedIdAtRequest = rememberedModuleId
        // Propagate cancellation immediately. A read error matters only if this request can still claim the opening.
        val savedIdResult = if (rememberedIdAtRequest == null) {
            try {
                Result.success(streamingSettings.read().selectedModuleId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (cause: Exception) {
                Result.failure(cause)
            }
        } else null

        currentCoroutineContext().ensureActive()
        if (appEntryToken !== requestEntryToken || transitionJob != null || currentInstance != null || rememberedModuleId != rememberedIdAtRequest) return false
        val savedId = savedIdResult?.getOrThrow()
        val target = rememberedIdAtRequest ?: savedId?.takeIf { it in moduleById } ?: modules.first().id
        val needsInitialSelection = rememberedIdAtRequest == null && savedId == null
        rememberedModuleId = target
        if (needsInitialSelection) {
            persistSettings { if (selectedModuleId == null) copy(selectedModuleId = target) else this }
        }
        beginOpening(target)
        return needsInitialSelection
    }

    @MainThread
    override fun selectModule(moduleId: StreamingModule.Id) {
        if (transitionJob != null) return
        if (moduleId !in moduleById) {
            log.w("Select", "Unknown streaming module ID=$moduleId")
            return
        }
        val instance = currentInstance ?: return
        if (instance.instanceId.moduleId == moduleId || !instance.canBeReplaced()) return
        rememberedModuleId = moduleId
        persistSettings { copy(selectedModuleId = moduleId) }
        beginOpening(moduleId)
    }

    @MainThread
    override fun restartModule(expectedInstanceId: StreamingModule.InstanceId) {
        if (transitionJob != null) return
        val instance = currentInstance ?: return
        if (instance.instanceId != expectedInstanceId || !instance.canBeReplaced()) return
        beginOpening(expectedInstanceId.moduleId)
    }

    @MainThread
    override fun exit(): Boolean {
        val accepted = appEntryToken != null
        if (accepted) beginExit()
        wakeTransitionWaiter()
        return accepted
    }

    @MainThread
    override fun requestStreamStop(attempt: StreamingModule.CaptureAttemptId, fromNotification: Boolean) {
        try {
            controllerForCommands(attempt.instanceId)?.requestStreamStop(attempt, fromNotification)
        } catch (error: Exception) {
            log.e("ExternalStop", "Failed to dispatch Stop for attempt=$attempt", error)
        }
    }

    override fun requestRecovery(instanceId: StreamingModule.InstanceId, errorToken: Uuid) {
        scope.launch {
            wakeTransitionWaiter()
            try {
                controllerForCommands(instanceId)?.requestRecovery(errorToken)
            } catch (error: Exception) {
                log.e("Recovery", "Failed to dispatch recovery for instanceId=$instanceId", error)
            }
        }
    }

    @Composable
    override fun InstanceContent(
        instanceId: StreamingModule.InstanceId,
        fallback: @Composable () -> Unit,
        layout: @Composable (StreamingModule.Ui) -> Unit,
    ) {
        // The collected controller and its composition belong to this launch.
        key(instanceId) {
            val owner = currentInstance?.takeIf { it.instanceId == instanceId }
            val controller = owner?.uiController?.collectAsStateWithLifecycle()?.value
            if (controller != null && owner.isAdmitted()) controller.Content(layout) else fallback()
        }
    }

    /** Install the opening job before closing the previous instance or publishing state. Either can reenter the manager. */
    private fun beginOpening(target: StreamingModule.Id) {
        val previous = currentInstance?.takeUnless { it.finishReportAccepted }
        lateinit var opening: Job
        opening = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (previous != null) {
                    awaitUntil(previous.cleanupSettled, checkNotNull(previous.cleanupWaitDeadlineElapsedMillis))
                }
                if (transitionJob !== opening) return@launch
                val instance = launchInstance(target)
                // The first status is still eligible at the deadline itself.
                val startupSettled = awaitUntil(instance.startupSettled, instance.firstStatusDeadlineElapsedMillis + 1L)
                if (transitionJob !== opening) return@launch
                if (!startupSettled) failInstance(instance, firstStatusDeadlineExpired = true)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                log.e("Initialize", "Failed to open streaming module", error)
                throw error
            } finally {
                if (transitionJob === opening) {
                    transitionJob = null
                    publishState()
                }
            }
        }
        transitionJob = opening
        previous?.beginClosing()
        try {
            publishState()
        } finally {
            opening.start()
        }
    }

    /**
     * Install the Exit job before cancelling an opening or requesting shutdown so reentrant calls see the
     * transition. If no wait remains, publish `Closed` directly. Cleanup may continue independently.
     */
    private fun beginExit() {
        appEntryToken = null
        val previousTransition = transitionJob
        val instance = currentInstance
        lateinit var exiting: Job
        exiting = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (instance != null && !instance.finishReportAccepted) {
                    awaitUntil(instance.cleanupSettled, checkNotNull(instance.cleanupWaitDeadlineElapsedMillis))
                }
            } finally {
                finishExit(exiting)
            }
        }
        transitionJob = exiting
        previousTransition?.cancel()
        instance?.beginClosing()
        val deadline = instance?.takeUnless { it.finishReportAccepted }?.cleanupWaitDeadlineElapsedMillis
        if (deadline == null || deadline <= SystemClock.elapsedRealtime()) {
            exiting.cancel()
            finishExit(exiting)
            return
        }
        try {
            publishState()
        } finally {
            exiting.start()
        }
    }

    private fun finishExit(exiting: Job) {
        if (transitionJob !== exiting) return
        currentInstance = null
        transitionJob = null
        publishState()
    }

    /**
     * Returns `true` if [signal] is complete at the start of a check. Otherwise returns `false` at or past
     * [deadlineElapsedMillis]. Recheck both after each wake or timeout using elapsed realtime.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun awaitUntil(signal: CompletableDeferred<Unit>, deadlineElapsedMillis: Long): Boolean {
        while (true) {
            if (signal.isCompleted) return true
            val remainingMillis = deadlineElapsedMillis - SystemClock.elapsedRealtime()
            if (remainingMillis <= 0L) return false
            select {
                signal.onAwait { }
                deadlineWake.onReceive { }
                onTimeout(remainingMillis.milliseconds) { }
            }
        }
    }

    @MainThread
    private fun controllerForCommands(instanceId: StreamingModule.InstanceId): StreamingModule.Controller? {
        val instance = currentInstance ?: return null
        if (transitionJob != null || instance.instanceId != instanceId || !instance.hasStatus()) return null
        return instance.admittedController()
    }

    /**
     * Set the current instance and its first status deadline before calling `startService`. Signal the end of
     * dispatch even on failure so shutdown can proceed.
     */
    private fun launchInstance(moduleId: StreamingModule.Id): LaunchRecord {
        val instance = LaunchRecord(StreamingModule.InstanceId(moduleId), moduleById.getValue(moduleId).serviceClass)
        currentInstance = instance
        instance.admitStartup()
        try {
            val startDispatched = try {
                val startIntent = Intent(androidContext, instance.serviceClass).apply {
                    action = ACTION_START_MODULE
                    putExtra(EXTRA_MODULE_ID, instance.instanceId.moduleId.value)
                    putExtra(EXTRA_INSTANCE_UUID, instance.instanceId.uuid.toString())
                }
                androidContext.startService(startIntent) != null
            } catch (error: Throwable) {
                log.e("Startup", "Android module startup failed: module=${moduleId.value}, instanceId=${instance.instanceId.uuid}", error)
                false
            }
            if (!startDispatched) instance.reportFailure(null)
        } finally {
            instance.startDispatchDone.complete(Unit)
        }
        return instance
    }

    private fun failInstance(
        instance: LaunchRecord,
        @StringRes messageResource: Int? = null,
        firstStatusDeadlineExpired: Boolean = false,
    ) {
        val startupTimedOut = firstStatusDeadlineExpired && instance.state == LaunchState.Starting && !instance.isClosing
        if (!instance.fail(messageResource)) return
        if (!instance.finishReportAccepted) instance.requestModuleShutdown()
        try {
            if (currentInstance === instance && !instance.isClosing) publishState()
        } finally {
            instance.startupSettled.complete(Unit)
        }
        if (startupTimedOut && !instance.failureReportAccepted) {
            log.w(
                "Startup",
                "First status deadline expired: module=${instance.instanceId.moduleId.value}, controllerSetupStarted=${instance.controllerSetupStarted}",
            )
        }
    }

    /**
     * Prompt the active transition to recheck its wait. Wakeups can coalesce. [handleStatusReport] checks the
     * first status deadline independently.
     */
    private fun wakeTransitionWaiter() {
        deadlineWake.trySend(Unit)
    }

    private fun handleStatusReport(instance: LaunchRecord, status: StreamingModule.Status, heartbeatAtUptimeMillis: Long) {
        if (currentInstance !== instance) return
        if (instance.state == LaunchState.Starting && !instance.checkFirstStatusDeadline()) {
            failInstance(instance, firstStatusDeadlineExpired = true)
            return
        }
        if (!instance.acceptStatus(status, heartbeatAtUptimeMillis)) return
        try {
            publishState()
        } finally {
            instance.startupSettled.complete(Unit)
        }
    }

    private fun handleFailureReport(instance: LaunchRecord, messageResource: Int?) {
        if (currentInstance !== instance || instance.isClosing || instance.finishReportAccepted) return
        failInstance(instance, if (instance.hasStatus()) messageResource else null)
    }

    private fun handleFinishedReport(instance: LaunchRecord, cleanupConfirmed: Boolean) {
        if (!instance.markFinished(cleanupConfirmed)) return
        if (currentInstance === instance) publishState()
    }

    private fun handleHeartbeatCheck(instance: LaunchRecord) {
        if (currentInstance === instance && instance.markUnresponsiveIfStale()) publishState()
    }

    private fun publishState() {
        state.value = when {
            appEntryToken == null -> if (transitionJob != null) StreamingModuleManager.State.Closing else StreamingModuleManager.State.Closed
            transitionJob != null -> StreamingModuleManager.State.Opening
            else -> currentInstance?.let { instance ->
                when (val launch = instance.state) {
                    is LaunchState.Running -> StreamingModuleManager.State.Running(instance.instanceId, launch.status)
                    is LaunchState.Unresponsive -> StreamingModuleManager.State.Unresponsive(instance.instanceId, launch.lastStatus)
                    is LaunchState.Failed -> StreamingModuleManager.State.Failed(instance.instanceId, launch.messageResource)
                    LaunchState.Starting, LaunchState.Stopped -> StreamingModuleManager.State.NoModule
                }
            } ?: StreamingModuleManager.State.NoModule
        }
        // A synchronous collector may publish a newer state during assignment.
        errorNotification.update(state)
    }

    /**
     * Ignore starts with an unexpected action, missing identity, invalid UUID, stale instance or closed
     * admission. Ignore duplicates once controller setup has started.
     *
     * For an otherwise eligible start, report failure if [service] or the intent component does not match the
     * registered Service. If [existingController] is present, leave it in place and report failure for the
     * new instance.
     *
     * Recheck admission before starting setup. Invoke [createController] at most once per instance. The
     * callback requests waiting foreground before creating the controller. See
     * [io.screenstream.core.module.StreamingModuleService] for the promotion contract.
     */
    @MainThread
    internal fun onServiceStart(
        service: Service,
        existingController: StreamingModule.Controller?,
        intent: Intent?,
        createController: (StreamingModule.Controller.ManagerHandle) -> StreamingModule.Controller,
    ) {
        wakeTransitionWaiter()
        if (intent?.action != ACTION_START_MODULE) return
        val moduleId = intent.getStringExtra(EXTRA_MODULE_ID) ?: return
        val instanceUuidText = intent.getStringExtra(EXTRA_INSTANCE_UUID) ?: return
        val instanceId = runCatching { StreamingModule.InstanceId(StreamingModule.Id(moduleId), Uuid.parse(instanceUuidText)) }.getOrNull() ?: return
        val instance = currentInstance?.takeIf { it.instanceId == instanceId } ?: return
        if (!instance.isAdmitted() || instance.controllerSetupStarted) return
        if (!instance.serviceClass.isInstance(service) || intent.component != ComponentName(androidContext, instance.serviceClass)) {
            instance.reportFailure(null)
            return
        }
        if (existingController != null) {
            log.w("Startup", "Service=${instance.serviceClass.name} still hosts an existing controller; rejecting instanceId=$instanceId")
            instance.reportFailure(null)
            return
        }
        instance.installController(createController)
    }

    private fun persistSettings(transform: StreamingSettingsStore.Data.() -> StreamingSettingsStore.Data) {
        val previousWrite = lastSettingsWrite
        lastSettingsWrite = scope.launch {
            previousWrite?.join()
            try {
                streamingSettings.updateData(transform)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                log.e("SettingsWrite", "Failed to save streaming settings", error)
            }
        }
    }

    /** Tracks one launch and coordinates shutdown. The controller owns module resources and cleanup. */
    private inner class LaunchRecord(val instanceId: StreamingModule.InstanceId, val serviceClass: Class<out Service>) {
        private val gate = Any()
        val startDispatchDone = CompletableDeferred<Unit>()

        // These signals end transition waits. Startup can fail and cleanup can remain unconfirmed.
        val startupSettled = CompletableDeferred<Unit>()
        val cleanupSettled = CompletableDeferred<Unit>()
        var firstStatusDeadlineElapsedMillis = Long.MAX_VALUE
            private set
        private var controllerSetupCompletion: CompletableDeferred<Unit>? = null
        val uiController = MutableStateFlow<StreamingModule.Controller?>(null)
        private var controller: StreamingModule.Controller? = null
        val controllerSetupStarted: Boolean
            get() = controllerSetupCompletion != null
        private var shutdownRequestFailed = false
        private var pendingStatus: Report.Status? = null
        private var pendingFailure: Report.Failed? = null
        private var pendingFinished: Report.Finished? = null
        private var draining = false

        @Volatile
        var failureReportAccepted = false
            private set

        @Volatile
        private var shutdownRequested = false

        @Volatile
        private var admittedUntilElapsedMillis = Long.MIN_VALUE
        var state: LaunchState = LaunchState.Starting
            private set

        @Volatile
        var cleanupWaitDeadlineElapsedMillis: Long? = null
            private set

        private var heartbeatCheck: Job? = null
        var finishReportAccepted = false
            private set
        var isClosing = false
            private set

        private val managerHandle = object : StreamingModule.Controller.ManagerHandle {
            override val instanceId: StreamingModule.InstanceId = this@LaunchRecord.instanceId
            override val foregroundSlot: StreamingModuleNotifications.ForegroundSlot = foregroundSlotByService.getValue(serviceClass)
            override fun isAdmitted(): Boolean = this@LaunchRecord.isAdmitted()

            override fun reportStatus(status: StreamingModule.Status, heartbeatAtUptimeMillis: Long) {
                synchronized(gate) {
                    if (!this@LaunchRecord.isAdmitted()) return
                    val attempt = status.captureAttempt
                    if (status.isStreaming && attempt == null) return
                    if (attempt != null && attempt.instanceId != instanceId) return
                    val pendingHeartbeat = pendingStatus?.heartbeatAtUptimeMillis
                    if (pendingHeartbeat == null || heartbeatAtUptimeMillis >= pendingHeartbeat) {
                        pendingStatus = Report.Status(status, heartbeatAtUptimeMillis)
                    }
                }
                scheduleReportDrain()
            }

            override fun reportTerminalFailure(messageResource: Int?) = reportFailure(messageResource)
        }

        /**
         * Retain the controller returned by [factory] before checking its identity so shutdown can reach even a
         * rejected or late result. Publishing the controller can reenter shutdown. Recheck admission before
         * starting it.
         */
        fun installController(factory: (StreamingModule.Controller.ManagerHandle) -> StreamingModule.Controller) {
            val setup = synchronized(gate) {
                if (!isAdmitted() || controllerSetupStarted) return
                CompletableDeferred<Unit>().also { controllerSetupCompletion = it }
            }
            try {
                val created = factory(managerHandle)
                synchronized(gate) { controller = created }
                check(created.instanceId == instanceId) { "Controller identity does not match its launch" }
                if (!isAdmitted()) {
                    requestControllerShutdown(created); return
                }
                uiController.value = created
                if (isAdmitted()) created.startModule() else requestControllerShutdown(created)
            } catch (error: Throwable) {
                log.e(
                    "Startup",
                    "Module controller startup failed: module=${instanceId.moduleId.value}, " +
                            "startupRemainingMs=${firstStatusDeadlineElapsedMillis - SystemClock.elapsedRealtime()}, instanceId=${instanceId.uuid}",
                    error,
                )
                reportFailure(null)
            } finally {
                setup.complete(Unit)
            }
        }

        fun admittedController(): StreamingModule.Controller? = synchronized(gate) { controller?.takeIf { isAdmitted() } }

        fun reportFailure(messageResource: Int?) {
            synchronized(gate) {
                if (cleanupWaitDeadlineElapsedMillis != null) return
                recordCleanupWaitDeadline()
                failureReportAccepted = true
                pendingFailure = Report.Failed(messageResource)
            }
            scheduleReportDrain()
            requestModuleShutdown()
        }

        private fun requestControllerShutdown(targetController: StreamingModule.Controller) {
            // Startup can expire during installation before Main processes the timeout.
            synchronized(gate) { recordCleanupWaitDeadline() }
            try {
                targetController.requestModuleShutdown()
            } catch (error: Throwable) {
                synchronized(gate) { shutdownRequestFailed = true }
                log.e("Shutdown", "Module shutdown failed", error)
            }
        }

        /** Call under [gate] so concurrent requests keep the first deadline. */
        private fun recordCleanupWaitDeadline() {
            if (cleanupWaitDeadlineElapsedMillis == null) {
                cleanupWaitDeadlineElapsedMillis = SystemClock.elapsedRealtime() + CLEANUP_WAIT_TIMEOUT.inWholeMilliseconds
            }
        }

        /**
         * Close admission and request shutdown of any controller already held. After dispatch and any setup
         * finish, request shutdown on Main if a controller is present. This covers late creation and may repeat
         * an earlier request. A single cleanup wait per launch continues independently of transition deadlines.
         */
        fun requestModuleShutdown() {
            synchronized(gate) {
                if (shutdownRequested) return
                recordCleanupWaitDeadline()
                shutdownRequested = true
            }
            revokeAdmission()
            synchronized(gate) { controller }?.let(::requestControllerShutdown)
            scope.launch(Dispatchers.Default) {
                startDispatchDone.await()
                synchronized(gate) { controllerSetupCompletion }?.await()
                val ownedController = synchronized(gate) { controller }
                if (ownedController != null) withContext(dispatcher) { requestControllerShutdown(ownedController) }
                val controllerCleanupConfirmed = ownedController == null || try {
                    ownedController.awaitCleanup()
                } catch (error: Throwable) {
                    log.e("Cleanup", "Module cleanup failed", error)
                    false
                }
                synchronized(gate) { pendingFinished = Report.Finished(controllerCleanupConfirmed && !shutdownRequestFailed) }
                scheduleReportDrain()
            }
        }

        /**
         * Keep one slot per report kind. The greatest heartbeat timestamp wins among pending statuses, with the
         * last report winning ties. On [dispatcher], process pending status before the first accepted failure,
         * then the cleanup outcome. A pending status can affect which failure message is shown.
         */
        private fun scheduleReportDrain() {
            synchronized(gate) {
                if (draining) return
                draining = true
            }
            scope.launch {
                while (true) {
                    val report = synchronized(gate) {
                        when {
                            pendingStatus != null -> pendingStatus.also { pendingStatus = null }
                            pendingFailure != null -> pendingFailure.also { pendingFailure = null }
                            pendingFinished != null -> pendingFinished.also { pendingFinished = null }
                            else -> {
                                draining = false; null
                            }
                        }
                    } ?: return@launch
                    try {
                        wakeTransitionWaiter()
                        when (report) {
                            is Report.Status -> handleStatusReport(this@LaunchRecord, report.status, report.heartbeatAtUptimeMillis)
                            is Report.Failed -> handleFailureReport(this@LaunchRecord, report.messageResource)
                            is Report.Finished -> handleFinishedReport(this@LaunchRecord, report.cleanupConfirmed)
                        }
                    } catch (error: Exception) {
                        log.e("Report", "Failed to apply module report", error)
                    } finally {
                        if (report is Report.Finished) {
                            synchronized(gate) { controller = null }
                            uiController.value = null
                            synchronized(gate) { draining = false }
                            startupSettled.complete(Unit)
                            cleanupSettled.complete(Unit)
                        }
                    }
                    if (report is Report.Finished) return@launch
                }
            }
        }

        fun admitStartup() {
            firstStatusDeadlineElapsedMillis = SystemClock.elapsedRealtime() + FIRST_STATUS_TIMEOUT.inWholeMilliseconds
            admittedUntilElapsedMillis = firstStatusDeadlineElapsedMillis
        }

        /**
         * Returns `true` if the first status is checked at or before the deadline. A pending status may still
         * count after a failure report. Extend admission only if it remains open. Hold [gate] across the check
         * and extension so workers cannot observe a temporary expiry.
         */
        fun checkFirstStatusDeadline(): Boolean = synchronized(gate) {
            if (SystemClock.elapsedRealtime() > firstStatusDeadlineElapsedMillis) return false
            if (!isClosing && !shutdownRequested && !failureReportAccepted) admittedUntilElapsedMillis = Long.MAX_VALUE
            true
        }

        private fun revokeAdmission() {
            // Record the deadline and revoke admission before clearing uiController. A collector can reenter shutdown.
            synchronized(gate) {
                recordCleanupWaitDeadline()
                admittedUntilElapsedMillis = Long.MIN_VALUE
            }
            uiController.value = null
        }

        fun acceptStatus(status: StreamingModule.Status, heartbeatAtUptimeMillis: Long): Boolean {
            if (isClosing || finishReportAccepted) return false
            val previousHeartbeat = when (val previous = state) {
                is LaunchState.Running -> previous.heartbeatAtUptimeMillis
                is LaunchState.Unresponsive -> previous.heartbeatAtUptimeMillis
                LaunchState.Starting -> null
                is LaunchState.Failed, LaunchState.Stopped -> return false
            }
            if (previousHeartbeat != null && heartbeatAtUptimeMillis < previousHeartbeat) return false

            val fresh = SystemClock.uptimeMillis() - heartbeatAtUptimeMillis <= HEARTBEAT_TIMEOUT.inWholeMilliseconds
            state = if (fresh) LaunchState.Running(status, heartbeatAtUptimeMillis)
            else LaunchState.Unresponsive(status, heartbeatAtUptimeMillis)
            if (!shutdownRequested) scheduleHeartbeatCheck()
            return true
        }

        fun fail(@StringRes messageResource: Int?): Boolean {
            if (state is LaunchState.Failed) return false
            state = LaunchState.Failed(messageResource)
            revokeAdmission()
            cancelHeartbeatCheck()
            return true
        }

        fun beginClosing() {
            isClosing = true
            revokeAdmission()
            cancelHeartbeatCheck()
            requestModuleShutdown()
        }

        fun markFinished(cleanupConfirmed: Boolean): Boolean {
            if (finishReportAccepted) return false
            val previous = state
            finishReportAccepted = true
            revokeAdmission()
            cancelHeartbeatCheck()
            state = previous as? LaunchState.Failed ?: LaunchState.Stopped
            if (!cleanupConfirmed) {
                log.w("Finished", "Cleanup failed or unconfirmed for instance=$instanceId")
            }
            return true
        }

        /** Returns true on transition to Unresponsive. A fresh heartbeat schedules another check. */
        fun markUnresponsiveIfStale(): Boolean {
            val running = state as? LaunchState.Running ?: return false
            if (isClosing || finishReportAccepted) return false
            if (SystemClock.uptimeMillis() - running.heartbeatAtUptimeMillis > HEARTBEAT_TIMEOUT.inWholeMilliseconds) {
                state = LaunchState.Unresponsive(running.status, running.heartbeatAtUptimeMillis)
                return true
            }
            scheduleHeartbeatCheck()
            return false
        }

        private fun cancelHeartbeatCheck() {
            heartbeatCheck?.cancel()
            heartbeatCheck = null
        }

        private fun scheduleHeartbeatCheck() {
            cancelHeartbeatCheck()
            val running = state as? LaunchState.Running ?: return
            if (isClosing || finishReportAccepted) return
            heartbeatCheck = scope.launch {
                val remainingMillis = running.heartbeatAtUptimeMillis + HEARTBEAT_TIMEOUT.inWholeMilliseconds - SystemClock.uptimeMillis()
                delay((remainingMillis + 1L).coerceAtLeast(1L).milliseconds)
                wakeTransitionWaiter()
                handleHeartbeatCheck(this@LaunchRecord)
            }
        }

        fun isAdmitted(): Boolean = synchronized(gate) {
            !shutdownRequested && !failureReportAccepted && SystemClock.elapsedRealtime() <= admittedUntilElapsedMillis
        }

        fun hasStatus(): Boolean = state is LaunchState.Running || state is LaunchState.Unresponsive

        fun canBeReplaced(): Boolean = hasStatus() || state is LaunchState.Failed

    }

    private sealed interface Report {
        class Status(val status: StreamingModule.Status, val heartbeatAtUptimeMillis: Long) : Report
        class Failed(val messageResource: Int?) : Report
        class Finished(val cleanupConfirmed: Boolean) : Report
    }

    private sealed interface LaunchState {
        data object Starting : LaunchState
        class Running(val status: StreamingModule.Status, val heartbeatAtUptimeMillis: Long) : LaunchState
        class Unresponsive(val lastStatus: StreamingModule.Status, val heartbeatAtUptimeMillis: Long) : LaunchState
        class Failed(@get:StringRes val messageResource: Int?) : LaunchState
        data object Stopped : LaunchState
    }

    internal companion object {
        const val ACTION_START_MODULE = "io.screenstream.streaming.START_MODULE"
        private const val EXTRA_MODULE_ID = "io.screenstream.streaming.MODULE_ID"
        private const val EXTRA_INSTANCE_UUID = "io.screenstream.streaming.INSTANCE_UUID"
        private val HEARTBEAT_TIMEOUT = 3.seconds
        private val FIRST_STATUS_TIMEOUT = 3.seconds
        private val CLEANUP_WAIT_TIMEOUT = 3.seconds
    }
}
