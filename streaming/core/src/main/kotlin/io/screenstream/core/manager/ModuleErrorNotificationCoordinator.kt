package io.screenstream.core.manager

import androidx.annotation.MainThread
import androidx.annotation.StringRes
import io.screenstream.core.StreamingModuleManager
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModuleNotifications
import io.screenstream.shared.logging.Logger
import kotlinx.coroutines.flow.StateFlow
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.koin.core.parameter.parametersOf

/**
 * Coordinates the current instance's problem notification through [notifications]. An operation error and a
 * stale heartbeat share a warning target for the same instance. Terminal failure has a separate target that
 * includes the message resource. A null target requests cancellation.
 *
 * The coordinator attempts the first target and each change it observes once, even if the provider throws.
 * Changes to warning details or delivery settings alone do not trigger another attempt.
 */
internal class ModuleErrorNotificationCoordinator(private val notifications: StreamingModuleNotifications) : KoinComponent {
    private val log: Logger by inject { parametersOf(this) }

    private var lastAttemptedTarget: Problem? = null
    private var hasAttemptedUpdate: Boolean = false
    private var isReconciling: Boolean = false

    /**
     * Always pass the same manager state flow as [states]. A reentrant update returns immediately. The outer
     * call rereads the latest state after each delivery attempt, so intermediate states can be skipped.
     */
    @MainThread
    internal fun update(states: StateFlow<StreamingModuleManager.State>) {
        if (isReconciling) return
        isReconciling = true
        try {
            while (true) {
                val target = when (val current = states.value) {
                    is StreamingModuleManager.State.Running -> if (current.status.error != null) Problem(current.instanceId) else null
                    is StreamingModuleManager.State.Unresponsive -> Problem(current.instanceId)
                    is StreamingModuleManager.State.Failed -> Problem(current.instanceId, isTerminal = true, messageResource = current.messageResource)
                    else -> null
                }
                if (hasAttemptedUpdate && lastAttemptedTarget == target) break
                lastAttemptedTarget = target
                hasAttemptedUpdate = true
                try {
                    notifications.updateError(
                        StreamingModuleNotifications.NOTIFICATION_ID_MODULE_ERROR,
                        target?.let { StreamingModuleNotifications.ErrorContent.ModuleProblem(it.messageResource) },
                    )
                } catch (failure: Exception) {
                    val message = if (target == null) {
                        "Failed to cancel error notification"
                    } else {
                        "Failed to show error notification for problem=$target"
                    }
                    log.e("ErrorNotification", message, failure)
                }
            }
        } finally {
            isReconciling = false
        }
    }

    private data class Problem(
        val instanceId: StreamingModule.InstanceId,
        val isTerminal: Boolean = false,
        @get:StringRes val messageResource: Int? = null,
    )
}
