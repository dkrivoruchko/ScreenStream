package io.screenstream.core.module

import androidx.annotation.AnyThread
import androidx.annotation.ArrayRes
import androidx.annotation.DrawableRes
import androidx.annotation.MainThread
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

/**
 * Reusable descriptor of a registered streaming mode. All descriptor properties, including the
 * foreground slot ID, must remain constant after registration.
 *
 * [id] identifies the mode across openings. Each instance receives a distinct [InstanceId], and each accepted
 * capture Start receives a [CaptureAttemptId]. The manager starts [serviceClass]. The Service creates the
 * [Controller], which reports through a [Controller.ManagerHandle] bound to that instance.
 */
public interface StreamingModule {
    /** Stable identity shared by every launch of a streaming module. */
    @Immutable
    @Serializable
    public data class Id(public val value: String)

    /** A nonblank ID unique among registered modules. */
    public val id: Id

    /** Unique among registered modules. Higher values appear first. */
    public val priority: Int

    /** Localized resources owned by this module for mode selection, details and status. */
    public val description: Description

    /**
     * Immutable resource IDs for a streaming mode's selection, details and status UI.
     *
     * @property iconRes Monochrome icon identifying the streaming mode.
     * @property titleRes Localized streaming mode title.
     * @property summaryRes Short explanation shown in the chooser.
     * @property introRes Introduction for the mode details.
     * @property conditionsRes Concise requirements and limitations shown in the chooser.
     * @property benefitsRes List of benefits for the mode details.
     * @property thingsToKnowRes List of requirements and limitations for the mode details.
     * @property unresponsiveMessageRes Optional text for the app’s unresponsive mode warning.
     * @property unavailableMessageRes Optional text for the app’s terminal failure warning. It takes
     *     precedence over the failure message resource on screen only.
     */
    @Immutable
    public data class Description(
        @get:DrawableRes @param:DrawableRes public val iconRes: Int,
        @get:StringRes @param:StringRes public val titleRes: Int,
        @get:StringRes @param:StringRes public val summaryRes: Int,
        @get:StringRes @param:StringRes public val introRes: Int,
        @get:StringRes @param:StringRes public val conditionsRes: Int,
        @get:ArrayRes @param:ArrayRes public val benefitsRes: Int,
        @get:ArrayRes @param:ArrayRes public val thingsToKnowRes: Int,
        @get:StringRes @param:StringRes public val unresponsiveMessageRes: Int? = null,
        @get:StringRes @param:StringRes public val unavailableMessageRes: Int? = null,
    )

    /** Concrete [StreamingModuleService] subclass the manager starts to open this module. */
    public val serviceClass: Class<out StreamingModuleService>

    /**
     * Stable foreground notification slot reserved for [serviceClass]. Its ID must be positive and
     * distinct from [StreamingModuleNotifications.NOTIFICATION_ID_MODULE_ERROR]. Modules that share a Service
     * component must use the same slot ID. Different components must use different IDs.
     */
    public val foregroundSlot: StreamingModuleNotifications.ForegroundSlot

    /**
     * Identity of one module instance, allocated before its [Controller] exists. Each launch or restart gets a
     * new UUID. Equality uses both [moduleId] and [uuid].
     *
     * @property moduleId Stable [StreamingModule.id] of the selected module.
     * @property uuid Unique identity of this launch within the process.
     */
    @Immutable
    public data class InstanceId(public val moduleId: Id, public val uuid: Uuid = Uuid.random())

    /**
     * Identifies one accepted capture Start within an [InstanceId]. Use a fresh UUID for each accepted Start.
     * Equality includes both [instanceId] and [uuid].
     *
     * @property instanceId Module instance that owns this attempt.
     * @property uuid Unique identity of this attempt within the instance.
     */
    @Immutable
    public data class CaptureAttemptId(public val instanceId: InstanceId, public val uuid: Uuid = Uuid.random())

