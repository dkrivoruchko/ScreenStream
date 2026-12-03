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
 * Default [StreamingModuleManager]. Commands and reports are checked against their original instance
 * independently of UI collection.
 *
 * See [StreamingModule.Controller.ManagerHandle.reportRunning] for the startup deadline. A heartbeat older
 * than three seconds marks control unresponsive; a fresh one restores it. Heartbeat age uses uptime,
 * excluding deep sleep. The shutdown deadline uses elapsed realtime, including deep sleep. Each instance
 * gets one shutdown deadline, set three seconds from the first accepted failure report or shutdown request.
 * Later transitions reuse it. Scheduling can delay observing a deadline.
 *
 * @param modules Registered modules in any order.
 * @param streamingSettings Saved module selection.
 * @param notifications Provider for the generic problem notification.
 * @param dispatcher Main-confined dispatcher for manager state, transitions, and reports.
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
        require(values.map { it.id }.distinct().size == size) { "Different Service components must use different foreground slots" }
    }
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val errorNotification = ModuleErrorNotificationCoordinator(notifications)

    private var selectedModuleId: StreamingModule.Id? = null
    private var currentInstance: LaunchRecord? = null
    private var transitionJob: Job? = null
    private var hasAcceptedExit: Boolean = false

    /** Advanced by each accepted Exit; a selection resuming after settings compares it. */
    private var exitGeneration: Long = 0L
    private val deadlineWake = Channel<Unit>(Channel.CONFLATED)
    private var lastSettingsWrite: Job? = null

    override val state: StateFlow<StreamingModuleManager.State>
        field = MutableStateFlow<StreamingModuleManager.State>(StreamingModuleManager.State.NoModule)

    @MainThread
    override suspend fun selectModule(moduleId: StreamingModule.Id?): Boolean {
        if (transitionJob != null) return false
        if (moduleId != null && moduleId !in moduleById) {
            log.w("Select", "Unknown streaming module ID=$moduleId")
            return false
        }
        if (hasAcceptedExit && moduleId != null) return false

        val savedChoiceResult = if (selectedModuleId == null) {
            val generation = exitGeneration
            val result = try {
                Result.success(streamingSettings.read().selectedModuleId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (cause: Exception) {
                Result.failure(cause)
            }

            currentCoroutineContext().ensureActive()
            if (transitionJob != null || generation != exitGeneration) return false
            result
        } else null

        val currentChoice = selectedModuleId
        val savedChoice = if (currentChoice == null) savedChoiceResult?.getOrThrow() else null
        val automaticTarget = currentChoice ?: savedChoice?.takeIf { it in moduleById } ?: modules.first().id
        val target = moduleId ?: automaticTarget
        if (currentInstance?.instanceId?.moduleId == target) return false

        selectedModuleId = target
        val firstChoice = currentChoice == null && savedChoice == null
        if (target != automaticTarget) {
            persistSettings { copy(selectedModuleId = target) }
        } else if (firstChoice) {
            persistSettings { if (selectedModuleId == null) copy(selectedModuleId = target) else this }
        }
        beginPreparation(target)
        return firstChoice && moduleId == null
    }

    @MainThread
    override fun restartModule(expectedInstanceId: StreamingModule.InstanceId) {
        if (transitionJob != null) return
        val instance = currentInstance ?: return
        if (instance.instanceId != expectedInstanceId || (!instance.hasLiveStatus() && instance.state !is LaunchState.Failed)) return
        beginPreparation(expectedInstanceId.moduleId)
    }

    @MainThread
    override fun exit(expectedInstanceId: StreamingModule.InstanceId?): Boolean {
        if (expectedInstanceId != null) {
            val instance = currentInstance ?: return false
            if (instance.instanceId != expectedInstanceId || !instance.isAdmitted()) return false
        }
        val accepted = !hasAcceptedExit
        if (accepted) beginExit()
        wakeTransitionWaiter()
        return accepted
    }

    /** Install the transition before publication to give synchronous callers the active transition. */
    private fun beginPreparation(target: StreamingModule.Id) {
        hasAcceptedExit = false
        val previous = currentInstance?.takeUnless { it.isFinishReported }
        lateinit var opening: Job
        opening = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (previous != null) {
                    awaitUntil(previous.cleanupSettled, checkNotNull(previous.shutdownDeadlineElapsedMillis))
                }
                if (transitionJob !== opening) return@launch
                val instance = launchInstance(target)
                val started = awaitUntil(instance.startupSettled, instance.firstStatusDeadlineElapsedMillis)
                if (transitionJob !== opening) return@launch
                if (!started) failInstance(instance, firstStatusDeadlineExpired = true)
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
        if (previous != null) {
            previous.beginClosing()
            previous.requestModuleShutdown()
        }
        try {
            publishState()
        } finally {
            opening.start()
        }
    }

    /**
     * Install Exit before cancelling an opening or requesting shutdown, so reentrant callers see it. Without a
     * remaining wait, publish Closed directly; instance cleanup continues independently.
     */
    private fun beginExit() {
        exitGeneration++
        val previousTransition = transitionJob
        val instance = currentInstance
        lateinit var exiting: Job
        exiting = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (instance != null && !instance.isFinishReported) {
                    awaitUntil(instance.cleanupSettled, checkNotNull(instance.shutdownDeadlineElapsedMillis))
                }
            } finally {
                finishExit(exiting)
            }
        }
        hasAcceptedExit = true
        transitionJob = exiting
        previousTransition?.cancel()
        instance?.beginClosing()
        instance?.requestModuleShutdown()
        val deadline = instance?.takeUnless { it.isFinishReported }?.shutdownDeadlineElapsedMillis
        if (deadline == null || deadline < SystemClock.elapsedRealtime()) {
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

    /** Recheck elapsed realtime after a wake notification or timeout while settlement is pending. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun awaitUntil(signal: CompletableDeferred<Unit>, deadlineElapsedMillis: Long): Boolean {
        while (true) {
            if (signal.isCompleted) return true
            val remaining = deadlineElapsedMillis - SystemClock.elapsedRealtime()
            if (remaining < 0L) return false
            select {
                signal.onAwait { }
                deadlineWake.onReceive { }
                onTimeout((remaining + 1L).milliseconds) { }
            }
        }
    }

    override fun requestStreamStart(instanceId: StreamingModule.InstanceId) {
        scope.launch(dispatcher) {
            wakeTransitionWaiter()
            val instance = currentInstance ?: return@launch
            if (transitionJob != null || !instance.isAdmitted() || instance.instanceId != instanceId || !instance.hasLiveStatus()) return@launch
            try {
                instance.controllerForCommands()?.requestStreamStart()
            } catch (error: Exception) {
                log.e("ExternalStart", "Failed to dispatch Start for instanceId=$instanceId", error)
            }
        }
    }

    @MainThread
    override fun requestStreamStop(attempt: StreamingModule.CaptureAttemptId, fromNotification: Boolean) {
        val instance = currentInstance ?: return
        if (transitionJob != null || !instance.isAdmitted() || instance.instanceId != attempt.instanceId || !instance.hasLiveStatus()) return
        try {
            instance.controllerForCommands()?.requestStreamStop(attempt, fromNotification)
        } catch (error: Exception) {
            log.e("ExternalStop", "Failed to dispatch Stop for attempt=$attempt", error)
        }
    }

    override fun requestRecovery(instanceId: StreamingModule.InstanceId, errorToken: Uuid) {
        scope.launch(dispatcher) {
            wakeTransitionWaiter()
            val instance = currentInstance ?: return@launch
            if (transitionJob != null || !instance.isAdmitted() || instance.instanceId != instanceId || !instance.hasLiveStatus()) return@launch
            try {
                instance.controllerForCommands()?.requestRecovery(errorToken)
            } catch (error: Exception) {
                log.e("Recovery", "Failed to dispatch recovery for instanceId=$instanceId", error)
            }
        }
    }

    /**
     * Reserve identity and deadline before ordinary Service dispatch; admitted delivery requests waiting foreground
     * before its factory.
     */
    private fun launchInstance(moduleId: StreamingModule.Id): LaunchRecord {
        val instance = LaunchRecord(StreamingModule.InstanceId(moduleId), moduleById.getValue(moduleId).serviceClass)
        currentInstance = instance
        instance.firstStatusDeadlineElapsedMillis = SystemClock.elapsedRealtime() + FIRST_STATUS_TIMEOUT.inWholeMilliseconds
        instance.admit(instance.firstStatusDeadlineElapsedMillis)
        try {
            val startDispatched = try {
                val startup = Intent(androidContext, instance.serviceClass).apply {
                    action = ACTION_START_MODULE
                    putExtra(EXTRA_MODULE, instance.instanceId.moduleId.value)
                    putExtra(EXTRA_UUID, instance.instanceId.uuid.toString())
                }
                androidContext.startService(startup) != null
            } catch (error: Throwable) {
                log.e("Startup", "Android module startup failed: module=${moduleId.value}, instanceId=${instance.instanceId.uuid}", error)
                false
            }
            if (!startDispatched) instance.reportFailure(null)
        } finally {
            instance.dispatchDone.complete(Unit)
        }
        return instance
    }

    private fun failInstance(
        instance: LaunchRecord,
        @StringRes messageResource: Int? = null,
        firstStatusDeadlineExpired: Boolean = false,
    ) {
        val wasOpening = firstStatusDeadlineExpired && instance.state == LaunchState.Starting && !instance.isClosing
        if (!instance.fail(messageResource)) return
        if (!instance.isFinishReported) instance.requestModuleShutdown()
        try {
            if (currentInstance === instance && !instance.isClosing) publishState()
        } finally {
            instance.startupSettled.complete(Unit)
        }
        if (wasOpening && !instance.failureQueued) {
            log.w(
                "Startup",
                "First status deadline expired: module=${instance.instanceId.moduleId.value}, setupEntered=${instance.startupReceived}",
            )
        }
    }

    /** Wake the one transition waiter; report handlers independently validate first-status deadlines. */
    private fun wakeTransitionWaiter() {
        deadlineWake.trySend(Unit)
    }

    private fun handleRunningReport(instance: LaunchRecord, status: StreamingModule.Status, heartbeatAtUptimeMillis: Long) {
        if (currentInstance !== instance) return
        if (instance.state == LaunchState.Starting &&
            SystemClock.elapsedRealtime() > instance.firstStatusDeadlineElapsedMillis
        ) {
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
        if (currentInstance !== instance || instance.isClosing || instance.isFinishReported) return
        failInstance(instance, if (instance.hasLiveStatus()) messageResource else null)
    }

    private fun handleFinishedReport(instance: LaunchRecord, cleanupCompleted: Boolean) {
        if (!instance.markFinished(cleanupCompleted)) return
        if (currentInstance === instance) publishState()
    }

    private fun handleHeartbeatTimeout(instance: LaunchRecord) {
        if (currentInstance === instance && instance.checkHeartbeat()) publishState()
    }

    private fun publishState() {
        state.value = when {
            hasAcceptedExit -> if (transitionJob != null) StreamingModuleManager.State.Closing else StreamingModuleManager.State.Closed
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

    @Composable
    override fun InstanceContent(
        instanceId: StreamingModule.InstanceId,
        fallback: @Composable () -> Unit,
        layout: @Composable (StreamingModule.Ui) -> Unit,
    ) {
        // The collected controller and its composition belong to this launch.
        key(instanceId) {
            val owner = currentInstance?.takeIf { it.instanceId == instanceId }
            val installed = owner?.controllerState?.collectAsStateWithLifecycle()?.value
            if (installed != null && owner.isAdmitted()) installed.Content(layout) else fallback()
        }
    }

    /**
     * Invokes the supplied startup block for the first admitted delivery of the current instance to
     * its exact Service component. The Service requests waiting foreground before invoking its Controller
     * factory. See [io.screenstream.core.module.StreamingModuleService] for the promotion contract.
     * Delivery to another Service component fails the instance. A Service still hosting a controller
     * keeps it, and the new instance fails.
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
        val module = intent.getStringExtra(EXTRA_MODULE) ?: return
        val uuid = intent.getStringExtra(EXTRA_UUID) ?: return
        val instanceId = runCatching { StreamingModule.InstanceId(StreamingModule.Id(module), Uuid.parse(uuid)) }.getOrNull() ?: return
        val instance = currentInstance?.takeIf { it.instanceId == instanceId } ?: return
        if (!instance.isAdmitted() || instance.startupReceived) return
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

    /** Logical launch facts only; its controller owns every Service and resource obligation. */
    private inner class LaunchRecord(val instanceId: StreamingModule.InstanceId, val serviceClass: Class<out Service>) {
        private val gate = Any()
        val dispatchDone = CompletableDeferred<Unit>()
        val startupSettled = CompletableDeferred<Unit>()
        val cleanupSettled = CompletableDeferred<Unit>()
        var firstStatusDeadlineElapsedMillis = Long.MAX_VALUE
        private var controllerSetupCompletion = CompletableDeferred(Unit)
        val controllerState = MutableStateFlow<StreamingModule.Controller?>(null)
        private var controller: StreamingModule.Controller? = null
        var startupReceived = false
            private set
        private var cleanupFailed = false
        private var pendingRunning: Report.Running? = null
        private var pendingFailure: Report.Failed? = null
        private var pendingFinished: Report.Finished? = null
        private var draining = false

        @Volatile
        var failureQueued = false
            private set

        @Volatile
        private var shutdownRequested = false

        @Volatile
        private var admittedUntilElapsedMillis = Long.MIN_VALUE
        var state: LaunchState = LaunchState.Starting
            private set

        @Volatile
        var shutdownDeadlineElapsedMillis: Long? = null
            private set

        private var heartbeatCheck: Job? = null
        var isFinishReported = false
            private set
        var isClosing = false
            private set

        private val managerHandle = object : StreamingModule.Controller.ManagerHandle {
            override val instanceId: StreamingModule.InstanceId = this@LaunchRecord.instanceId
            override val foregroundSlot: StreamingModuleNotifications.ForegroundSlot = foregroundSlotByService.getValue(serviceClass)
            override fun isCurrent(): Boolean = isAdmitted()

            override fun reportRunning(status: StreamingModule.Status, heartbeatAtUptimeMillis: Long) {
                synchronized(gate) {
                    if (!isAdmitted()) return
                    val pendingHeartbeat = pendingRunning?.heartbeatAtUptimeMillis
                    if (pendingHeartbeat == null || heartbeatAtUptimeMillis >= pendingHeartbeat) {
                        pendingRunning = Report.Running(status, heartbeatAtUptimeMillis)
                    }
                }
                scheduleReports()
            }

            override fun reportFailed(messageResource: Int?) = reportFailure(messageResource)
        }

        /** Adopt before accessing identity or starting; even a rejected late result is cleaned up. */
        fun installController(factory: (StreamingModule.Controller.ManagerHandle) -> StreamingModule.Controller) {
            val setup = synchronized(gate) {
                if (!isAdmitted() || startupReceived) return
                startupReceived = true
                CompletableDeferred<Unit>().also { controllerSetupCompletion = it }
            }
            try {
                val created = factory(managerHandle)
                synchronized(gate) { controller = created }
                check(created.instanceId == instanceId) { "Controller identity does not match its launch" }
                if (!isAdmitted()) {
                    requestControllerShutdown(created); return
                }
                controllerState.value = created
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

        fun controllerForCommands(): StreamingModule.Controller? = synchronized(gate) { controller?.takeIf { isAdmitted() } }

        fun reportFailure(messageResource: Int?) {
            synchronized(gate) {
                if (shutdownRequested || failureQueued) return
                recordShutdownDeadline()
                failureQueued = true
                pendingFailure = Report.Failed(messageResource)
            }
            scheduleReports()
            requestModuleShutdown()
        }

        private fun requestControllerShutdown(current: StreamingModule.Controller) {
            try {
                current.requestModuleShutdown()
            } catch (error: Throwable) {
                synchronized(gate) { cleanupFailed = true }
                log.e("Shutdown", "Module shutdown failed", error)
            }
        }

        /** Call under [gate] so concurrent requests keep the first deadline. */
        private fun recordShutdownDeadline() {
            if (shutdownDeadlineElapsedMillis == null) {
                shutdownDeadlineElapsedMillis = SystemClock.elapsedRealtime() + SHUTDOWN_TIMEOUT.inWholeMilliseconds
            }
        }

        /**
         * Closes admission once and requests controller shutdown. The cleanup wait has no deadline and
         * outlives transition waits.
         */
        fun requestModuleShutdown() {
            synchronized(gate) {
                if (shutdownRequested) return
                recordShutdownDeadline()
                shutdownRequested = true
            }
            revokeAdmission()
            synchronized(gate) { controller }?.let(::requestControllerShutdown)
            scope.launch(Dispatchers.Default) {
                dispatchDone.await()
                synchronized(gate) { controllerSetupCompletion }.await()
                val ownedController = synchronized(gate) { controller }
                if (ownedController != null) withContext(dispatcher) { requestControllerShutdown(ownedController) }
                val succeeded = ownedController == null || try {
                    ownedController.awaitCleanup()
                } catch (error: Throwable) {
                    log.e("Cleanup", "Module cleanup failed", error)
                    false
                }
                synchronized(gate) { pendingFinished = Report.Finished(succeeded && !cleanupFailed) }
                scheduleReports()
            }
        }

        /**
         * One slot per report kind, applied in order on [dispatcher]: the Running report with the greatest
         * uptime timestamp, the first failure, then the cleanup outcome.
         */
        private fun scheduleReports() {
            val start = synchronized(gate) {
                if (draining) false else {
                    draining = true; true
                }
            }
            if (!start) return
            scope.launch {
                while (true) {
                    val report = synchronized(gate) {
                        when {
                            pendingRunning != null -> pendingRunning.also { pendingRunning = null }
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
                            is Report.Running -> handleRunningReport(this@LaunchRecord, report.status, report.heartbeatAtUptimeMillis)
                            is Report.Failed -> handleFailureReport(this@LaunchRecord, report.messageResource)
                            is Report.Finished -> handleFinishedReport(this@LaunchRecord, report.cleanupCompleted)
                        }
                    } catch (error: Exception) {
                        log.e("Report", "Failed to apply module report", error)
                    } finally {
                        if (report is Report.Finished) {
                            synchronized(gate) { controller = null }
                            controllerState.value = null
                            synchronized(gate) {
                                pendingRunning = null
                                pendingFailure = null
                                pendingFinished = null
                                draining = false
                            }
                            startupSettled.complete(Unit)
                            cleanupSettled.complete(Unit)
                        }
                    }
                    if (report is Report.Finished) return@launch
                }
            }
        }

        fun admit(deadlineElapsedMillis: Long = Long.MAX_VALUE) {
            admittedUntilElapsedMillis = deadlineElapsedMillis
        }

        private fun revokeAdmission() {
            admittedUntilElapsedMillis = Long.MIN_VALUE
            controllerState.value = null
        }

        fun acceptStatus(status: StreamingModule.Status, heartbeatAtUptimeMillis: Long): Boolean {
            if (isClosing || isFinishReported || state is LaunchState.Failed || state == LaunchState.Stopped) return false
            val previousHeartbeat = when (val previous = state) {
                is LaunchState.Running -> previous.heartbeatAtUptimeMillis
                is LaunchState.Unresponsive -> previous.heartbeatAtUptimeMillis
                else -> null
            }
            if (previousHeartbeat != null && heartbeatAtUptimeMillis < previousHeartbeat) return false

            if (!shutdownRequested) admit()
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
            heartbeatCheck?.cancel()
            heartbeatCheck = null
            return true
        }

        fun beginClosing() {
            isClosing = true
            revokeAdmission()
            heartbeatCheck?.cancel()
            heartbeatCheck = null
        }

        fun markFinished(cleanupCompleted: Boolean): Boolean {
            if (isFinishReported) return false
            val previous = state
            isFinishReported = true
            revokeAdmission()
            heartbeatCheck?.cancel()
            heartbeatCheck = null
            state = when {
                previous is LaunchState.Failed -> previous
                isClosing || shutdownDeadlineElapsedMillis != null -> LaunchState.Stopped
                else -> LaunchState.Failed()
            }
            if (!cleanupCompleted) {
                log.w("Finished", "Cleanup failed or unconfirmed for instance=$instanceId")
            }
            return true
        }

        fun checkHeartbeat(): Boolean {
            val running = state as? LaunchState.Running ?: return false
            if (isClosing || isFinishReported) return false
            if (SystemClock.uptimeMillis() - running.heartbeatAtUptimeMillis > HEARTBEAT_TIMEOUT.inWholeMilliseconds) {
                state = LaunchState.Unresponsive(running.status, running.heartbeatAtUptimeMillis)
                return true
            }
            scheduleHeartbeatCheck()
            return false
        }

        private fun scheduleHeartbeatCheck() {
            heartbeatCheck?.cancel()
            heartbeatCheck = null
            val running = state as? LaunchState.Running ?: return
            if (isClosing || isFinishReported) return
            heartbeatCheck = scope.launch {
                val remainingMillis = running.heartbeatAtUptimeMillis + HEARTBEAT_TIMEOUT.inWholeMilliseconds - SystemClock.uptimeMillis()
                delay((remainingMillis + 1L).coerceAtLeast(1L).milliseconds)
                wakeTransitionWaiter()
                handleHeartbeatTimeout(this@LaunchRecord)
            }
        }

        fun isAdmitted(): Boolean = !shutdownRequested && !failureQueued && SystemClock.elapsedRealtime() <= admittedUntilElapsedMillis

        fun hasLiveStatus(): Boolean = state is LaunchState.Running || state is LaunchState.Unresponsive

    }

    private sealed interface Report {
        class Running(val status: StreamingModule.Status, val heartbeatAtUptimeMillis: Long) : Report
        class Failed(val messageResource: Int?) : Report
        class Finished(val cleanupCompleted: Boolean) : Report
    }

    private sealed interface LaunchState {
        data object Starting : LaunchState
        class Running(val status: StreamingModule.Status, val heartbeatAtUptimeMillis: Long) : LaunchState
        class Unresponsive(val lastStatus: StreamingModule.Status, val heartbeatAtUptimeMillis: Long) : LaunchState
        class Failed(@get:StringRes val messageResource: Int? = null) : LaunchState
        data object Stopped : LaunchState
    }

    internal companion object {
        const val ACTION_START_MODULE = "io.screenstream.streaming.START_MODULE"
        private const val EXTRA_MODULE = "io.screenstream.streaming.MODULE_ID"
        private const val EXTRA_UUID = "io.screenstream.streaming.INSTANCE_UUID"
        private val HEARTBEAT_TIMEOUT = 3.seconds
        private val FIRST_STATUS_TIMEOUT = 3.seconds
        private val SHUTDOWN_TIMEOUT = 3.seconds
    }
}
