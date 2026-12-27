package io.screenstream.vnc

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.screenstream.vnc.VncCaptureAttempt.Failure
import io.screenstream.vnc.settings.StreamBehaviorSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
@SuppressLint("UnspecifiedRegisterReceiverFlag", "WakelockTimeout") // All receiver and wake lock calls are mocked.
internal class VncCapturePowerTest {
    @Test
    fun screenAlreadyOffPreventsConsent() = withCaptureAttempt(
        context = mockk(),
        behavior = StreamBehaviorSettings(stopOnScreenOff = true),
    ) {
        val power = powerManager()
        every { power.isInteractive } returns false
        attempt.start()

        assertCleanup()
        assertFalse(foreground.isCompleted)
        verify(exactly = 0) { context.registerReceiver(any(), any<IntentFilter>()) }
    }

    @Test
    fun screenOffDuringRegistrationCancelsConsentWithoutWaitingForABroadcast() = withCaptureAttempt(context = mockk()) {
        val power = powerManager()
        var interactive = true
        every { power.isInteractive } answers { interactive }
        val receiver = slot<BroadcastReceiver>()
        every { context.registerReceiver(capture(receiver), any<IntentFilter>()) } answers {
            interactive = false
            null
        }
        every { context.unregisterReceiver(any()) } returns Unit

        awaitConsent()
        monitorScreen(true)
        assertCleanup()
        verify(exactly = 1) { context.unregisterReceiver(receiver.captured) }
        assertTrue(owner.isCancelled)
        assertFalse(creationEntered.isCompleted)
    }

    @Test
    fun disablingScreenOffIgnoresLateBroadcastsAndReenablingInstallsANewReceiver() = withCaptureAttempt(context = mockk()) {
        powerManager()
        val registered = Channel<BroadcastReceiver>(Channel.UNLIMITED)
        val removed = Channel<BroadcastReceiver>(Channel.UNLIMITED)
        every { context.registerReceiver(any(), any<IntentFilter>()) } answers {
            check(secondArg<IntentFilter>().hasAction(Intent.ACTION_SCREEN_OFF))
            registered.trySend(firstArg()).getOrThrow()
            null
        }
        every { context.unregisterReceiver(any()) } answers { removed.trySend(firstArg()).getOrThrow() }

        awaitConsent()
        monitorScreen(true)
        val stale = registered.receive()
        monitorScreen(false)
        stale.onReceive(context, Intent(Intent.ACTION_SCREEN_OFF))
        assertSame(stale, removed.receive())
        assertFalse(attempt.stopping)

        monitorScreen(true)
        val current = registered.receive()
        assertNotSame(stale, current)
        current.onReceive(context, Intent(Intent.ACTION_SCREEN_OFF))
        assertCleanup()
        assertSame(current, removed.receive())
        assertFalse(creationEntered.isCompleted)
    }

    @Test
    fun failedRegistrationRemovesTheRetainedReceiverOnce() =
        checkRegistrationRollback(unregisterFailure = null, cleanupSucceeded = true)

    @Test
    fun missingReceiverAfterFailedRegistrationDoesNotPreventForegroundRelease() =
        checkRegistrationRollback(IllegalArgumentException("Receiver not registered"), cleanupSucceeded = true)

    @Test
    fun failedRegistrationRollbackKeepsForeground() =
        checkRegistrationRollback(IllegalStateException("Unregister failed"), cleanupSucceeded = false)

    private fun checkRegistrationRollback(unregisterFailure: RuntimeException?, cleanupSucceeded: Boolean) = withCaptureAttempt(context = mockk()) {
        powerManager()
        val receiver = slot<BroadcastReceiver>()
        val removed = slot<BroadcastReceiver>()
        every { context.registerReceiver(capture(receiver), any<IntentFilter>()) } throws SecurityException("Registration failed")
        every { context.unregisterReceiver(capture(removed)) } answers {
            if (unregisterFailure != null) throw unregisterFailure
        }
        assertTrue(awaitConsent().invoke())
        monitorScreen(true)

        assertCleanup(Failure.Generic, succeeded = cleanupSucceeded)
        assertSame(receiver.captured, removed.captured)
        verify(exactly = 1) { context.unregisterReceiver(any()) }
        assertFalse(creationEntered.isCompleted)
    }