    /**
     * Capture summary reported with each heartbeat, including while capture is idle.
     *
     * @property isStreaming Whether capture is streaming. Streaming requires a non-null [captureAttempt].
     * @property hasConsumer Whether a consumer is present, independently of capture.
     * @property captureAttempt Accepted attempt owned by this instance, or null when none. Keep the attempt
     *     until its cleanup settles, even when [isStreaming] is false.
     * @property error Current operation error that leaves the instance usable, or null when none. The manager
     *     uses the presence of an error in a published running status for generic problem notifications.
     */
    @Immutable
    public data class Status(
        public val isStreaming: Boolean,
        public val hasConsumer: Boolean,
        public val captureAttempt: CaptureAttemptId?,
        public val error: Error?,
    ) {
        /**
         * An operation error. Both presentations count as an error for problem notifications. Keep technical
         * diagnostics in logs. The module owns the error episode and any recovery token.
         */
        @Immutable
        public sealed interface Error {
            /** The error persists while its card is hidden, for example during a capture retry. */
            public data object Hidden : Error

            /** Show the error card with optional localized detail and an optional mode restart. */
            @Immutable
            public data class Visible(
                @get:StringRes @param:StringRes public val messageRes: Int?,
                public val offersRestart: Boolean,
            ) : Error
        }
    }

    /** Sections and capture button that the app places within the streaming screen. */
    public interface Ui {
        /** Current sections in display order. The module owns their content and state. */
        public val sections: List<Section>

        /**
         * Renders the capture button with the placement supplied by the app. When [allowStart] is false,
         * disable Start and prevent it from being dispatched. Preserve Stop and busy feedback.
         */
        @Composable
        public fun CaptureActionButton(allowStart: Boolean, modifier: Modifier = Modifier)

        /**
         * Presents section-owned content using the app's current modal placement.
         *
         * The caller controls visibility and owns the content, its actions and dismissal handling.
         * Content receives bounded height and handles its own padding and scrolling. `onDismissRequest`
         * signals a user request to dismiss. Removing the content does not invoke it.
         */
        public interface ModalHost {
            /**
             * Shows [content] below the app's heading for [title]. The app chooses a dialog or sheet. In the
             * caller, keep any state that must survive a switch between the two, such as drafts or scroll
             * position.
             */
            @Composable
            public fun Modal(title: String, onDismissRequest: () -> Unit, content: @Composable () -> Unit)

            /** Always shows [content] as a dialog. [content] draws its own surface, such as a QR preview. */
            @Composable
            public fun ContentDialog(onDismissRequest: () -> Unit, content: @Composable () -> Unit)

            public companion object {
                private val LocalModalHost = compositionLocalOf<ModalHost> { error("ModalHost is not provided") }

                /** The host for the current pane. Reading outside [Provide] throws [IllegalStateException]. */
                public val current: ModalHost
                    @Composable get() = LocalModalHost.current

                /** Binds [host] to the module content rendered in this pane. */
                @Composable
                public fun Provide(host: ModalHost, content: @Composable () -> Unit) {
                    CompositionLocalProvider(LocalModalHost provides host, content = content)
                }
            }
        }

        /**
         * One section of a streaming module's UI.
         *
         * @property id Unique within the module instance and stable for the same section across UI
         *     updates and pane changes.
         * @property role Placement hint for the app.
         * @property content Module content composed at one placement with access to [ModalHost.current].
         */
        @Stable
        public data class Section(
            public val id: String,
            public val role: Role,
            public val content: @Composable () -> Unit,
        ) {
            @Immutable
            public enum class Role { Overview, SettingsSearch, Settings, }
        }
    }

    /**
     * Controls one module instance and owns its work, UI, resources, and cleanup.
     *
     * The Service creates an inert controller. The manager installs it before calling [startModule] and can
     * request shutdown before startup. Preserve reference equality by leaving `equals` unchanged. This
     * controller remains responsible for cleanup after Service destruction or instance replacement.
     *
     * Stop and recovery requests may arrive on any thread. Return promptly and recheck
     * admission and the request's target when processing it.
     */
    public interface Controller {
        /** Immutable launch identity, equal to [ManagerHandle.instanceId]. */
        public val instanceId: InstanceId

        /**
         * Begins ordinary control work after installation and returns promptly. Recheck
         * [ManagerHandle.isAdmitted] before acquiring resources because shutdown may win this race.
         */
        @MainThread
        public fun startModule()

        /**
         * Request Stop only for [attempt]. Ignore other attempts. Return without waiting for processing or
         * resource release. [fromNotification] identifies the notification action. A normal Stop keeps the
         * instance open. If required media cleanup fails, call [ManagerHandle.reportTerminalFailure] and
         * continue shutdown.
         */
        @AnyThread
        public fun requestStreamStop(attempt: CaptureAttemptId, fromNotification: Boolean = false)

