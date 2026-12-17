package io.screenstream.core.manager

import android.content.ComponentName
import androidx.datastore.preferences.preferencesDataStoreFile
import io.screenstream.core.StreamingModuleManager.State
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModule.InstanceId
import io.screenstream.core.settings.StreamingSettingsStore
import io.screenstream.core.settings.readCoreSettings
import io.screenstream.core.settings.seedCoreSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.File
import java.io.IOException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
internal class StreamingModuleSelectionTest : ManagerTestHost() {
    override val seedSelection = false

    @Test
    fun registrationSnapshotsDefinitionsAndRejectsEachConflictIndependently() {
        val source = mutableListOf<StreamingModule>(second, first)
        val catalog = newManager(source).modules
        source.clear()
        assertEquals(listOf(first, second), catalog)
        assertSame(first, catalog.first())
        assertSame(second, catalog.last())
        val separate = second.copy(service = OtherManagerHost::class.java, slot = 401)
        assertEquals(listOf(first, separate), newManager(listOf(separate, first)).modules)
        assertFailsWith<UnsupportedOperationException> { (catalog as MutableList).clear() }
        val nonblank = first.copy(name = " module / encoded ")
        assertEquals(listOf(nonblank), newManager(listOf(nonblank)).modules)
        assertFailsWith<IllegalArgumentException> { newManager(emptyList()) }
        assertFailsWith<IllegalArgumentException> { newManager(listOf(first.copy(name = ""))) }
        assertFailsWith<IllegalArgumentException> { newManager(listOf(first.copy(name = " \t\n"))) }
        assertFailsWith<IllegalArgumentException> { newManager(listOf(first, second.copy(name = first.name))) }
        assertFailsWith<IllegalArgumentException> { newManager(listOf(first, second.copy(priority = first.priority))) }
        assertFailsWith<IllegalArgumentException> { newManager(listOf(first.copy(slot = -1))) }
        assertFailsWith<IllegalArgumentException> { newManager(listOf(first.copy(slot = 0))) }
        assertFailsWith<IllegalArgumentException> { newManager(listOf(first.copy(slot = 1000))) }
        assertFailsWith<IllegalArgumentException> { newManager(listOf(first, second.copy(slot = 401))) }
        assertFailsWith<IllegalArgumentException> { newManager(listOf(first, second.copy(service = OtherManagerHost::class.java))) }
    }

    @Test
    fun onlyInitialOpeningCanClaimNoModuleAndSaveTheDefault() {
        manager.restartModule(InstanceId(first.id))
        manager.selectModule(second.id)
        manager.selectModule(StreamingModule.Id("missing"))
        scheduler.runCurrent()
        assertEquals(State.NoModule, manager.state.value)
        assertTrue(settingsDispatcher.requests.isEmpty())
        assertNull(takeNextStartIntent())

        assertTrue(openInitialModule())
        assertEquals(State.Opening, manager.state.value)
        val controller = deliverSelection()
        assertEquals(first.id, controller.instanceId.moduleId)
        assertEquals(State.Running(controller.instanceId, IDLE), manager.state.value)
        assertEquals(ComponentName(app, first.serviceClass), dispatch.starts.single().component)
        drainSettings()
        assertEquals(StreamingSettingsStore.Data(first.id), saved())

        manager.selectModule(first.id)
        manager.selectModule(StreamingModule.Id("missing"))
        assertFalse(openInitialModule())
        scheduler.runCurrent()
        assertEquals(State.Running(controller.instanceId, IDLE), manager.state.value)
        assertTrue(controller.handle.isAdmitted())
        assertFalse(controller.shutdownRequested.isCompleted)
        assertNull(takeNextStartIntent())
    }

    @Test
    fun restoredDefaultsOfferChoiceEvenWhenDispatchFails() {
        seed("invalid json")
        dispatch.onDispatch = { null }
        assertTrue(openInitialModule())
        scheduler.runCurrent()
        val failed = assertIs<State.Failed>(manager.state.value)
        assertEquals(first.id, failed.instanceId.moduleId)
        assertNull(failed.messageResource)
        assertEquals(1, dispatch.starts.size)
        drainSettings()
        assertEquals(StreamingSettingsStore.Data(first.id), saved())
    }

