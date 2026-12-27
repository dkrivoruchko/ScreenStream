package io.screenstream.core

import androidx.annotation.AnyThread
import androidx.annotation.MainThread
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import io.screenstream.core.module.StreamingModule
import kotlinx.coroutines.flow.StateFlow
import kotlin.uuid.Uuid

/**
 * Manages module selection, instance lifecycles and commands for the process.
 *
 * At most one instance can accept new work. Replacement and Exit close admission and wait until the manager
 * observes the cleanup result or the deadline. Each instance has one cleanup wait deadline, three seconds of
 * elapsed realtime after its first accepted failure or shutdown request. Scheduling can delay observing the
 * deadline. Expiry does not confirm resource release. Cleanup may continue alongside a replacement even after
 * the wait ends.
 *
 * The manager ignores stale, unknown or ill-timed requests. Exit applies to the whole app at delivery, even
 * after a module change or with no open module. Observe [state] for outcomes. [State.Running] describes
 * progress in the control loop. Each module determines capture and network readiness.
 */
public interface StreamingModuleManager {
    /**
     * An unmodifiable snapshot of the registered definitions, ordered by descending [StreamingModule.priority]
     * for the manager's lifetime. Construction fails unless the list is nonempty, priorities are unique,
     * module IDs are nonblank and unique, and every [StreamingModule.foregroundSlot] is valid.
     */
    public val modules: List<StreamingModule>

    /**
     * The same process-wide [StateFlow] on every access, independent of any Activity. Slow collectors can
     * skip intermediate states. For example, [exit] can publish [State.Closed] directly and [enterApp] can
     * replace it with [State.NoModule] before a collector runs.
     */
    public val state: StateFlow<State>

    /**
     * Composes [layout] with the installed controller's UI if [instanceId] identifies the current instance
     * and it still admits work when this function runs. Otherwise composes [fallback].
     *
     * Use the supplied UI only within that instance's layout composition. Controller changes are collected
     * while the local lifecycle is at least `STARTED`. Visible content does not guarantee command admission.
     */
    @Composable
    public fun InstanceContent(
        instanceId: StreamingModule.InstanceId,
        fallback: @Composable () -> Unit,
        layout: @Composable (StreamingModule.Ui) -> Unit,
    )

    /**
     * Moves [State.Closed] to [State.NoModule] without starting a Service. Other states are unchanged.
     * Call only for a fresh app entry, never for Activity recreation or resume. The entry applies to
     * the whole process and allows [openInitialModule] and [exit] again.
     */
    @MainThread
    public fun enterApp()

    /**
     * Requests the initial module only in [State.NoModule]. Observe [state] for the startup outcome. Exit can
     * supersede a claimed opening even before this call returns.
     *
     * Returns `true` only when this call claims the opening and its settings snapshot contains no module ID,
     * including after restoring defaults. Returns `false` for an in-memory choice, any stored ID (even an
     * unregistered one), or an ignored request.
     *
     * The manager reuses its in-memory choice. Otherwise each caller reads settings independently. A missing
     * or unregistered ID selects the first entry in [modules]. Only a missing ID triggers a best-effort
     * asynchronous save, conditional on the ID still being absent at write time.
     *
     * Another opening or an accepted Exit during the read supersedes this call, even if [enterApp] has since
     * restored [State.NoModule]. A read failure propagates only while the result is still needed and never
     * publishes [State.Failed]. Cancellation observed before claiming the opening propagates and abandons
     * this request. Once claimed, the opening proceeds independently of the caller.
     *
     * The manager starts the module's Service with ordinary `Context.startService`. On an admitted start, the
     * Service requests foreground status for the waiting phase before creating the controller. Android can
     * reject either step, for example if the app leaves the foreground during preparation.
     *
     * If `startService` returns null or throws, startup fails without waiting for a status. Startup also
     * fails if the same Service component still hosts the previous controller at delivery or the manager
     * misses the [first status deadline][StreamingModule.Controller.ManagerHandle.reportStatus].
     * If no status has been applied when Main processes the failure, [State.Failed.messageResource] is null.
     * Call [restartModule] from foreground UI to retry.
     */
    @MainThread
    public suspend fun openInitialModule(): Boolean

    /**
     * Switches to a different registered [moduleId] from [State.Running], [State.Unresponsive], or
     * [State.Failed] when no transition is active. Other requests are ignored. Use [restartModule]
     * to replace the current instance, including after failure. Opening follows [openInitialModule]'s
     * Service startup rules. Saving the choice is asynchronous and best effort.
     */
    @MainThread
    public fun selectModule(moduleId: StreamingModule.Id)

