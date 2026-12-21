package io.screenstream.core.manager

import io.screenstream.core.CoreKoinTestRule
import io.screenstream.core.StreamingModuleManager.State
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModule.InstanceId
import io.screenstream.core.module.StreamingModule.Status
import io.screenstream.core.module.StreamingModuleNotifications.ErrorContent
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals

internal class ModuleErrorNotificationCoordinatorTest {
    @get:Rule
    val koin = CoreKoinTestRule()

    private val notifications = ManagerNotifications()
    private val coordinator = ModuleErrorNotificationCoordinator(notifications)
    private val states = MutableStateFlow<State>(State.NoModule)
    private val id = InstanceId(StreamingModule.Id("first"))
    private val warning = ErrorContent.ModuleProblem()

    @Test
    fun healthyStatesCancelOnceAndAChangedWarningDoesNotRetryUntilRecovery() {
        update(State.NoModule)
        update(State.Opening)
        update(State.Running(id, IDLE))
        assertAttempts(null)

        notifications.errorDeliveryEnabled = false
        val firstError = IDLE.copy(error = Status.Error.Visible(messageRes = null, offersRestart = false))
        update(State.Running(id, firstError))
        assertAttempts(null, warning)
        notifications.errorDeliveryEnabled = true
        update(State.Running(id, IDLE.copy(error = Status.Error.Hidden)))
        val changed = IDLE.copy(error = Status.Error.Visible(messageRes = android.R.string.cancel, offersRestart = false))
        update(State.Running(id, changed))
        update(State.Unresponsive(id, changed))
        update(State.Running(id, firstError))
        assertAttempts(null, warning)

        update(State.Running(id, IDLE))
        update(State.Unresponsive(id, IDLE))
        assertAttempts(null, warning, null, warning)
    }

    @Test
    fun changedInstanceTerminalKindAndMessageAreDistinctTargets() {
        val next = InstanceId(id.moduleId)
        update(State.Unresponsive(id, IDLE))
        update(State.Unresponsive(next, IDLE))
        update(State.Failed(next))
        update(State.Failed(next))
        assertAttempts(warning, warning, warning)
        update(State.Failed(next, 123))
        update(State.Failed(next, 456))
        update(State.Closing)
        update(State.Closed)
        assertAttempts(warning, warning, warning, ErrorContent.ModuleProblem(123), ErrorContent.ModuleProblem(456), null)
    }

    @Test
    fun failedPostAndFailedCancellationAreEachAttemptedOnce() {
        notifications.onErrorUpdate = { throw IllegalStateException("provider") }
        update(State.Unresponsive(id, IDLE))
        update(State.Running(id, IDLE.copy(error = Status.Error.Hidden)))
        update(State.Running(id, IDLE))
        update(State.Running(id, IDLE.copy(hasConsumer = true)))
        assertAttempts(warning, null)
        notifications.onErrorUpdate = {}
        update(State.Unresponsive(id, IDLE))
        update(State.Closing)
        assertAttempts(warning, null, warning, null)
    }

    @Test
    fun reentrantUpdatesReconcileTheLatestTargetAfterTheProviderReturns() {
        val events = mutableListOf<String>()
        notifications.onErrorUpdate = { content ->
            if (content == warning) {
                events.add("warning entered")
                update(State.Running(id, IDLE))
                update(State.Failed(id, 123))
                events.add("warning returned")
            } else {
                events.add("latest delivered")
            }
        }
        update(State.Unresponsive(id, IDLE))
        assertEquals(listOf("warning entered", "warning returned", "latest delivered"), events)
        assertAttempts(warning, ErrorContent.ModuleProblem(123))
    }

    private fun update(state: State) {
        states.value = state
        coordinator.update(states)
    }

    private fun assertAttempts(vararg contents: ErrorContent?) {
        assertEquals(contents.map { 1000 to it }, notifications.errorUpdates)
    }
}