        /**
         * Requests in-place recovery from the current operation error. If recovery is supported, validate
         * [errorToken] against the current error episode. The default implementation ignores the request.
         */
        @AnyThread
        public fun requestRecovery(errorToken: Uuid) {
        }

        /**
         * Stop accepting work, call [StreamingModuleService.closeForegroundAdmission], start cleanup and
         * return promptly. Both the manager and Service may request shutdown repeatedly, even before
         * [startModule]. Make shutdown idempotent and independent of the control loop, which may be stalled.
         */
        @AnyThread
        public fun requestModuleShutdown()

        /**
         * Call only after [requestModuleShutdown] to wait for cleanup. After capture cleanup, stop the original
         * Service with [StreamingModuleService.stopAndAwaitDestruction]. Cancelling a waiter cancels only
         * that wait. The manager's deadline bounds its transition wait. The controller remains responsible
         * for cleanup after expiry.
         *
         * Return `true` only when every step is confirmed. Physical release follows each resource owner's
         * guarantees.
         */
        public suspend fun awaitCleanup(): Boolean

        /** Invokes [layout] with this instance's UI in the module-owned composition. */
        @Composable
        public fun Content(layout: @Composable (Ui) -> Unit)

        /**
         * Optional work during the original Service's `onDestroy`, including an expected stop. Return
         * promptly. Even if this callback throws, the Service then reports failure and requests shutdown. The
         * manager ignores the failure once shutdown has begun. The controller still owns cleanup.
         */
        @MainThread
        public fun onServiceDestroyed() {
        }

        /**
         * Connects one instance's Service and controller to the manager.
         *
         * The manager creates this handle before Service delivery or controller construction. It stays bound
         * to the instance through cleanup. Use it to obtain the instance ID and foreground slot, check
         * admission and send reports. Each check describes only the current instant. The manager sends
         * commands directly to the controller.
         */
        public interface ManagerHandle {
            /** Identity the created controller must expose for its whole lifetime. */
            public val instanceId: InstanceId

            /** Validated foreground slot of this instance's Service component. */
            public val foregroundSlot: StreamingModuleNotifications.ForegroundSlot

            /**
             * Whether the instance can accept work now. Recheck before acquiring resources. During startup
             * the [first status deadline][reportStatus] is inclusive. Once this returns `false`, admission
             * never reopens for this instance.
             */
            @AnyThread
            public fun isAdmitted(): Boolean

            /**
             * Report [status] after the control loop completes work, including while capture is idle. Use
             * nondecreasing `SystemClock.uptimeMillis()` readings for [heartbeatAtUptimeMillis]. Aim for one
             * heartbeat per second while the loop makes progress. A heartbeat older than three seconds of
             * uptime is stale. A fresh heartbeat can restore responsiveness.
             *
             * Startup requires the manager to apply a first status. To count, the first status must pass the
             * manager's check on Main no later than three seconds after the `SystemClock.elapsedRealtime()`
             * reading taken before Service dispatch. Queueing a report in time is insufficient if the check
             * runs late. Even a timely first status can carry a stale heartbeat.
             *
             * Before combining pending reports, the manager drops any report that indicates streaming without
             * a capture attempt or includes an attempt from another instance. Dropped reports do not count as
             * heartbeats. The greatest pending heartbeat timestamp wins. On a tie, the last report wins. The
             * manager ignores timestamps older than the last applied heartbeat.
             *
             * Once admission closes, the manager ignores new status reports. A pending status can still be
             * applied before a terminal failure and affect its message. It cannot reopen admission. Pending
             * reports after Exit or replacement do not change published state.
             */
            @AnyThread
            public fun reportStatus(status: Status, heartbeatAtUptimeMillis: Long)

            /**
             * Reports a terminal failure. An accepted failure closes admission and requests controller
             * shutdown. The manager ignores failures once shutdown has begun. This call can synchronously
             * reenter [Controller.requestModuleShutdown] on the reporting thread. Release any locks needed by
             * shutdown before calling.
             *
             * The manager keeps [messageResource] only if it has applied a status by the time it processes
             * the failure.
             */
            @AnyThread
            public fun reportTerminalFailure(@StringRes messageResource: Int? = null)
        }
    }
}