    @Test
    fun explicitSwitchAfterOpeningOverridesTheSavedChoiceAndPreservesEducation() {
        seed("""{"selectedModuleId":{"value":"second"},"screenCaptureEducationCompleted":true}""")
        assertFalse(openInitialModule())
        val previous = deliverSelection()
        assertEquals(second.id, previous.instanceId.moduleId)
        assertEquals(State.Running(previous.instanceId, IDLE), manager.state.value)
        manager.selectModule(first.id)
        destroyServiceAndReleaseCleanup(previous)
        val current = deliver(awaitStartIntent())
        assertEquals(first.id, current.instanceId.moduleId)
        assertEquals(State.Running(current.instanceId, IDLE), manager.state.value)
        drainSettings()
        assertEquals(StreamingSettingsStore.Data(first.id, screenCaptureEducationCompleted = true), saved())
    }

    @Test
    fun unknownSavedIdUsesHighestPriorityWithoutPromptingOrReplacingIt() {
        seed("""{"selectedModuleId":{"value":"removed"}}""")
        assertFalse(openInitialModule())
        val controller = deliverSelection()
        assertEquals(first.id, controller.instanceId.moduleId)
        assertEquals(State.Running(controller.instanceId, IDLE), manager.state.value)
        drainSettings()
        assertEquals(1, settingsDispatcher.requests.size)
        assertEquals(StreamingModule.Id("removed"), saved().selectedModuleId)
    }

    @Test
    fun stateFlowKeepsItsIdentityAcrossOpeningExitAndEntry() {
        val state = manager.state
        fun checkSnapshot(expected: State) {
            assertSame(state, manager.state)
            assertEquals(expected, state.value)
            assertEquals((expected as? State.Running)?.instanceId, state.value.instanceId)
            assertEquals(expected == State.Closing || expected == State.Closed, state.value.isClosingOrClosed)
        }
        checkSnapshot(State.NoModule)
        assertTrue(openInitialModule())
        checkSnapshot(State.Opening)
        val controller = deliverSelection()
        checkSnapshot(State.Running(controller.instanceId, IDLE))
        assertTrue(manager.exit())
        checkSnapshot(State.Closing)
        destroyServiceAndReleaseCleanup(controller)
        awaitClosed()
        checkSnapshot(State.Closed)
        manager.enterApp()
        checkSnapshot(State.NoModule)
        assertNull(takeNextStartIntent())
    }

    @Test
    fun concurrentReadsClaimOnlyOneOpeningAndExplicitSelectionCannotIntervene() {
        val requests = List(2) { testScope.async { manager.openInitialModule() } }
        scheduler.runCurrent()
        assertEquals(2, settingsDispatcher.requests.size)
        assertTrue(requests.none { it.isCompleted })
        manager.selectModule(second.id)
        assertEquals(State.NoModule, manager.state.value)
        assertNull(takeNextStartIntent())

        val results = requests.map { awaitCheckpoint(it, "opening result", settingsDispatcher::runCurrent) }
        assertEquals(1, results.count { it })
        assertEquals(State.Opening, manager.state.value)
        val controller = deliverSelection()
        assertEquals(first.id, controller.instanceId.moduleId)
        assertEquals(1, dispatch.starts.size)
        assertNull(takeNextStartIntent())
        assertTrue(manager.exit())
        destroyServiceAndReleaseCleanup(controller)
        awaitClosed()
        manager.enterApp()
        assertFalse(openInitialModule())
        assertEquals(first.id, deliverSelection().instanceId.moduleId)
    }

    @Test
    fun cancelledReadCannotDispatchButCancellationAfterClaimDoesNotAbortStartup() {
        val outcome = CompletableDeferred<Result<Boolean>>()
        val waiting = testScope.launch {
            outcome.complete(runCatching { manager.openInitialModule() })
        }
        scheduler.runCurrent()
        assertFalse(settingsDispatcher.requests.single().isCompleted)
        assertFalse(waiting.isCompleted)
        waiting.cancel()
        val cancelled = awaitCheckpoint(outcome, "cancelled opening", settingsDispatcher::runCurrent)
        assertIs<CancellationException>(cancelled.exceptionOrNull())
        assertEquals(State.NoModule, manager.state.value)
        assertNull(takeNextStartIntent())

        val chooserRequested = CompletableDeferred<Boolean>()
        var dispatchedBeforeCancellation = false
        val caller = testScope.launch {
            val result = manager.openInitialModule()
            dispatchedBeforeCancellation = dispatch.starts.isNotEmpty()
            cancel()
            chooserRequested.complete(result)
        }
        assertTrue(awaitCheckpoint(chooserRequested, "retry after cancellation", settingsDispatcher::runCurrent))
        assertTrue(caller.isCancelled)
        assertFalse(dispatchedBeforeCancellation)
        assertEquals(State.Opening, manager.state.value)
        val controller = deliverSelection()
        assertEquals(State.Running(controller.instanceId, IDLE), manager.state.value)
        assertNull(takeNextStartIntent())
    }

