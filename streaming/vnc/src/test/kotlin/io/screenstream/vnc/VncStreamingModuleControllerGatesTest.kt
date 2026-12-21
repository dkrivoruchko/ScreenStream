package io.screenstream.vnc

import io.screenstream.core.networkaddress.NetworkAddressFilter
import io.screenstream.vnc.settings.PasswordSettings
import io.screenstream.vnc.settings.SecretValue
import io.screenstream.vnc.settings.VncSettings.EditPolicy
import io.screenstream.vnc.ui.UiController.Action
import io.screenstream.vnc.ui.UiController.ListenerStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.io.IOException
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class VncStreamingModuleControllerGatesTest {
    @Test
    fun closingTheLiveEditorDoesNotReleaseStartOrLockSetup() = withVncController { host ->
        val controller = host.controller
        val store = host.store
        val editor = async(start = CoroutineStart.UNDISPATCHED) {
            controller.editLive { copy(behavior = behavior.copy(warnOnViewerDisconnect = false)) }
        }
        val write = store.nextWrite(EditPolicy.LiveOnly)
        editor.cancelAndJoin()
        controller.start()
        host.observations.send(store.saved.copy(name = "Observed during save"))
        val saving = host.state.first { it.settings?.name == "Observed during save" }
        assertTrue(saving.setupEditable)
        assertNull(saving.attempt)
        assertEquals(Action.Start(false), saving.action)

        write.commit()
        val stale = store.collections.receive()
        assertFalse(store.saved.behavior.warnOnViewerDisconnect)
        controller.start()
        val setup = async { controller.editSetup { copy(access = access.copy(blockMinutes = 9)) } }
        store.nextWrite(EditPolicy.All).commit()
        val current = store.collections.receive()
        stale.close()
        assertFalse(setup.isCompleted)
        assertTrue(host.consent.tryReceive().isFailure)
        current.send(store.saved)
        assertTrue(setup.await())
        assertEquals(9, host.state.value.settings?.access?.blockMinutes)
        assertEquals(Action.Start(true), host.state.value.action)
    }

    @Test
    fun startWaitsForBothLiveSavesAndFreshSettings() = withVncController { host ->
        val controller = host.controller
        val store = host.store
        val first = async(start = CoroutineStart.UNDISPATCHED) { controller.editLive { copy(name = "First") } }
        val pending = store.nextWrite(EditPolicy.LiveOnly)
        val second = async(start = CoroutineStart.UNDISPATCHED) { controller.editLive { copy(name = name + " and second") } }
        pending.commit()
        assertTrue(first.await())
        val next = store.nextWrite(EditPolicy.LiveOnly)
        controller.start()
        host.observations.send(store.saved)
        val partial = host.state.first { it.settings?.name == "First" }
        assertNull(partial.attempt)
        assertEquals(Action.Start(false), partial.action)
        next.commit()
        assertTrue(second.await())
        val fresh = store.collections.receive()
        controller.start()
        fresh.send(store.saved)
        val ready = host.state.first { it.settings?.name == "First and second" }
        assertNull(ready.attempt)
        host.awaitReady()
        val request = host.startCapture()
        controller.stop(request.attempt)
        host.awaitReady()
    }

    @Test
    fun failedLiveSaveRestoresStartAfterReadingUnchangedSettings() = withVncController { host ->
        val before = host.store.saved
        val save = async { host.controller.editLive { copy(name = "Unsaved") } }
        host.store.nextWrite(EditPolicy.LiveOnly).fail(IOException("Live save failed"))
        assertFalse(save.await())
        val fresh = host.store.collections.receive()
        assertEquals(Action.Start(false), host.state.value.action)
        fresh.send(host.store.saved)
        assertEquals(before, host.awaitReady().settings)
    }

    @Test
    fun failedSetupAndLiveSavesAllowRetry() = withVncController { host ->
        val store = host.store
        suspend fun save(policy: EditPolicy, error: Throwable?) {
            val result = async {
                if (policy == EditPolicy.All) host.controller.editSetup { copy(name = "Setup") }
                else host.controller.editLive { copy(name = "Live") }
            }
            val write = store.nextWrite(policy)
            if (error == null) write.commit() else write.fail(error)
            store.collections.receive().send(store.saved)
            assertEquals(error == null, result.await())
            host.awaitReady()
        }

        val before = store.saved
        save(EditPolicy.LiveOnly, IllegalStateException("Setup locked"))
        save(EditPolicy.LiveOnly, CancellationException())
        save(EditPolicy.All, IOException("Setup save failed"))
        assertEquals(before, host.state.value.settings)
        save(EditPolicy.All, null)
        assertEquals("Setup", host.state.value.settings?.name)
        save(EditPolicy.LiveOnly, null)
        assertEquals("Live", host.state.value.settings?.name)
    }

    @Test
    fun losingAdmissionDuringAFailedSaveDoesNotCommitChanges() = withVncController { host ->
        val before = host.store.saved
        val result = async { host.controller.editLive { copy(name = "Unsaved") } }
        val write = host.store.nextWrite(EditPolicy.LiveOnly)
        host.manager.admitted = false
        write.fail(IOException())
        // Shutdown can cancel the editor before the storage coroutine completes its result.
        result.join()
        if (!result.isCancelled) assertFalse(result.await())
        assertEquals(before, host.store.saved)
    }

    @Test
    fun cancelledSetupSaveKeepsTheLockUntilTheCommittedPasswordIsApplied() = withVncController { host ->
        val controller = host.controller
        val previous = host.store.saved.access.active
        val replacement = PasswordSettings(permanent = true, password = SecretValue("Change42"))
        val save = async { controller.editSetup { copy(access = access.copy(vncAuth = replacement)) } }
        host.store.nextWrite(EditPolicy.All).commit(cancelAfterCommit = true)
        val fresh = host.store.collections.receive()
        assertFalse(controller.editSetup { copy(name = "Conflict") })
        assertFalse(save.isCompleted)
        assertFalse(host.state.value.setupEditable)
        assertEquals(previous, host.state.value.settings?.access?.active)
        fresh.send(host.store.saved)

        assertFalse(save.await())
        val applied = host.state.value
        assertTrue(applied.setupEditable)
        assertEquals(replacement, applied.settings?.access?.active)
        assertEquals(ListenerStatus.Listening, applied.addresses.single().status)
        assertEquals(Action.Start(true), applied.action)
    }

    @Test
    fun setupChangesTakeEffectOnlyAfterCaptureCleanup() = withVncController { host ->
        val (request, engine) = host.startStream()
        val current = host.store.saved
        host.controller.stop(request.attempt)
        assertEquals(request.attempt to false, host.notifications.receive())
        val port = ServerSocket(0, 1, host.ip).use { it.localPort }
        val updated = current.copy(
            name = "Live change",
            network = current.network.copy(port = port),
            access = current.access.copy(blockMinutes = 9),
        )
        host.observations.send(updated)
        val stopping = host.state.first { it.settings?.name == updated.name }
        assertEquals(current.copy(name = updated.name), stopping.settings)
        assertEquals(current.network.port, stopping.addresses.single().port)
        assertEquals(request.attempt, stopping.attempt)
        assertFalse(stopping.setupEditable)

        engine.finish()
        val ready = host.awaitReady()
        assertEquals(updated, ready.settings)
        assertEquals(port, ready.addresses.single().port)
        assertEquals(ListenerStatus.Listening, ready.addresses.single().status)
    }

    @Test
    fun consentSeesTheSetupLockAndAnOldNotificationCannotStopANewAttempt() = withVncController { host ->
        val controller = host.controller
        val first = host.startCapture()
        assertEquals(first.attempt, first.published.attempt)
        assertFalse(first.published.setupEditable)
        assertFalse(controller.editSetup { copy(name = "Rejected") })
        assertFalse(controller.regenerateCertificate())
        controller.requestStreamStop(first.attempt, fromNotification = true)
        host.awaitReady()
        assertTrue(first.job.isCancelled)

        val second = host.startCapture()
        assertNotEquals(first.attempt, second.attempt)
        controller.requestStreamStop(first.attempt, fromNotification = true)
        // A later event in the same queue proves the old Stop was handled.
        host.observations.send(host.store.saved.copy(name = "Still waiting"))
        val pending = host.state.first { it.settings?.name == "Still waiting" }
        assertEquals(second.attempt, pending.attempt)
        assertTrue(second.job.isActive)
        controller.stop(second.attempt)
        host.awaitReady()
        assertTrue(second.job.isCancelled)
    }

    @Test
    fun filteringOutTheLastAddressExpiresPendingConsentEvenDuringSleep() = withVncController { host ->
        val request = host.startCapture()
        val saved = host.store.saved
        val filter = NetworkAddressFilter()
        val filtered = saved.copy(network = saved.network.copy(filter = filter))
        host.observations.send(filtered)
        val lost = host.state.first { !it.discovering && it.addresses.isEmpty() && it.attempt == request.attempt }
        assertNull(lost.stopSeconds)
        assertTrue(request.job.isActive)
        ShadowSystemClock.simulateDeepSleep(60.seconds.toJavaDuration())
        host.observations.send(filtered.copy(name = "After sleep"))
        host.state.first { it.attempt == null && it.action == Action.Start(false) }
        assertTrue(request.job.isCancelled)
        host.observations.send(saved)
        host.awaitReady()
        assertEquals(listOf(saved.network.filter), host.initialFilters.toList())
        assertEquals(listOf(filter, saved.network.filter), host.monitor.filters.toList())
        assertTrue(host.consent.tryReceive().isFailure)
    }
}
