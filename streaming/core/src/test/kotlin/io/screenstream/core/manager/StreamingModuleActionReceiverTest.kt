package io.screenstream.core.manager

import android.app.ActivityManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager.ComponentInfoFlags
import android.net.Uri
import android.os.Looper
import androidx.compose.runtime.Composable
import io.screenstream.core.CoreKoinTestRule
import io.screenstream.core.StreamingModuleManager
import io.screenstream.core.module.StreamingModule
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.loadKoinModules
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAppTask
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
internal class StreamingModuleActionReceiverTest {
    private val manager = RecordingActionManager()
    private val receiver = StreamingModuleActionReceiver()
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val instance = StreamingModule.InstanceId(StreamingModule.Id("module / encoded"), Uuid.parse("12345678-1234-1234-1234-123456789abc"))
    private val attempt = StreamingModule.CaptureAttemptId(instance, Uuid.parse("abcdefab-1234-1234-1234-123456789abc"))
    private val token = Uuid.parse("fedcbafe-1234-1234-1234-123456789abc")

    @get:Rule
    val koin = CoreKoinTestRule()

    @Before
    fun setUp() {
        loadKoinModules(module { single<StreamingModuleManager> { manager } })
    }

    @Test
    fun acceptedExitOnlyDelegatesToTheManager() = assertExit(accepted = true)

    @Test
    fun rejectedExitOnlyDelegatesToTheManager() = assertExit(accepted = false)

