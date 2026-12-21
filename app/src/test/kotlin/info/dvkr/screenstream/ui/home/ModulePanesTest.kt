package info.dvkr.screenstream.ui.home

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import info.dvkr.screenstream.R
import info.dvkr.screenstream.ScreenStreamTestApplication
import io.screenstream.core.StreamingModuleManager
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModule.InstanceId
import io.screenstream.core.module.StreamingModule.Status.Error
import io.screenstream.core.module.StreamingModule.Ui.Section
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.uuid.Uuid
import io.screenstream.core.StreamingModuleManager.State as ModuleState

private const val OVERVIEW_TAG = "overview"
private const val SEARCH_TAG = "search"
private const val CAPTURE_ACTION_TAG = "capture"

@RunWith(RobolectricTestRunner::class)
@Config(application = ScreenStreamTestApplication::class, sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ModulePanesTest {
    private val instanceId = InstanceId(StreamingModule.Id("test"))
    private val idleStatus = StreamingModule.Status(isStreaming = false, hasConsumer = false, captureAttempt = null, error = null)

    @get:Rule
    val compose = createComposeRule(ComposeUiTestConfig(inputMode = InputMode.Keyboard))

    @Test
    fun primaryModulePaneKeepsFocusedSearchAboveTheCaptureActionAfterTabAndResize() {
        val viewportHeight = mutableStateOf(300.dp)
        showPrimaryModulePane(viewportHeight)
        val captureAction = compose.onNodeWithTag(CAPTURE_ACTION_TAG)
        val initialCaptureActionBounds = captureAction.fetchSemanticsNode().boundsInRoot

        compose.onNodeWithTag(OVERVIEW_TAG).requestFocus().performKeyInput { pressKey(Key.Tab) }
        assertFocusedSearchAboveCaptureAction()
        assertEquals(initialCaptureActionBounds, captureAction.fetchSemanticsNode().boundsInRoot)

        compose.runOnIdle { viewportHeight.value = 220.dp }
        assertFocusedSearchAboveCaptureAction()
        assertTrue(captureAction.fetchSemanticsNode().boundsInRoot.top < initialCaptureActionBounds.top)
    }

    @Test
    fun runningErrorPresentationControlsTheCardAndRestartIndependentlyOfCapture() {
        val attempt = StreamingModule.CaptureAttemptId(instanceId)
        val status = idleStatus.copy(captureAttempt = attempt, error = Error.Hidden)
        val state = mutableStateOf<ModuleState>(ModuleState.Running(instanceId, status))
        showPrimaryModulePane(mutableStateOf(480.dp), state)
        val context = RuntimeEnvironment.getApplication()
        val title = compose.onNodeWithText(context.getString(R.string.app_module_error_title))
        val restart = compose.onNodeWithText(context.getString(R.string.app_module_error_restart))

        title.assertDoesNotExist()
        compose.runOnIdle {
            state.value = ModuleState.Running(
                instanceId,
                status.copy(error = Error.Visible(messageRes = null, offersRestart = false)),
            )
        }
        title.assertIsDisplayed()
        restart.assertDoesNotExist()

        compose.runOnIdle {
            state.value = ModuleState.Running(
                instanceId,
                status.copy(error = Error.Visible(messageRes = null, offersRestart = true)),
            )
        }
        restart.assertIsDisplayed()
    }

    @Test
    fun unresponsiveBlocksStartAndFailedOmitsModuleContent() {
        val state = mutableStateOf<ModuleState>(ModuleState.Unresponsive(instanceId, idleStatus))
        showPrimaryModulePane(mutableStateOf(480.dp), state)
        val capture = compose.onNodeWithTag(CAPTURE_ACTION_TAG)
        capture.assertIsNotEnabled()
        compose.onNodeWithTag(OVERVIEW_TAG).assertIsDisplayed()

        compose.runOnIdle { state.value = ModuleState.Failed(instanceId) }
        capture.assertDoesNotExist()
        compose.onNodeWithTag(OVERVIEW_TAG).assertDoesNotExist()
        val context = RuntimeEnvironment.getApplication()
        compose.onNodeWithText(context.getString(R.string.app_module_error_restart)).assertIsDisplayed()
    }

    private fun showPrimaryModulePane(
        viewportHeight: State<Dp>,
        state: State<ModuleState> = mutableStateOf(ModuleState.Running(instanceId, idleStatus)),
    ) {
        compose.setContent {
            MaterialTheme {
                Box {
                    PrimaryModulePane(
                        streamingModuleManager = UnusedPaneManager,
                        streamingModuleManagerState = state.value,
                        streamingModuleUi = TestModuleUi,
                        streamingModuleUiSections = TestModuleUi.sections,
                        scrollState = rememberScrollState(),
                        dialogBounds = null,
                        showSettings = true,
                        shortHeader = null,
                        modifier = Modifier.size(width = 280.dp, height = viewportHeight.value),
                        fixedHeaderModifier = Modifier,
                    )
                }
            }
        }
    }

    private fun assertFocusedSearchAboveCaptureAction() {
        val searchBounds = compose.onNodeWithTag(SEARCH_TAG)
            .assertIsFocused()
            .assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot
        val captureActionBounds = compose.onNodeWithTag(CAPTURE_ACTION_TAG)
            .assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot
        assertTrue(searchBounds.bottom <= captureActionBounds.top, "Search $searchBounds overlaps capture action $captureActionBounds")
    }

    private object TestModuleUi : StreamingModule.Ui {
        override val sections = listOf(
            Section(OVERVIEW_TAG, Section.Role.Overview) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(220.dp)
                        .testTag(OVERVIEW_TAG)
                        .focusable(),
                )
            },
            Section(SEARCH_TAG, Section.Role.SettingsSearch) {
                OutlinedTextField(value = "", onValueChange = {}, modifier = Modifier.testTag(SEARCH_TAG), singleLine = true)
            },
        )

        @Composable
        override fun CaptureActionButton(allowStart: Boolean, modifier: Modifier) {
            Box(
                modifier
                    .size(width = 140.dp, height = 48.dp)
                    .testTag(CAPTURE_ACTION_TAG)
                    .semantics { if (!allowStart) disabled() },
            )
        }
    }

    private object UnusedPaneManager : StreamingModuleManager {
        override val modules = emptyList<StreamingModule>()
        override val state = MutableStateFlow<ModuleState>(ModuleState.NoModule)

        @Composable
        override fun InstanceContent(
            instanceId: InstanceId,
            fallback: @Composable () -> Unit,
            layout: @Composable (StreamingModule.Ui) -> Unit,
        ) = error("Unexpected InstanceContent")

        override fun enterApp() = error("Unexpected enterApp")
        override suspend fun openInitialModule(): Boolean = error("Unexpected openInitialModule")
        override fun selectModule(moduleId: StreamingModule.Id) = error("Unexpected selectModule")
        override fun restartModule(expectedInstanceId: InstanceId) = error("Unexpected restartModule")
        override fun exit(): Boolean = error("Unexpected exit")
        override fun requestStreamStop(attempt: StreamingModule.CaptureAttemptId, fromNotification: Boolean) = error("Unexpected requestStreamStop")
        override fun requestRecovery(instanceId: InstanceId, errorToken: Uuid) = error("Unexpected requestRecovery")
    }
}