    @Test
    fun failedLiveUnregistrationStopsCaptureAndKeepsForeground() = withCaptureAttempt(context = mockk()) {
        powerManager()
        val registered = CompletableDeferred<BroadcastReceiver>()
        every { context.registerReceiver(any(), any<IntentFilter>()) } answers {
            registered.complete(firstArg())
            null
        }
        every { context.unregisterReceiver(any()) } throws IllegalStateException("Unregister failed")

        assertTrue(awaitConsent().invoke())
        monitorScreen(true)
        val receiver = registered.await()
        monitorScreen(false)

        assertCleanup(succeeded = false)
        verify { context.unregisterReceiver(receiver) }
        assertTrue(owner.isCancelled)
    }

    @Test
    fun stoppingCaptureReleasesTheWakeLockBeforeLeavingForeground() = withCaptureSession {
        val lock = wakeLock()
        val acquired = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        every { lock.isHeld } answers { acquired.isCompleted && !released.isCompleted }
        every { lock.acquire() } answers { acquired.complete(Unit) }
        every { lock.release() } answers {
            events.add("release")
            released.complete(Unit)
        }
        startStreaming()
        keepAwake()
        acquired.await()
        attempt.requestStop()
        released.await()
        assertFalse("leave" in events)

        finishShutdown()
        assertCleanup()
        assertTrue(events.indexOf("release") < events.indexOf("leave"))
        verify(exactly = 1) { lock.release() }
    }

    @Test
    fun failedWakeLockAcquisitionDoesNotEndCapture() = withCaptureSession {
        val lock = wakeLock()
        val tried = CompletableDeferred<Unit>()
        val update = CompletableDeferred<Unit>()
        every { engine.tryUpdate(any()) } answers { update.complete(Unit) }
        every { lock.isHeld } returns false
        every { lock.acquire() } answers {
            tried.complete(Unit)
            throw SecurityException("Wake lock denied")
        }
        startStreaming()
        keepAwake()
        tried.await()
        attempt.update(settings.copy(image = settings.image.copy(scalePercent = 75.0)))
        update.await()
        assertTrue(attempt.streaming)

        attempt.requestStop(byUser = true)
        finishShutdown()
        assertCleanup()
        assertEquals("save", events.last())
        verify(exactly = 0) { lock.release() }
    }

    @Test
    fun wakeLockReleaseIsRetriedBeforeForegroundIsReleased() = checkReleaseRetry(retrySucceeds = true)

    @Test
    fun repeatedWakeLockReleaseFailureKeepsForeground() = checkReleaseRetry(retrySucceeds = false)

    private fun checkReleaseRetry(retrySucceeds: Boolean) = withCaptureSession {
        val lock = wakeLock()
        val acquired = CompletableDeferred<Unit>()
        every { lock.isHeld } answers { acquired.isCompleted }
        every { lock.acquire() } answers { acquired.complete(Unit) }
        var releases = 0
        every { lock.release() } answers {
            if (++releases == 1 || !retrySucceeds) error("Release failed")
            events.add("released")
        }

        startStreaming()
        keepAwake()
        acquired.await()
        attempt.requestStop()
        finishShutdown()

        assertCleanup(succeeded = retrySucceeds)
        verify(exactly = 2) { lock.release() }
        if (retrySucceeds) assertTrue(events.indexOf("released") in 0 until events.indexOf("leave"))
    }

    private fun VncCaptureAttemptFixture.monitorScreen(enabled: Boolean) {
        attempt.update(settings.copy(behavior = settings.behavior.copy(stopOnScreenOff = enabled)))
    }

    private fun VncCaptureAttemptFixture.keepAwake() {
        attempt.update(settings.copy(behavior = settings.behavior.copy(keepScreenAwake = true)))
    }

    private fun VncCaptureAttemptFixture.powerManager(): PowerManager {
        val power = mockk<PowerManager>()
        every { service.getSystemService(PowerManager::class.java) } returns power
        every { power.isInteractive } returns true
        return power
    }

    private fun VncCaptureAttemptFixture.wakeLock(): PowerManager.WakeLock {
        val power = powerManager()
        val lock = mockk<PowerManager.WakeLock>()
        every { power.newWakeLock(any(), any()) } returns lock
        every { lock.setReferenceCounted(false) } returns Unit
        return lock
    }
}
