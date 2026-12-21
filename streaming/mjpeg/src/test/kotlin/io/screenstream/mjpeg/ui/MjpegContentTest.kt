package io.screenstream.mjpeg.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModule.Ui.ModalHost
import io.screenstream.mjpeg.MjpegCaptureSession.State.SuspensionProblem
import io.screenstream.mjpeg.MjpegKoinTestRule
import io.screenstream.mjpeg.MjpegStreamingModule
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.IsolatedSettingsContext
import io.screenstream.mjpeg.settings.MjpegSettings
import io.screenstream.mjpeg.ui.UiController.Action
import io.screenstream.mjpeg.ui.UiController.Command
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class MjpegContentTest {
    @get:Rule(order = Int.MIN_VALUE)
    val koin = MjpegKoinTestRule()

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val controller = RecordingUiController()
    private val settings by lazy { MjpegSettings(IsolatedSettingsContext(compose.activity, temporaryFolder.newFolder())) }

    @Test
    fun captureButtonSendsOnlyEnabledActions() {
        showContent { it.CaptureActionButton(allowStart = true) }
        val start = compose.onNodeWithText(text(R.string.mjpeg_stream_start_capture))
        val stop = compose.onNodeWithContentDescription(text(R.string.mjpeg_stream_stop_capture))
        start.assertIsNotEnabled()

        setAction(Action.Start(enabled = true))
        start.assertIsEnabled().performClick()
        setAction(Action.Busy)
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo.Indeterminate)).assertExists()
        compose.onNode(hasClickAction()).assertIsNotEnabled()
        start.assertDoesNotExist()
        stop.assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf<Command>(Command.Start), controller.commands) }

        val attempt = StreamingModule.CaptureAttemptId(controller.instanceId)
        setAction(Action.Stop(attempt))
        stop.assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(Command.Start, Command.Stop(attempt)), controller.commands) }
    }

    @Test
    fun unresponsiveHostDisablesStartAndKeepsBusyAndStopAvailable() {
        controller.state.value = controller.state.value.copy(action = Action.Start(enabled = true))
        showContent { it.CaptureActionButton(allowStart = false) }
        val start = compose.onNodeWithText(text(R.string.mjpeg_stream_start_capture)).assertIsNotEnabled()
        start.performSemanticsAction(SemanticsActions.OnClick) { click -> click() }
        compose.runOnIdle { assertTrue(controller.commands.isEmpty()) }

        setAction(Action.Busy)
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo.Indeterminate)).assertExists()
        compose.onNode(hasClickAction()).assertIsNotEnabled()

        val attempt = StreamingModule.CaptureAttemptId(controller.instanceId)
        setAction(Action.Stop(attempt))
        compose.onNodeWithContentDescription(text(R.string.mjpeg_stream_stop_capture)).assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf<Command>(Command.Stop(attempt)), controller.commands) }
    }

    @Test
    fun countdownTickKeepsTheSpokenStopLabelAndThePressedAttempt() {
        val attempt = StreamingModule.CaptureAttemptId(controller.instanceId)
        controller.state.value = controller.state.value.copy(action = Action.Stop(attempt), remainingSeconds = 10)
        showContent { it.CaptureActionButton(allowStart = true) }
        val stop = compose.onNodeWithContentDescription(text(R.string.mjpeg_stream_stop_capture))
        val center = stop.assertIsEnabled().fetchSemanticsNode().boundsInRoot.center
        compose.onRoot().performTouchInput { down(center) }
        compose.runOnIdle { controller.state.value = controller.state.value.copy(remainingSeconds = 9) }
        stop.assertIsEnabled()
        compose.onRoot().performTouchInput { up() }
        compose.runOnIdle { assertEquals(listOf<Command>(Command.Stop(attempt)), controller.commands) }
    }

    @Test
    fun suspensionMessageTracksTheCurrentProblemAndDisappearsOnRecovery() {
        showContent { ui -> ui.sections.firstOrNull { it.id == "suspension" }?.content?.invoke() }
        val messages = mapOf(
            SuspensionProblem.InvalidRequest to R.string.mjpeg_error_suspension_invalid_request,
            SuspensionProblem.CaptureUnavailable to R.string.mjpeg_error_suspension_unavailable,
            SuspensionProblem.ResourceExhausted to R.string.mjpeg_error_suspension_resources,
        )
        for ((problem, resource) in messages) {
            compose.runOnIdle { controller.state.value = controller.state.value.copy(suspensionProblem = problem) }
            compose.onNodeWithText(text(resource)).assertIsDisplayed()
        }
        compose.runOnIdle { controller.state.value = controller.state.value.copy(suspensionProblem = null) }
        messages.values.forEach { compose.onNodeWithText(text(it)).assertDoesNotExist() }
    }

    @Test
    fun staleStopClickBeforeRecompositionIsIgnored() {
        val initial = StreamingModule.CaptureAttemptId(controller.instanceId)
        val next = StreamingModule.CaptureAttemptId(controller.instanceId)
        controller.state.value = controller.state.value.copy(action = Action.Stop(initial))
        showContent { it.CaptureActionButton(allowStart = true) }
        val stop = compose.onNodeWithContentDescription(text(R.string.mjpeg_stream_stop_capture))
        stop.performSemanticsAction(SemanticsActions.OnClick) { click ->
            // Deliver the old callback before Compose can replace the button.
            controller.state.value = controller.state.value.copy(action = Action.Stop(next))
            click()
        }
        compose.runOnIdle { assertTrue(controller.commands.isEmpty()) }

        stop.performClick()
        compose.runOnIdle { assertEquals(listOf<Command>(Command.Stop(next)), controller.commands) }
    }

    @Test
    fun replacingStartWithStopDuringPressCancelsTheGesture() {
        assertPressCancelled(Action.Start(enabled = true), R.string.mjpeg_stream_start_capture)
    }

    @Test
    fun replacingTheAttemptDuringPressCancelsStopEvenWhenItsLabelIsUnchanged() {
        assertPressCancelled(Action.Stop(StreamingModule.CaptureAttemptId(controller.instanceId)), R.string.mjpeg_stream_stop_capture)
    }

    private fun assertPressCancelled(initial: Action, initialLabel: Int) {
        controller.state.value = controller.state.value.copy(action = initial)
        showContent { it.CaptureActionButton(allowStart = true) }
        val nextAttempt = StreamingModule.CaptureAttemptId(controller.instanceId)
        val button = if (initial is Action.Stop) {
            compose.onNodeWithContentDescription(text(initialLabel))
        } else {
            compose.onNodeWithText(text(initialLabel))
        }
        val buttonCenter = button.assertIsEnabled().fetchSemanticsNode().boundsInRoot.center
        // The button may leave composition between events. Finish the same gesture on the stable root.
        compose.onRoot().performTouchInput { down(buttonCenter) }
        setAction(Action.Stop(nextAttempt))
        val stop = compose.onNodeWithContentDescription(text(R.string.mjpeg_stream_stop_capture)).assertIsEnabled()
        compose.onRoot().performTouchInput { up() }
        compose.runOnIdle { assertTrue(controller.commands.isEmpty()) }

        stop.performClick()
        compose.runOnIdle { assertEquals(listOf<Command>(Command.Stop(nextAttempt)), controller.commands) }
    }

    @Test
    fun movingPortEditorBetweenPanesKeepsTheDraftUntilDismissed() {
        val original = initialSettings()
        val secondPane = mutableStateOf(false)
        val destinationTag = "destination-port-editor"
        val destination = object : ModalHost by TestMjpegModalHost {
            @Composable
            override fun Modal(title: String, onDismissRequest: () -> Unit, content: @Composable () -> Unit) {
                TestMjpegModalHost.Modal(title, onDismissRequest) {
                    Box(Modifier.testTag(destinationTag)) { content() }
                }
            }
        }
        showContent { ui ->
            val section = ui.sections.firstOrNull { it.id == "settings-connection" } ?: return@showContent
            val movable = remember { movableContentOf<@Composable () -> Unit> { it() } }
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.align(Alignment.TopCenter)) { if (!secondPane.value) movable(section.content) }
                Box(Modifier.align(Alignment.BottomCenter)) {
                    ModalHost.Provide(destination) { if (secondPane.value) movable(section.content) }
                }
            }
        }
        openPortEditor().performTextReplacement("8181")
        compose.onNodeWithTag(destinationTag).assertDoesNotExist()

        compose.runOnIdle { secondPane.value = true }
        compose.onNode(portField() and hasAnyAncestor(hasTestTag(destinationTag))).assertTextContains("8181")
        assertEquals(original, compose.awaitSavedMjpegSettings(settings))
        compose.closeTestModal()
        assertEquals(original.copy(network = original.network.copy(httpPort = 8181)), compose.awaitSavedMjpegSettings(settings))
    }

    @Test
    fun removingThePortSectionDoesNotSaveItsDraft() {
        val original = initialSettings()
        val visible = mutableStateOf(true)
        showContent { ui ->
            if (visible.value) ui.sections.firstOrNull { it.id == "settings-connection" }?.content?.invoke()
        }
        val field = openPortEditor()
        field.performTextReplacement("8181")
        field.assertTextContains("8181")
        compose.runOnIdle { visible.value = false }
        compose.onNode(isDialog()).assertDoesNotExist()
        assertEquals(original, compose.awaitSavedMjpegSettings(settings))
    }

    @Test
    fun searchActionClearsFocusAndSavedStateRestoresTheFilter() {
        val restoration = StateRestorationTester(compose)
        val store = settings
        restoration.setContent {
            MjpegTestTheme {
                MjpegContent(controller, store) { ui ->
                    Column {
                        ui.sections.single { it.role == StreamingModule.Ui.Section.Role.SettingsSearch }.content()
                        ui.sections.firstOrNull { it.id == "settings-search-empty" }?.content?.invoke()
                    }
                }
            }
        }

        val query = "unrelated-missing-term"
        val field = compose.onNode(hasSetTextAction())
        val empty = hasText(text(R.string.mjpeg_pref_search_no_results))
        field.performClick().performTextReplacement(query)
        field.assertIsFocused().performImeAction()
        field.assertIsNotFocused().assertTextContains(query)
        compose.waitUntilExactlyOneExists(empty, timeoutMillis = 5_000)

        restoration.emulateSavedInstanceStateRestore()
        field.assertTextContains(query)
        compose.waitUntilExactlyOneExists(empty, timeoutMillis = 5_000)
        compose.onNodeWithContentDescription(text(R.string.mjpeg_pref_search_clear)).performClick()
        compose.onNode(empty).assertDoesNotExist()
    }

    @Test
    fun clearingSearchRestoresExpandedGroupsAndSearchNeverBlocksStart() {
        controller.state.value = controller.state.value.copy(action = Action.Start(enabled = true))
        val allGroups = setOf("settings-image", "settings-automation", "settings-connection", "settings-webpage", "settings-access")
        var sections = emptySet<String>()
        showContent { ui ->
            // Offscreen sections may be absent from the lazy list's semantics tree.
            SideEffect { sections = ui.sections.filter { it.role == StreamingModule.Ui.Section.Role.Settings }.map { it.id }.toSet() }
            SearchTestLayout(ui)
        }
        compose.waitUntil(5_000) { sections == allGroups }
        val image = hasText(text(R.string.mjpeg_pref_image_group))
        val connection = hasText(text(R.string.mjpeg_pref_connection_group))
        val expanded = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text(R.string.mjpeg_expanded))
        val collapsed = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text(R.string.mjpeg_collapsed))
        val search = hasSetTextAction() and SemanticsMatcher.expectValue(
            SemanticsProperties.HintText, text(R.string.mjpeg_pref_search_placeholder),
        )
        val start = compose.onNodeWithText(text(R.string.mjpeg_stream_start_capture))
        scrollTo(image).performClick()
        compose.onNode(image).assert(expanded)
        scrollTo(connection).assert(collapsed)

        val portTitle = text(R.string.mjpeg_pref_connection_http_port)
        scrollTo(search).performTextReplacement(portTitle)
        compose.runOnIdle { assertEquals(setOf("settings-connection"), sections) }
        scrollTo(hasText(portTitle) and !hasSetTextAction()).performClick()
        compose.onNode(portField()).assertIsEnabled()
        compose.closeTestModal()
        start.assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf<Command>(Command.Start), controller.commands) }

        scrollTo(search).performTextReplacement("unrelated-missing-term")
        compose.runOnIdle { assertEquals(setOf("settings-search-empty"), sections) }
        scrollTo(hasText(text(R.string.mjpeg_pref_search_no_results))).assertIsDisplayed()
        start.assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf<Command>(Command.Start, Command.Start), controller.commands) }

        scrollTo(search)
        compose.onNodeWithContentDescription(text(R.string.mjpeg_pref_search_clear)).performClick()
        compose.runOnIdle { assertEquals(allGroups, sections) }
        scrollTo(image).assert(expanded)
        scrollTo(connection).assert(collapsed)
    }

    @Test
    fun clearingClientsClosesTheFullListAndReturningClientsDoNotReopenIt() {
        val clients = (1..4).map { clientInfo(it, active = it < 4) }
        val statistics = UiController.Statistics(clients = clients)
        controller.state.value = controller.state.value.copy(statistics = statistics)
        showContent { ui ->
            Column(Modifier.verticalScroll(rememberScrollState())) {
                ui.sections.single { it.id == "statistics" }.content()
            }
        }
        val hiddenClient = hasText("192.168.1.4:8004")
        val viewAll = compose.onNodeWithText(text(R.string.mjpeg_stats_show_full_list))
        compose.onNodeWithText(text(R.string.mjpeg_stats_title)).performClick()
        compose.onNode(hiddenClient).assertDoesNotExist()
        viewAll.performScrollTo().performClick()
        compose.onNode(isDialog()).assertExists()
        scrollTo(hiddenClient).assertIsDisplayed()

        compose.runOnIdle { controller.state.value = controller.state.value.copy(statistics = UiController.Statistics()) }
        compose.onNode(isDialog()).assertDoesNotExist()
        viewAll.assertDoesNotExist()
        compose.runOnIdle { controller.state.value = controller.state.value.copy(statistics = statistics) }
        viewAll.assertExists()
        compose.onNode(isDialog()).assertDoesNotExist()
    }

    private fun showContent(layout: @Composable (StreamingModule.Ui) -> Unit) {
        val store = settings
        compose.setContent { MjpegTestTheme { MjpegContent(controller, store, layout) } }
    }

    private fun setAction(action: Action) {
        compose.runOnIdle { controller.state.value = controller.state.value.copy(action = action) }
    }

    private fun initialSettings(): MjpegSettings.Data = runBlocking {
        withTimeout(5.seconds) {
            // Seed a non-default port before testing a draft against the saved value.
            settings.updateData { copy(network = network.copy(httpPort = 9090)) }
            settings.data.first()
        }
    }

    private fun openPortEditor(): SemanticsNodeInteraction {
        val group = hasText(text(R.string.mjpeg_pref_connection_group))
        compose.waitUntilExactlyOneExists(group, timeoutMillis = 5_000)
        compose.onNode(group).performClick()
        compose.onNodeWithText(text(R.string.mjpeg_pref_connection_http_port)).performClick()
        return compose.onNode(portField())
    }

    private fun portField(): SemanticsMatcher =
        hasSetTextAction() and hasText(text(R.string.mjpeg_pref_connection_http_port_label))

    private fun scrollTo(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(matcher)
        return compose.onNode(matcher)
    }

    private fun text(resource: Int): String = compose.activity.getString(resource)
}

private class RecordingUiController : UiController {
    val instanceId = StreamingModule.InstanceId(MjpegStreamingModule().id)
    override val state = MutableStateFlow(UiController.State(instanceId, Action.Start(enabled = false), editPolicy = MjpegSettings.EditPolicy.All))
    val commands = mutableListOf<Command>()

    override fun send(uiCommand: Command) {
        commands += uiCommand
    }
}

@Composable
private fun SearchTestLayout(ui: StreamingModule.Ui) {
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        LazyColumn(Modifier.weight(1f)) {
            items(ui.sections, key = { it.id }) { section -> section.content() }
        }
        ui.CaptureActionButton(allowStart = true, modifier = Modifier.padding(8.dp))
    }
}
