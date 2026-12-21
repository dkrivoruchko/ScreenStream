package io.screenstream.vnc.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.core.module.StreamingModule
import io.screenstream.vnc.R
import io.screenstream.vnc.settings.VncSettings
import io.screenstream.vnc.ui.UiController.Action
import io.screenstream.vnc.ui.UiController.State
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class VncContentTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val controller = Controller()

    @Test
    fun hostCanBlockStartWhileStopRemainsAvailableAndTargetsOnlyTheCurrentAttempt() {
        val allowed = mutableStateOf(false)
        controller.state.value = State(action = Action.Start(true))
        show { it.CaptureActionButton(allowStart = allowed.value) }
        val start = compose.onNodeWithContentDescription(text(R.string.vnc_stream_start_capture))
        start.assertIsNotEnabled()
        compose.runOnIdle { allowed.value = true }
        start.assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(1, controller.starts)
            controller.state.value = State(action = Action.Busy)
            allowed.value = false
        }
        compose.onNode(hasClickAction()).assertIsNotEnabled()

        val first = newAttempt()
        val next = newAttempt()
        compose.runOnIdle { controller.state.value = State(action = Action.Stop(first), stopSeconds = 10) }
        val stop = compose.onNodeWithContentDescription(text(R.string.vnc_stream_stop_capture))
        // The controller can move on before Compose has committed the replacement button.
        stop.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick) { click ->
            controller.state.value = State(action = Action.Stop(next), stopSeconds = 9)
            click()
        }
        compose.runOnIdle {
            assertTrue(controller.stops.isEmpty())
            controller.state.value = State(action = Action.Stop(next), stopSeconds = 8)
        }
        stop.assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(next), controller.stops) }
    }

    @Test
    fun loadingIsReplacedByTheCurrentSuspensionReasonUntilRecovery() {
        show { ui -> ui.sections.filter { it.id == "loading" || it.id == "suspension" }.forEach { it.content() } }
        val pending = compose.onNodeWithText(text(R.string.vnc_server_pending))
        pending.assertExists()
        for ((problem, message) in listOf(
            ScreenCaptureProblem.InvalidRequest to R.string.vnc_error_suspension_invalid_request,
            ScreenCaptureProblem.CaptureUnavailable to R.string.vnc_error_suspension_unavailable,
            ScreenCaptureProblem.ResourceExhausted to R.string.vnc_error_suspension_resources,
        )) {
            compose.runOnIdle { controller.state.value = State(settings = VncSettings.Data(), suspensionProblem = problem) }
            pending.assertDoesNotExist()
            compose.onNodeWithText(text(message)).assertExists()
        }
        compose.runOnIdle { controller.state.value = State(settings = VncSettings.Data()) }
        compose.onNodeWithText(text(R.string.vnc_error_suspension_resources)).assertDoesNotExist()
    }

    @Test
    fun clearingSearchRestoresTheExpandedGroupWithoutIndexingPrivateValues() {
        controller.state.value = State(settings = VncSettings.Data(name = "MyPrivateTablet"))
        show { ui ->
            Column(Modifier.verticalScroll(rememberScrollState())) {
                ui.sections.filter { it.id.startsWith("settings-") }.forEach { it.content() }
            }
        }
        val port = compose.onNodeWithText(text(R.string.vnc_pref_connection_tcp_port))
        val grayscale = compose.onNodeWithText(text(R.string.vnc_pref_image_grayscale))
        val search = compose.onNode(hasSetTextAction())
        compose.onNodeWithText(text(R.string.vnc_pref_connection_group)).performScrollTo().performClick()
        port.assertExists()
        search.performTextReplacement("grayscale")
        port.assertDoesNotExist()
        grayscale.assertExists()
        search.performTextReplacement("MyPrivateTablet")
        compose.onNodeWithText(text(R.string.vnc_pref_search_no_results)).assertExists()
        compose.onNodeWithContentDescription(text(R.string.vnc_pref_search_clear)).performClick()
        port.assertExists()
        grayscale.assertDoesNotExist()
    }

    @Test
    fun liveSwitchAndPortDismissalUseDifferentEditPoliciesAndReportFailedSetup() {
        controller.state.value = State(settings = VncSettings.Data(), setupEditable = true)
        show { ui ->
            Column(Modifier.verticalScroll(rememberScrollState())) {
                ui.sections.filter { it.id == "settings-automation" || it.id == "settings-connection" }.forEach { it.content() }
            }
        }
        fun click(id: Int) = compose.onNodeWithText(text(id)).performScrollTo().performClick()
        click(R.string.vnc_pref_automation_group)
        click(R.string.vnc_pref_automation_keep_awake)
        click(R.string.vnc_pref_connection_group)
        click(R.string.vnc_pref_connection_tcp_port)
        compose.onNode(hasSetTextAction()).performTextReplacement("6001")
        compose.dismissEditor()
        val failure = text(R.string.vnc_pref_connection_save_error)
        compose.runOnIdle {
            assertTrue(controller.live.single().behavior.keepScreenAwake)
            assertEquals(6001, controller.setup.single().network.port)
            assertEquals(failure, ShadowToast.getTextOfLatestToast())
        }
    }

    private fun show(layout: @Composable (StreamingModule.Ui) -> Unit) {
        compose.setContent { VncTestTheme { VncContent(controller, layout) } }
    }

    private fun text(id: Int) = compose.activity.getString(id)

    private class Controller : UiController {
        override val state = MutableStateFlow(State())
        var starts = 0
        val stops = mutableListOf<StreamingModule.CaptureAttemptId>()
        val live = mutableListOf<VncSettings.Data>()
        val setup = mutableListOf<VncSettings.Data>()

        override fun start() {
            starts++
        }

        override fun stop(attempt: StreamingModule.CaptureAttemptId) {
            stops += attempt
        }

        override fun retryListener(address: UiController.Address) = error("Unexpected retry")

        override suspend fun editLive(transform: VncSettings.Data.() -> VncSettings.Data): Boolean {
            live += checkNotNull(state.value.settings).transform()
            return true
        }

        override suspend fun editSetup(transform: VncSettings.Data.() -> VncSettings.Data): Boolean {
            setup += checkNotNull(state.value.settings).transform()
            return false
        }

        override suspend fun regenerateCertificate(): Boolean = error("Unexpected renewal")
    }
}
