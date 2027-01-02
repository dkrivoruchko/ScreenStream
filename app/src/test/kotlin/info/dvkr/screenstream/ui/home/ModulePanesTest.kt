package info.dvkr.screenstream.ui.home

import android.app.ActivityManager
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.preferencesDataStoreFile
import info.dvkr.screenstream.R
import info.dvkr.screenstream.ScreenStreamTestApplication
import info.dvkr.screenstream.SingleActivity
import info.dvkr.screenstream.settings.AppSettings
import info.dvkr.screenstream.update.AppUpdate
import io.screenstream.core.StreamingModuleManager
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModule.InstanceId
import io.screenstream.core.module.StreamingModule.Status.Error
import io.screenstream.core.module.StreamingModule.Ui.Section
import io.screenstream.core.module.StreamingModuleNotifications
import io.screenstream.core.module.StreamingModuleService
import io.screenstream.shared.logging.Logger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.koin.core.module.dsl.factoryOf
import org.koin.core.parameter.parametersOf
import org.koin.dsl.module
import org.koin.mp.KoinPlatformTools
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowBuild
import org.robolectric.shadows.ShadowToast
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid
import io.screenstream.core.R as CoreR
import io.screenstream.core.StreamingModuleManager.State as ModuleState

private const val OVERVIEW_TAG = "overview"
private const val SEARCH_TAG = "search"
private const val CAPTURE_ACTION_TAG = "capture"

