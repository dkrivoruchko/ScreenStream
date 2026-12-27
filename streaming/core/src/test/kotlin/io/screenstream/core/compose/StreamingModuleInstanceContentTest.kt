package io.screenstream.core.compose

import android.app.Notification
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.os.SystemClock
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ActivityScenario
import io.screenstream.core.CoreKoinTestRule
import io.screenstream.core.StreamingModuleManager
import io.screenstream.core.manager.StreamingModuleManagerImpl
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModuleNotifications
import io.screenstream.core.module.StreamingModuleService
import io.screenstream.core.settings.CoreSettingsTestContext
import io.screenstream.core.settings.StreamingSettingsStore
import io.screenstream.core.settings.seedCoreSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val LocalControllerUi = staticCompositionLocalOf<StreamingModule.Ui?> { null }

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class StreamingModuleInstanceContentTest {
    @get:Rule(order = Int.MIN_VALUE)
    val koin = CoreKoinTestRule()

    @get:Rule
    val compose = createEmptyComposeRule()

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val scheduler = TestCoroutineScheduler()
    private val dispatcher = StandardTestDispatcher(scheduler)
    private val module = ContentModule()
    private val requestedInstanceId = mutableStateOf(StreamingModule.InstanceId(module.id))
    private val contentLifecycleOwner = mutableStateOf<LifecycleOwner?>(null)
    private val fallback = mutableStateOf<@Composable () -> Unit>({ Text("fallback") })
    private val controllers = mutableListOf<ContentController>()
    private var startIntent: Intent? = null
    private lateinit var manager: StreamingModuleManagerImpl
    private lateinit var scenario: ActivityScenario<CoreComposeTestActivity>

    @Before
    fun setUp() {
        val application = RuntimeEnvironment.getApplication()
        val settingsContext = CoreSettingsTestContext(application, temporaryFolder.newFolder())
        runBlocking { withTimeout(5.seconds) { seedCoreSettings(settingsContext, """{"selectedModuleId":{"value":"content"}}""") } }
        val settings = StreamingSettingsStore(settingsContext)
        val context = object : ContextWrapper(application) {
            override fun startService(service: Intent): ComponentName {
                check(startIntent == null) { "Second dispatch before delivery" }
                startIntent = Intent(service)
                return checkNotNull(service.component)
            }
        }
        manager = StreamingModuleManagerImpl(listOf(module), context, settings, ContentNotifications(), dispatcher)
        scenario = launchCoreComposeHost {
            val owner = contentLifecycleOwner.value ?: LocalLifecycleOwner.current
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                manager.InstanceContent(requestedInstanceId.value, fallback = fallback.value) { ui ->
                    assertSame(LocalControllerUi.current, ui)
                    // Remembered layout state must never survive a change of launch.
                    val initialUi = remember { ui }
                    assertSame(initialUi, ui)
                    ui.sections.single().content()
                }
            }
        }
        compose.waitForIdle()
    }

    @After
    fun tearDown() {
        try {
            if (::scenario.isInitialized) {
                compose.runOnIdle {
                    manager.exit()
                    controllers.forEach { it.cleanup.complete(true) }
                    scheduler.runCurrent()
                }
                compose.waitUntil("manager Exit completes after Controller cleanup", 5_000) {
                    scheduler.runCurrent()
                    manager.state.value == StreamingModuleManager.State.Closed
                }
            }
        } finally {
            try {
                if (::scenario.isInitialized) scenario.close()
            } finally {
                CoreComposeTestActivity.content = null
            }
        }
    }

    @Test
    fun absentAndUnknownInstanceUseFallbackWhileAdmittedControllerSuppliesItsUiToLayout() {
        compose.onNodeWithText("fallback").assertExists()
        compose.onNodeWithTag("module-content").assertDoesNotExist()
        val controller = open()
        show(controller.instanceId.copy(moduleId = StreamingModule.Id("unknown")))
        compose.onNodeWithText("fallback").assertExists()
        compose.onNodeWithTag("module-content").assertDoesNotExist()

        show(StreamingModule.InstanceId(module.id))
        compose.onNodeWithText("fallback").assertExists()
        compose.onNodeWithTag("module-content").assertDoesNotExist()

        show(controller.instanceId.copy())
        compose.onNodeWithText(controller.label).assertExists()
        compose.onNodeWithTag("module-content").assertExists()
        compose.onNodeWithText("fallback").assertDoesNotExist()
    }

    @Test
    fun controllerFactoryFailureLeavesExactFailedIdentityOnFallback() {
        beginOpening()
        var factoryId: StreamingModule.InstanceId? = null
        compose.runOnIdle {
            manager.onServiceStart(ContentService(), null, checkNotNull(startIntent)) { handle ->
                factoryId = handle.instanceId
                error("Fixture factory failure")
            }
            scheduler.runCurrent()
        }
        val failed = assertIs<StreamingModuleManager.State.Failed>(manager.state.value)
        assertEquals(failed.instanceId, factoryId)
        show(failed.instanceId)
        compose.onNodeWithText("fallback").assertExists()
        compose.onNodeWithTag("module-content").assertDoesNotExist()
        assertTrue(controllers.isEmpty())
    }

    @Test
    fun admittedContentIsAvailableBeforeFirstStatusAndAfterHeartbeatExpires() {
        beginOpening()
        val controller = deliver(reportImmediately = false)
        show(controller.instanceId)
        assertEquals(StreamingModuleManager.State.Opening, manager.state.value)
        compose.onNodeWithText(controller.label).assertExists()
        compose.onNodeWithText("fallback").assertDoesNotExist()

        compose.runOnIdle {
            controller.reportIdle()
            scheduler.runCurrent()
            assertEquals(controller.instanceId, assertIs<StreamingModuleManager.State.Running>(manager.state.value).instanceId)
            ShadowSystemClock.advanceBy(Duration.ofMillis(3001))
            scheduler.advanceTimeBy(3001.milliseconds)
            scheduler.runCurrent()
            assertEquals(controller.instanceId, assertIs<StreamingModuleManager.State.Unresponsive>(manager.state.value).instanceId)
            assertTrue(controller.handle.isAdmitted())
            fallback.value = { Text("unresponsive fallback") }
        }
        compose.onNodeWithText(controller.label).assertExists()
        compose.onNodeWithText("unresponsive fallback").assertDoesNotExist()
    }

    @Test
    fun resumingCollectionObservesRevocationWithoutChangingLayoutInputs() {
        val controller = open()
        val lifecycle = pauseCollection()
        show(controller.instanceId)
        compose.onNodeWithText(controller.label).assertExists()
        compose.runOnIdle {
            controller.handle.reportTerminalFailure()
            scheduler.runCurrent()
            assertFalse(controller.handle.isAdmitted())
        }
        // With stable layout inputs, the stopped collector has not invalidated the mounted content.
        compose.onNodeWithText(controller.label).assertExists()
        compose.onNodeWithText("fallback").assertDoesNotExist()
        compose.runOnIdle { lifecycle.currentState = Lifecycle.State.STARTED }
        compose.onNodeWithText("fallback").assertExists()
        compose.onNodeWithTag("module-content").assertDoesNotExist()
    }

    @Test
    fun activeCollectionRevokesMountedContentWhenTheInstanceFails() {
        val controller = open()
        show(controller.instanceId)
        scenario.onActivity { assertTrue(it.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
        compose.onNodeWithText(controller.label).assertExists()
        compose.onNodeWithText("fallback").assertDoesNotExist()

        compose.runOnIdle {
            controller.handle.reportTerminalFailure()
            scheduler.runCurrent()
            assertFalse(controller.handle.isAdmitted())
            assertEquals(StreamingModuleManager.State.Failed(controller.instanceId), manager.state.value)
        }

        // Keep the same requested identity, fallback input and composition key through revocation.
        compose.onNodeWithText("fallback").assertExists()
        compose.onNodeWithTag("module-content").assertDoesNotExist()
        assertFalse(controller.cleanup.isCompleted)
    }

    @Test
    fun recompositionShowsFallbackAfterFailureWhileCollectionIsPaused() {
        val controller = open()
        pauseCollection()
        show(controller.instanceId)
        compose.onNodeWithText(controller.label).assertExists()
        compose.runOnIdle {
            controller.handle.reportTerminalFailure()
            scheduler.runCurrent()
            assertFalse(controller.handle.isAdmitted())
            // Change the fallback input without replacing the composition or restarting the collector.
            fallback.value = { Text("failed fallback") }
        }
        compose.onNodeWithText("failed fallback").assertExists()
        compose.onNodeWithText(controller.label).assertDoesNotExist()
        assertIs<StreamingModuleManager.State.Failed>(manager.state.value)
    }

    @Test
    fun closingAndReplacedControllerCannotRenderForStaleIdentity() {
        val old = open()
        show(old.instanceId)
        compose.onNodeWithText(old.label).assertExists()
        compose.runOnIdle {
            manager.restartModule(old.instanceId)
            scheduler.runCurrent()
            assertFalse(old.handle.isAdmitted())
        }
        compose.onNodeWithText("fallback").assertExists()
        compose.onNodeWithText(old.label).assertDoesNotExist()
        compose.runOnIdle {
            old.cleanup.complete(true)
            scheduler.runCurrent()
        }
        compose.waitUntil("replacement Service start after controller cleanup", 5_000) {
            scheduler.runCurrent()
            startIntent != null
        }
        val replacement = deliver()
        assertNotEquals(old.instanceId, replacement.instanceId)
        // Recompose at the same site with the stale launch still requested.
        compose.runOnIdle { fallback.value = { Text("stale fallback") } }
        compose.onNodeWithText("stale fallback").assertExists()
        compose.onNodeWithText(replacement.label).assertDoesNotExist()
        show(replacement.instanceId)
        compose.onNodeWithText(replacement.label).assertExists()
        compose.onNodeWithText("stale fallback").assertDoesNotExist()

        compose.runOnIdle {
            assertTrue(manager.exit())
            scheduler.runCurrent()
        }
        compose.onNodeWithText("stale fallback").assertExists()
        compose.onNodeWithText(replacement.label).assertDoesNotExist()
    }

    @Test
    fun directIdentityChangeUsesTheReplacementWithoutWaitingForCollection() {
        val old = open()
        pauseCollection()
        show(old.instanceId)
        compose.onNodeWithText(old.label).assertExists()
        compose.runOnIdle {
            manager.restartModule(old.instanceId)
            old.cleanup.complete(true)
            scheduler.runCurrent()
        }
        compose.waitUntil("replacement Service start after controller cleanup", 5_000) {
            scheduler.runCurrent()
            startIntent != null
        }
        val replacement = deliver()

        // Keep the same composition checkpoint and a stopped collector as the requested launch changes.
        compose.runOnIdle { requestedInstanceId.value = replacement.instanceId }
        compose.onNodeWithText(replacement.label).assertExists()
        compose.onNodeWithText(old.label).assertDoesNotExist()
    }

    private fun pauseCollection(): LifecycleRegistry =
        compose.runOnIdle {
            val owner = object : LifecycleOwner {
                override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.CREATED }
            }
            contentLifecycleOwner.value = owner
            owner.lifecycle
        }

    private fun show(instanceId: StreamingModule.InstanceId) {
        compose.runOnIdle {
            requestedInstanceId.value = instanceId
        }
        compose.waitForIdle()
    }

    private fun beginOpening() {
        compose.runOnIdle {
            runBlocking { withTimeout(5.seconds) { assertFalse(manager.openInitialModule()) } }
            scheduler.runCurrent()
            assertEquals(StreamingModuleManager.State.Opening, manager.state.value)
            checkNotNull(startIntent)
        }
    }

    private fun open(): ContentController {
        beginOpening()
        return deliver()
    }

    private fun deliver(reportImmediately: Boolean = true): ContentController {
        lateinit var controller: ContentController
        compose.runOnIdle {
            val intent = checkNotNull(startIntent).also { startIntent = null }
            // Admit at the real manager callback; Service lifecycle has its own dedicated suite.
            manager.onServiceStart(ContentService(), null, intent) { handle ->
                ContentController(handle, "controller-${controllers.size}", reportImmediately).also {
                    controller = it
                    controllers.add(it)
                }
            }
            scheduler.runCurrent()
            if (reportImmediately) {
                assertEquals(controller.instanceId, assertIs<StreamingModuleManager.State.Running>(manager.state.value).instanceId)
            }
        }
        return controller
    }

    private class ContentController(
        val handle: StreamingModule.Controller.ManagerHandle,
        val label: String,
        private val reportImmediately: Boolean,
    ) : StreamingModule.Controller {
        override val instanceId = handle.instanceId
        val cleanup = CompletableDeferred<Boolean>()
        private val ui = object : StreamingModule.Ui {
            override val sections = listOf(
                StreamingModule.Ui.Section("content", StreamingModule.Ui.Section.Role.Overview) {
                    Text(label, Modifier.testTag("module-content"))
                }
            )

            @Composable
            override fun CaptureActionButton(allowStart: Boolean, modifier: Modifier) = Unit
        }

        fun reportIdle() = handle.reportStatus(
            StreamingModule.Status(isStreaming = false, hasConsumer = false, captureAttempt = null, error = null),
            SystemClock.uptimeMillis()
        )

        override fun startModule() {
            if (reportImmediately) reportIdle()
        }

        override fun requestStreamStop(attempt: StreamingModule.CaptureAttemptId, fromNotification: Boolean) = Unit
        override fun requestModuleShutdown() = Unit
        override suspend fun awaitCleanup(): Boolean = cleanup.await()

        @Composable
        override fun Content(layout: @Composable (StreamingModule.Ui) -> Unit) {
            CompositionLocalProvider(LocalControllerUi provides ui) {
                layout(ui)
            }
        }
    }

    private class ContentModule : StreamingModule {
        override val id = StreamingModule.Id("content")
        override val priority = 1
        override val description = StreamingModule.Description(0, 0, 0, 0, 0, 0, 0)
        override val serviceClass = ContentService::class.java
        override val foregroundSlot = StreamingModuleNotifications.ForegroundSlot(1)
    }

    private class ContentService : StreamingModuleService() {
        override fun createController(managerHandle: StreamingModule.Controller.ManagerHandle): StreamingModule.Controller =
            error("Controller admission is supplied directly to the manager in this UI suite")
    }

    private class ContentNotifications : StreamingModuleNotifications {
        override fun buildForeground(action: StreamingModuleNotifications.ForegroundAction): Notification = error("No Service lifecycle in this suite")
        override fun updateError(notificationId: Int, content: StreamingModuleNotifications.ErrorContent?) = Unit
        override fun areNotificationsEnabled(channel: StreamingModuleNotifications.Channel): Boolean = true
        override fun channelSettingsIntent(channel: StreamingModuleNotifications.Channel): Intent? = null
    }
}