    /**
     * Replaces [expectedInstanceId] with a new instance of the same module. Applies only when no
     * transition is active and it is the current instance in [State.Running], [State.Unresponsive], or
     * [State.Failed]. Other requests are ignored. The new opening follows [openInitialModule]'s startup
     * rules. Retry a failed restart with the new instance's identity.
     */
    @MainThread
    public fun restartModule(expectedInstanceId: StreamingModule.InstanceId)

    /**
     * Requests app-wide shutdown at delivery, even if no module is open. Returns `true` only for the call
     * that accepts Exit. Further calls return `false` until [enterApp] reopens [State.Closed].
     *
     * The manager closes admission, cancels any pending opening, supersedes [openInitialModule] calls waiting
     * for settings and requests shutdown of any current instance. The process owns shutdown. This call
     * returns without waiting for cleanup. The host owns any UI or task changes after acceptance.
     *
     * The manager publishes [State.Closed] before returning if there is no current instance, it has received
     * the cleanup result, or the cleanup wait deadline has been reached. Otherwise it publishes
     * [State.Closing] and then [State.Closed] when it observes the cleanup result or deadline. Later requests
     * never extend the deadline. Cleanup can continue after the wait.
     */
    @MainThread
    public fun exit(): Boolean

    /**
     * Synchronously forwards Stop for [attempt] only when its instance is current and admitted in
     * [State.Running] or [State.Unresponsive] with no active transition.
     * The notification offering Stop can precede the corresponding status report, so the controller validates
     * [attempt]. Set [fromNotification] for the notification action. The call returns without waiting for
     * Stop processing or resource release.
     *
     * The manager catches an [Exception] thrown by the controller. The exception itself does not
     * change manager state or disable later routing.
     */
    @MainThread
    public fun requestStreamStop(attempt: StreamingModule.CaptureAttemptId, fromNotification: Boolean = false)

    /**
     * Requests in-place recovery from any thread. The manager dispatches the request asynchronously on Main.
     * At dispatch, the manager forwards the request only if [instanceId] identifies the current admitted
     * instance in [State.Running] or [State.Unresponsive] and no transition is active. Controllers that
     * support recovery validate [errorToken] against the current error episode.
     *
     * The manager catches an [Exception] thrown by the controller. The exception itself does not
     * change manager state or disable later routing.
     */
    @AnyThread
    public fun requestRecovery(instanceId: StreamingModule.InstanceId, errorToken: Uuid)

    /** One complete, observable process state. */
    @Immutable
    public sealed interface State {
        /**
         * The instance ID in [Running], [Unresponsive], or [Failed], or null in all other states. The manager
         * checks admission separately.
         */
        public val instanceId: StreamingModule.InstanceId?
            get() = null

        /**
         * Whether this snapshot represents an accepted [StreamingModuleManager.exit], during or after its
         * bounded wait.
         */
        public val isClosingOrClosed: Boolean
            get() = this == Closing || this == Closed

        /**
         * No opening has been claimed. This is the initial state and the state after
         * [StreamingModuleManager.enterApp] reopens [Closed]. A call to
         * [StreamingModuleManager.openInitialModule] may already be waiting for settings.
         */
        @Immutable
        public data object NoModule : State

        /**
         * An initial opening, module switch, or restart is in progress. The manager may be waiting for
         * the previous instance's cleanup or its deadline, or for the new instance's first status.
         * The opening ends in [Running], [Unresponsive], or [Failed] unless Exit supersedes it.
         * A terminal failure applied before the opening ends can lead directly to [Failed] even if
         * the manager already applied the first status.
         */
        @Immutable
        public data object Opening : State

        /**
         * Exit has closed admission and is in the bounded cleanup wait described by
         * [StreamingModuleManager.exit].
         * Selection, restart, and commands are ignored.
         */
        @Immutable
        public data object Closing : State

        /**
         * Exit has ended its bounded wait. No instance is current, though earlier cleanup may continue. This
         * state lasts until [StreamingModuleManager.enterApp] admits a new entry.
         */
        @Immutable
        public data object Closed : State

        /**
         * [status] holds the latest applied status, whose heartbeat the manager found fresh at its last
         * health check.
         */
        @Immutable
        public data class Running(
            override val instanceId: StreamingModule.InstanceId,
            public val status: StreamingModule.Status,
        ) : State

        /** The heartbeat was stale at the last health check. [lastStatus] holds the latest applied status. */
        @Immutable
        public data class Unresponsive(
            override val instanceId: StreamingModule.InstanceId,
            public val lastStatus: StreamingModule.Status,
        ) : State

        /**
         * A terminal failure has closed admission. This state persists through cleanup until a module switch,
         * restart or Exit. A null [messageResource] selects generic notification text. On screen,
         * [StreamingModule.Description.unavailableMessageRes] takes precedence.
         */
        @Immutable
        public data class Failed(
            override val instanceId: StreamingModule.InstanceId,
            @get:StringRes public val messageResource: Int? = null,
        ) : State
    }
}