    @Test
    fun cancelledCallerCannotClaimRememberedOpening() {
        seed("""{"selectedModuleId":{"value":"second"}}""")
        val original = open()
        assertEquals(second.id, original.instanceId.moduleId)
        assertTrue(manager.exit())
        destroyServiceAndReleaseCleanup(original)
        awaitClosed()
        manager.enterApp()

        val calls = settingsDispatcher.requests.size
        val outcome = CompletableDeferred<Result<Boolean>>()
        testScope.launch {
            cancel()
            outcome.complete(runCatching { manager.openInitialModule() })
        }
        val result = awaitCheckpoint(outcome, "cancelled remembered opening", settingsDispatcher::runCurrent)
        assertIs<CancellationException>(result.exceptionOrNull())
        assertEquals(State.NoModule, manager.state.value)
        assertNull(takeNextStartIntent())
        assertEquals(calls, settingsDispatcher.requests.size)

        assertFalse(openInitialModule())
        assertEquals(calls, settingsDispatcher.requests.size)
        val replacement = deliverSelection()
        assertEquals(second.id, replacement.instanceId.moduleId)
        assertEquals(State.Running(replacement.instanceId, IDLE), manager.state.value)
    }

    @Test
    fun neededReadFailurePropagatesAndAllowsRetry() {
        val failure = IllegalStateException("settings unavailable")
        settingsContext.filesDirFailure = { failure }
        val failed = testScope.async { runCatching { manager.openInitialModule() } }
        val result = awaitCheckpoint(failed, "failed read", settingsDispatcher::runCurrent)
        assertTrue(generateSequence(result.exceptionOrNull()) { it.cause }.any { it === failure })
        assertEquals(State.NoModule, manager.state.value)
        assertNull(takeNextStartIntent())
        settingsContext.filesDirFailure = null
        assertTrue(openInitialModule())
        assertEquals(first.id, deliverSelection().instanceId.moduleId)
    }

    @Test
    fun lateReadCannotReplaceTheWinner() = assertSupersededRead(fail = false, exit = false)

    @Test
    fun lateReadFailureCannotReplaceTheWinner() = assertSupersededRead(fail = true, exit = false)

    @Test
    fun oldReadCannotOpenWhileClosed() = assertSupersededRead(fail = false, exit = true, enter = false, reopen = false)

    @Test
    fun oldReadFailureIsIgnoredWhileClosed() = assertSupersededRead(fail = true, exit = true, enter = false, reopen = false)

    @Test
    fun oldReadCannotClaimFreshEntry() = assertSupersededRead(fail = false, exit = true, reopen = false)

    @Test
    fun oldReadFailureIsIgnoredInFreshEntry() = assertSupersededRead(fail = true, exit = true, reopen = false)

    @Test
    fun oldReadCannotDisplaceReopenedModule() = assertSupersededRead(fail = false, exit = true)

    @Test
    fun oldReadFailureCannotDisplaceReopenedModule() = assertSupersededRead(fail = true, exit = true)

    private fun assertSupersededRead(fail: Boolean, exit: Boolean, enter: Boolean = true, reopen: Boolean = true) {
        val caller = StandardTestDispatcher()
        if (fail) settingsContext.filesDirFailure = { IllegalStateException("old read") }
        val waiting = testScope.async(caller) { manager.openInitialModule() }
        caller.scheduler.runCurrent()
        val read = settingsDispatcher.requests.single()
        awaitResult("old settings snapshot") {
            settingsDispatcher.runCurrent()
            Unit.takeIf { read.isCompleted }
        }
        assertEquals(fail, read.isCancelled)
        assertFalse(waiting.isCompleted)
        assertEquals(State.NoModule, manager.state.value)
        settingsContext.filesDirFailure = null
        if (exit) {
            assertTrue(manager.exit())
            assertEquals(State.Closed, manager.state.value)
            if (enter) {
                manager.enterApp()
                assertEquals(State.NoModule, manager.state.value)
            }
        }
        if (reopen) {
            assertTrue(openInitialModule())
            val controller = deliverSelection()
            assertEquals(State.Running(controller.instanceId, IDLE), manager.state.value)
        }
        val before = manager.state.value
        assertFalse(awaitCheckpoint(waiting, "superseded caller", caller.scheduler::runCurrent))
        assertEquals(before, manager.state.value)
        assertNull(takeNextStartIntent())
        if (!reopen) {
            if (!enter) {
                assertTrue(dispatch.starts.isEmpty())
                manager.enterApp()
                assertEquals(State.NoModule, manager.state.value)
            }
            assertTrue(openInitialModule())
            val controller = deliverSelection()
            assertEquals(first.id, controller.instanceId.moduleId)
            assertEquals(State.Running(controller.instanceId, IDLE), manager.state.value)
        }
    }