@RunWith(RobolectricTestRunner::class)
@Config(application = ScreenStreamTestApplication::class, sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ModulePanesTest {
    private val instanceId = InstanceId(HintModule.id)
    private val idleStatus = StreamingModule.Status(isStreaming = false, hasConsumer = false, captureAttempt = null, error = null)

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>(ComposeUiTestConfig(inputMode = InputMode.Keyboard))

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun closeVendorTipRetriesAfterWriteFailureAndStaysDismissedOnReopen() {
        fun settingsContext() = object : ContextWrapper(compose.activity.applicationContext) {
            private val directory = temporaryFolder.newFolder()
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = directory
        }
        fun readSettings(context: Context) = AppSettings(context).also {
            runBlocking { withTimeout(5.seconds) { it.initialize() } }
        }

        val context = settingsContext()
        val settings = mutableStateOf(readSettings(context))
        val other = object : StreamingModule by HintModule {
            override val id = StreamingModule.Id("other")
            override val description = HintModule.description.copy(titleRes = android.R.string.cancel)
        }
        val manager = object : StreamingModuleManager by TestPaneManager {
            override val modules = listOf(HintModule, other)
            override val state = MutableStateFlow(ModuleState.Running(instanceId, idleStatus))

            @Composable
            override fun InstanceContent(
                instanceId: InstanceId,
                fallback: @Composable () -> Unit,
                layout: @Composable (StreamingModule.Ui) -> Unit,
            ) = layout(TestModuleUi)
        }

        // Resolve either flavor's AppUpdate without starting the store lifecycle or attaching ads.
        Robolectric.buildActivity(SingleActivity::class.java).use { owner ->
            val bindings = module {
                single<StreamingModuleManager> { manager }
                factoryOf(::AppUpdate)
                factory { settings.value }
                single<Logger> {
                    object : Logger {
                        override fun log(level: Logger.Level, tag: String, msg: String, cause: Throwable?) = Unit
                    }
                }
            }
            val koinContext = KoinPlatformTools.defaultContext()
            val originalBrand = Build.BRAND
            try {
                ShadowBuild.setBrand("OnePlus")
                val graph = koinContext.startKoin { modules(bindings) }
                val activity: SingleActivity = checkNotNull(owner.get())
                val update = graph.koin.get<AppUpdate> { parametersOf(activity) }
                compose.setContent {
                    CompositionLocalProvider(LocalActivity provides null) {
                        key(settings.value) { AppScreen(manager, update) }
                    }
                }
                val tipText = context.getString(R.string.app_background_tip)
                val tip = compose.onNodeWithText(tipText)
                val close = compose.onNodeWithText(context.getString(R.string.app_action_close))
                tip.assertIsDisplayed()
                val file = context.preferencesDataStoreFile("app_settings")
                // Block DataStore's temporary file so the write fails.
                val obstacle = File(file.path + ".tmp").apply { check(mkdirs()) }
                val blocker = File(obstacle, "blocker").apply { check(createNewFile()) }
                val toasts = ShadowToast.shownToastCount()
                close.performClick()
                compose.waitUntil(5_000) { ShadowToast.shownToastCount() > toasts }
                assertEquals(context.getString(R.string.app_pref_save_error), ShadowToast.getTextOfLatestToast())
                assertFalse(settings.value.data.value.vendorTipDismissed)
                assertFalse(file.exists())
                tip.assertIsDisplayed()

                check(blocker.delete() && obstacle.delete())
                close.performClick()
                compose.waitUntil(5_000) {
                    settings.value.data.value.vendorTipDismissed && compose.onAllNodesWithText(tipText).fetchSemanticsNodes().isEmpty()
                }

                // A second live DataStore must read the committed bytes from a distinct path.
                val fresh = settingsContext()
                file.copyTo(fresh.preferencesDataStoreFile("app_settings"))
                val reopened = readSettings(fresh)
                assertTrue(reopened.data.value.vendorTipDismissed)
                compose.runOnIdle {
                    settings.value = reopened
                    manager.state.value = ModuleState.Running(InstanceId(other.id), idleStatus)
                }
                compose.onNodeWithText(context.getString(other.description.titleRes)).assertIsDisplayed()
                tip.assertDoesNotExist()
                close.assertDoesNotExist()
            } finally {
                ShadowBuild.setBrand(originalBrand)
                koinContext.stopKoin()
            }
        }
    }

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
        val context = compose.activity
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
    fun runningWithoutControllerUiOffersGenericRecovery() {
        showPrimaryModulePane(mutableStateOf(480.dp), moduleUi = null)
        val context = compose.activity
        compose.onNodeWithText(context.getString(R.string.app_module_error_title)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.app_module_error_restart)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(CoreR.string.core_permission_open_settings)).assertDoesNotExist()
        compose.onNodeWithTag(CAPTURE_ACTION_TAG).assertDoesNotExist()
    }

    @Test
    fun backgroundRestrictionAllowsStartAndKeepsTheFailureMessageWithOneRestart() {
        val context = compose.activity
        val manager = checkNotNull(context.getSystemService(ActivityManager::class.java))
        val wasRestricted = manager.isBackgroundRestricted
        try {
            shadowOf(manager).setBackgroundRestricted(true)
            val state = mutableStateOf<ModuleState>(ModuleState.Running(instanceId, idleStatus))
            showPrimaryModulePane(mutableStateOf(480.dp), state)
            val warning = compose.onNodeWithText(context.getString(R.string.app_background_restricted_title))
            val restart = compose.onAllNodesWithText(context.getString(R.string.app_module_error_restart))
            warning.assertIsDisplayed()
            compose.onNodeWithTag(CAPTURE_ACTION_TAG).assertIsDisplayed().assertIsEnabled()
            restart.assertCountEquals(0)

            compose.runOnIdle { state.value = ModuleState.Failed(instanceId) }
            warning.assertIsDisplayed()
            compose.onNodeWithText(context.getString(HintModule.UNAVAILABLE)).assertIsDisplayed()
            restart.assertCountEquals(1)
            restart[0].assertIsDisplayed()
        } finally {
            shadowOf(manager).setBackgroundRestricted(wasRestricted)
        }
    }

    @Test
    fun backgroundHintReplacesRecoveryAndKeepsOneRestartWhenTheControllerFails() {
        val restarts = mutableListOf<InstanceId>()
        val manager = object : StreamingModuleManager by TestPaneManager {
            override fun restartModule(expectedInstanceId: InstanceId) {
                restarts.add(expectedInstanceId)
            }
        }
        val state = mutableStateOf<ModuleState>(ModuleState.Unresponsive(instanceId, idleStatus))
        showPrimaryModulePane(mutableStateOf(480.dp), state, manager)
        val context = compose.activity
        val settings = compose.onNodeWithText(context.getString(CoreR.string.core_permission_open_settings))
        val title = compose.onNodeWithText(context.getString(R.string.app_module_error_title))
        val restart = compose.onNodeWithText(context.getString(R.string.app_module_error_restart))

        compose.onNodeWithText(context.getString(HintModule.UNRESPONSIVE)).assertIsDisplayed()
        settings.assertIsDisplayed()
        title.assertDoesNotExist()
        restart.assertIsDisplayed()
        compose.onNodeWithTag(OVERVIEW_TAG).assertIsDisplayed()
        compose.onNodeWithTag(CAPTURE_ACTION_TAG).assertIsNotEnabled()

        compose.runOnIdle { state.value = ModuleState.Failed(instanceId, messageResource = android.R.string.cancel) }
        compose.onNodeWithText(context.getString(HintModule.UNAVAILABLE)).assertIsDisplayed()
        settings.assertIsDisplayed()
        title.assertDoesNotExist()
        compose.onNodeWithTag(OVERVIEW_TAG).assertDoesNotExist()
        compose.onNodeWithTag(SEARCH_TAG).assertDoesNotExist()
        compose.onNodeWithTag(CAPTURE_ACTION_TAG).assertDoesNotExist()
        restart.assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf(instanceId), restarts) }
    }

    @Test
    fun backgroundHintUsesTheGenericMessageUnlessTheFailureSuppliesOne() {
        val module = object : StreamingModule by HintModule {
            override val description = HintModule.description.copy(unresponsiveMessageRes = null, unavailableMessageRes = null)
        }
        val manager = object : StreamingModuleManager by TestPaneManager {
            override val modules = listOf(module)
        }
        val state = mutableStateOf<ModuleState>(ModuleState.Unresponsive(instanceId, idleStatus))
        showPrimaryModulePane(mutableStateOf(480.dp), state, manager)
        val context = compose.activity
        val generic = context.getString(R.string.app_module_error_title)
        val explicit = context.getString(android.R.string.cancel)

        fun assertHint(expected: String, absent: String) {
            compose.onNodeWithText(expected).assertIsDisplayed()
            compose.onNodeWithText(absent).assertDoesNotExist()
            compose.onNodeWithText(context.getString(CoreR.string.core_permission_open_settings)).assertIsDisplayed()
            compose.onNodeWithText(context.getString(R.string.app_module_error_restart)).assertIsDisplayed()
        }

        assertHint(generic, explicit)
        compose.runOnIdle { state.value = ModuleState.Failed(instanceId, messageResource = android.R.string.cancel) }
        assertHint(explicit, generic)
        compose.runOnIdle { state.value = ModuleState.Failed(instanceId) }
        assertHint(generic, explicit)
    }

    private fun showPrimaryModulePane(
        viewportHeight: State<Dp>,
        state: State<ModuleState> = mutableStateOf(ModuleState.Running(instanceId, idleStatus)),
        manager: StreamingModuleManager = TestPaneManager,
        moduleUi: StreamingModule.Ui? = TestModuleUi,
    ) {
        compose.setContent {
            MaterialTheme {
                Box {
                    PrimaryModulePane(
                        streamingModuleManager = manager,
                        streamingModuleManagerState = state.value,
                        streamingModuleUi = moduleUi,
                        streamingModuleUiSections = moduleUi?.sections.orEmpty(),
                        scrollState = rememberScrollState(),
                        dialogBounds = null,
                        showSettings = true,
                        shortHeader = null,
                        onDismissVendorTip = null,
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

    private object HintModule : StreamingModule {
        const val UNRESPONSIVE = android.R.string.copy
        const val UNAVAILABLE = android.R.string.paste

        override val id = StreamingModule.Id("test")
        override val priority = 1
        override val serviceClass = StreamingModuleService::class.java
        override val foregroundSlot = StreamingModuleNotifications.ForegroundSlot(1)
        override val description = StreamingModule.Description(
            R.drawable.app_icon_info, android.R.string.ok, 0, 0, 0, 0, 0,
            unresponsiveMessageRes = UNRESPONSIVE,
            unavailableMessageRes = UNAVAILABLE,
        )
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

    private object TestPaneManager : StreamingModuleManager {
        override val modules = listOf(HintModule)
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