    private fun assertExit(accepted: Boolean) {
        manager.acceptExit = accepted
        val application = RuntimeEnvironment.getApplication()
        val activityManager = checkNotNull(application.getSystemService(ActivityManager::class.java))
        val task = ShadowAppTask.newInstance()
        shadowOf(activityManager).setAppTasks(listOf(task))
        assertSame(task, activityManager.appTasks.single())

        StreamingModuleActionReceiver.exitAction(application).send()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf<Action>(Action.Exit), manager.commands)
        assertFalse(shadowOf(task).isFinishedAndRemoved)
        val appShadow = shadowOf(application)
        assertNull(appShadow.nextStartedActivity)
        assertNull(appShadow.nextStartedService)
        assertNull(appShadow.nextStoppedService)
    }

    @Test
    fun immutableExplicitActionsKeepTheirOriginalTargetsAfterNewFactoriesRun() {
        val original = actions()
        val (exit, stop, recovery) = original
        val component = ComponentName(context, StreamingModuleActionReceiver::class.java)
        assertFalse(context.packageManager.getReceiverInfo(component, ComponentInfoFlags.of(0)).exported)
        assertEquals(original, actions())
        original.forEach { action ->
            assertTrue(action.isImmutable)
            assertEquals(component, shadowOf(action).savedIntent.component)
        }
        assertEquals(3, original.toSet().size)
        assertNull(shadowOf(exit).savedIntent.data)
        assertEquals(exit, StreamingModuleActionReceiver.exitAction(context))
        for (other in listOf(StreamingModule.InstanceId(instance.moduleId), instance.copy(moduleId = StreamingModule.Id("other")))) {
            assertNotEquals(stop, StreamingModuleActionReceiver.stopAction(context, attempt.copy(instanceId = other)))
            assertNotEquals(recovery, StreamingModuleActionReceiver.recoveryAction(context, other, token))
        }
        assertNotEquals(stop, StreamingModuleActionReceiver.stopAction(context, StreamingModule.CaptureAttemptId(instance)))
        assertNotEquals(recovery, StreamingModuleActionReceiver.recoveryAction(context, instance, Uuid.random()))
        original.forEach { it.send() }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(Action.Exit, Action.Stop(attempt, fromNotification = true), Action.Recover(instance, token)), manager.commands)
    }

    @Test
    fun exitRejectsDataAndTargetedActionsRequireTheirOwnData() {
        val (exit, stop, recovery) = actions().map { shadowOf(it).savedIntent }
        val oldExit = Uri.Builder().scheme("screenstream").authority("module-exit")
            .appendPath(instance.moduleId.value).appendPath(instance.uuid.toString()).build()
        receiver.onReceive(context, null)
        receiver.onReceive(context, Intent())
        for (intent in listOf(exit, stop, recovery)) {
            receiver.onReceive(context, Intent(intent).setAction("unknown"))
        }
        for (data in listOf(oldExit, stop.data, recovery.data, Uri.EMPTY)) {
            receiver.onReceive(context, Intent(exit).setData(data))
        }
        receiver.onReceive(context, Intent(stop).setData(null))
        receiver.onReceive(context, Intent(recovery).setData(null))
        receiver.onReceive(context, Intent(stop).setData(recovery.data))
        receiver.onReceive(context, Intent(recovery).setData(stop.data))
        assertTrue(manager.commands.isEmpty())
        receiver.onReceive(context, exit)
        assertEquals(listOf<Action>(Action.Exit), manager.commands)
    }

    @Test
    fun malformedAndNoncanonicalUrisNeverDispatch() {
        for (action in actions().drop(1)) {
            val intent = shadowOf(action).savedIntent
            val uri = checkNotNull(intent.data)
            val encodedPath = checkNotNull(uri.encodedPath)
            val target = uri.pathSegments.last()
            val mutations = listOf(
                uri.buildUpon().scheme("other").build(),
                uri.buildUpon().authority("other").build(),
                uri.buildUpon().appendPath("extra").build(),
                uri.buildUpon().path("/missing").build(),
                uri.buildUpon().encodedQuery("x=1").build(),
                uri.buildUpon().fragment("fragment").build(),
                uri.buildUpon().encodedPath("/%20/" + encodedPath.split('/').drop(2).joinToString("/")).build(),
                uri.buildUpon().encodedPath(encodedPath + "/").build(),
                uri.buildUpon().encodedPath(encodedPath.replaceFirst("/", "//")).build(),
                Uri.parse(uri.toString().replace(instance.uuid.toString(), "invalid")),
                Uri.parse(uri.toString().replace(instance.uuid.toString(), instance.uuid.toString().uppercase())),
                Uri.parse(uri.toString().replace(instance.uuid.toString(), "%31" + instance.uuid.toString().drop(1))),
                Uri.parse(uri.toString().replace(target, "invalid")),
                Uri.parse(uri.toString().replace(target, target.uppercase())),
                Uri.parse(uri.toString().replace(target, "%" + target.first().code.toString(16) + target.drop(1))),
            )
            for (mutation in mutations) {
                assertNotEquals(uri, mutation)
                receiver.onReceive(context, Intent(intent).setData(mutation))
                assertTrue(manager.commands.isEmpty(), "Unexpected dispatch for $mutation")
            }
        }
        actions().drop(1).forEach { receiver.onReceive(context, shadowOf(it).savedIntent) }
        assertEquals(listOf(Action.Stop(attempt, fromNotification = true), Action.Recover(instance, token)), manager.commands)
    }

    private fun actions(): List<PendingIntent> = listOf(
        StreamingModuleActionReceiver.exitAction(context),
        StreamingModuleActionReceiver.stopAction(context, attempt),
        StreamingModuleActionReceiver.recoveryAction(context, instance, token),
    )

    private sealed interface Action {
        data object Exit : Action
        data class Stop(val attempt: StreamingModule.CaptureAttemptId, val fromNotification: Boolean) : Action
        data class Recover(val instance: StreamingModule.InstanceId, val token: Uuid) : Action
    }

    private class RecordingActionManager : StreamingModuleManager {
        val commands = mutableListOf<Action>()
        var acceptExit = true
        override val modules = emptyList<StreamingModule>()
        override val state = MutableStateFlow<StreamingModuleManager.State>(StreamingModuleManager.State.NoModule)
        override fun exit(): Boolean {
            commands.add(Action.Exit)
            return acceptExit
        }

        override fun requestStreamStop(attempt: StreamingModule.CaptureAttemptId, fromNotification: Boolean) {
            commands.add(Action.Stop(attempt, fromNotification))
        }

        override fun requestRecovery(instanceId: StreamingModule.InstanceId, errorToken: Uuid) {
            commands.add(Action.Recover(instanceId, errorToken))
        }

        override fun enterApp() = error("Unexpected entry")
        override suspend fun openInitialModule(): Boolean = error("Unexpected opening")
        override fun selectModule(moduleId: StreamingModule.Id) = error("Unexpected selection")
        override fun restartModule(expectedInstanceId: StreamingModule.InstanceId) = error("Unexpected restart")

        @Composable
        override fun InstanceContent(
            instanceId: StreamingModule.InstanceId,
            fallback: @Composable () -> Unit,
            layout: @Composable (StreamingModule.Ui) -> Unit,
        ) = error("Unexpected UI")
    }
}