    @Test
    fun conditionalInitialSavePreservesTheChoiceMadeAfterTheSnapshot() {
        assertTrue(openInitialModule())
        withManagerPaused("concurrent settings edit") {
            settings.updateData { copy(selectedModuleId = second.id, screenCaptureEducationCompleted = true) }
        }
        assertNull(takeNextStartIntent())
        assertEquals(first.id, deliverSelection().instanceId.moduleId)
        drainSettings()
        assertEquals(StreamingSettingsStore.Data(second.id, true), saved())
    }

    @Test
    fun queuedSavesKeepTheLastSwitchAcrossExitWithoutAnotherRead() {
        val third = Descriptor("third", 1)
        descriptors = listOf(first, second, third)
        seed("""{"screenCaptureEducationCompleted":true}""")
        val file = settingsContext.preferencesDataStoreFile("streaming_settings")
        val original = file.readBytes()
        assertTrue(openInitialModule())
        var current = deliverSelection()
        for (next in listOf(second, third)) {
            manager.selectModule(next.id)
            destroyServiceAndReleaseCleanup(current)
            current = deliver(awaitStartIntent())
            assertEquals(next.id, current.instanceId.moduleId)
        }
        assertContentEquals(original, file.readBytes())
        assertEquals(1, settingsDispatcher.requests.count { !it.isCompleted })
        assertTrue(manager.exit())
        destroyServiceAndReleaseCleanup(current)
        awaitClosed()
        manager.enterApp()
        val calls = settingsDispatcher.requests.size
        assertFalse(openInitialModule())
        assertEquals(calls, settingsDispatcher.requests.size)
        assertEquals(third.id, deliverSelection().instanceId.moduleId)
        drainSettings()
        assertEquals(StreamingSettingsStore.Data(third.id, true), saved())
    }

    @Test
    fun failedSaveLeavesTheInMemoryChoiceAndLaterWritesWork() {
        seed("""{"selectedModuleId":{"value":"first"}}""")
        val file = settingsContext.preferencesDataStoreFile("streaming_settings")
        val original = file.readBytes()
        val scratch = File(file.path + ".tmp").apply { check(mkdir()) }
        val blocker = File(scratch, "blocker").apply { writeText("fault") }
        val firstController = open()
        val before = settingsDispatcher.requests.size
        manager.selectModule(second.id)
        destroyServiceAndReleaseCleanup(firstController)
        val switched = deliver(awaitStartIntent())
        assertEquals(second.id, switched.instanceId.moduleId)
        val failedEdit = settingsDispatcher.requests.drop(before).single()
        var cause: Throwable? = null
        failedEdit.invokeOnCompletion { cause = it }
        drainSettings()
        assertTrue(generateSequence(cause) { it.cause }.any { it is IOException }, "Write failure: $cause")
        assertContentEquals(original, file.readBytes())
        assertEquals(State.Running(switched.instanceId, IDLE), manager.state.value)
        assertTrue(switched.handle.isAdmitted())
        check(blocker.delete())
        check(scratch.delete())

        assertTrue(manager.exit())
        destroyServiceAndReleaseCleanup(switched)
        awaitClosed()
        manager.enterApp()
        assertFalse(openInitialModule())
        val reopened = deliverSelection()
        assertEquals(second.id, reopened.instanceId.moduleId)
        manager.selectModule(first.id)
        destroyServiceAndReleaseCleanup(reopened)
        val back = deliver(awaitStartIntent())
        manager.selectModule(second.id)
        destroyServiceAndReleaseCleanup(back)
        assertEquals(second.id, deliver(awaitStartIntent()).instanceId.moduleId)
        drainSettings()
        assertEquals(second.id, saved().selectedModuleId)
    }

    private fun seed(json: String) = runBlocking { withTimeout(5.seconds) { seedCoreSettings(settingsContext, json) } }

    private fun saved(): StreamingSettingsStore.Data = runBlocking { withTimeout(5.seconds) { readCoreSettings(settingsContext) } }
}
