package io.screenstream.mjpeg

import android.os.PowerManager
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.mjpeg.MjpegCaptureSession.State.Status
import io.screenstream.mjpeg.MjpegCaptureSession.StopReason
import io.screenstream.mjpeg.MjpegEngineState.Phase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowPowerManager
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], shadows = [InertMjpegProjectionShadow::class, FallibleWakeLockShadow::class])
internal class MjpegCaptureWakeLockTest {
    @get:Rule
    val koin = MjpegKoinTestRule()

    @Test
    fun wakeLockTracksConfirmedCaptureAndTheLatestPreference() = withWakeLock(checkBeforeReady = true) { session, engine, probe, _ ->
        session.updateKeepScreenAwake(true)
        val lock = probe.acquired()
        for (phase in listOf(Phase.Reconfiguring, Phase.Suspended)) {
            val problem = if (phase == Phase.Suspended) ScreenCaptureProblem.CaptureUnavailable else null
            engine.publish(MjpegEngineState(phase, problem))
            withTimeout(5.seconds) { session.state.first { it.engineState?.phase == phase } }
            assertTrue(lock.isHeld)
        }
        session.updateKeepScreenAwake(false)
        probe.released()
        assertFalse(lock.isHeld)
        session.updateKeepScreenAwake(true)
        assertTrue(probe.acquired().isHeld)
        session.requestStop(StopReason.User)
        session.updateKeepScreenAwake(true)
        assertCleanStop(session)
        assertFalse(lock.isHeld)
        assertEquals(2, probe.streamingAtAcquire.size)
    }

    @Test
    fun blockedAcquisitionAppliesOnlyTheLatestPreference() = withWakeLock { session, _, probe, _ ->
        probe.holdAcquire = true
        session.updateKeepScreenAwake(true)
        withTimeout(5.seconds) { probe.blocked.await() }
        // Keeping the first request would leave the lock held. Replaying all four would acquire it twice.
        repeat(2) {
            session.updateKeepScreenAwake(true)
            session.updateKeepScreenAwake(false)
        }
        probe.resume.countDown()
        val lock = probe.acquired()
        probe.released()
        assertNull(withTimeoutOrNull(250.milliseconds) { probe.acquisitions.receive() }, "Replayed a superseded enable")
        assertFalse(lock.isHeld)
        session.assertState(Status.Active, streaming = true)
        session.requestStop(StopReason.User)
        assertCleanStop(session)
        assertEquals(1, probe.streamingAtAcquire.size)
        assertEquals(1, probe.releaseCalls.get())
    }

    @Test
    fun cancelledAcquisitionReleasesLateLockBeforeLeavingForeground() = withWakeLock { session, engine, probe, inputs ->
        probe.holdAcquire = true
        session.updateKeepScreenAwake(true)
        withTimeout(5.seconds) { probe.blocked.await() }
        session.requestStop(StopReason.User)
        session.updateKeepScreenAwake(true)
        assertWorkerPending(engine, inputs, session)
        probe.resume.countDown()
        assertCleanStop(session)
        assertEquals(1, probe.streamingAtAcquire.size)
        assertEquals(1, probe.releaseCalls.get())
        assertFalse(probe.acquired().isHeld)
    }

    @Test
    fun acquireFailureDoesNotEndCapture() = withWakeLock { session, _, probe, _ ->
        probe.failAcquire = true
        session.updateKeepScreenAwake(true)
        withTimeout(5.seconds) { probe.acquireFailed.await() }
        session.assertState(Status.Active, streaming = true)
        session.requestStop(StopReason.User)
        assertCleanStop(session)
    }

    @Test
    fun normalReleaseNeedsOneCall() = checkRelease(ReleaseFault.None, calls = 1, held = false)

    @Test
    fun failedHeldCheckIsRetriedBeforeRelease() = checkRelease(ReleaseFault.FirstCheck, calls = 1, held = false)

    @Test
    fun failureBeforeReleaseRetriesOnceAndWaitsForTheRetry() = checkRelease(ReleaseFault.Before, calls = 2, held = false)

    @Test
    fun failureAfterReleaseDoesNotReleaseAgain() = checkRelease(ReleaseFault.After, calls = 1, held = false)

    @Test
    fun persistentReleaseFailureStopsAfterTwoAttempts() = checkRelease(ReleaseFault.Always, calls = 2, held = true)

    private fun checkRelease(fault: ReleaseFault, calls: Int, held: Boolean) = withWakeLock { session, engine, probe, inputs ->
        session.updateKeepScreenAwake(true)
        val lock = probe.acquired()
        assertTrue(lock.isHeld)
        probe.fault = fault
        session.requestStop(StopReason.User)
        if (fault == ReleaseFault.Before) {
            withTimeout(5.seconds) { probe.blocked.await() }
            assertWorkerPending(engine, inputs, session)
            probe.resume.countDown()
        }
        assertCleanStop(session)
        if (fault == ReleaseFault.FirstCheck) assertTrue(probe.checkFailed.isCompleted)
        assertEquals(calls, probe.releaseCalls.get())
        // The shadow models local ownership only, including the case where both releases failed.
        assertEquals(held, lock.isHeld)
    }

    private suspend fun assertWorkerPending(
        engine: ControlledMjpegEngineSession,
        inputs: MjpegCaptureSessionInputs,
        session: MjpegCaptureSession,
    ) {
        withTimeout(5.seconds) { engine.awaitStopped() }
        assertFalse("leave" in inputs.events)
        assertNull(session.state.value.cleanupSucceeded)
    }

    private suspend fun assertCleanStop(session: MjpegCaptureSession) {
        assertTrue(withTimeout(5.seconds) { session.awaitCleanup() })
        session.assertState(Status.Stopped)
    }

    private fun withWakeLock(
        checkBeforeReady: Boolean = false,
        check: suspend (MjpegCaptureSession, ControlledMjpegEngineSession, WakeLockProbe, MjpegCaptureSessionInputs) -> Unit,
    ) = runBlocking {
        val engine = ControlledMjpegEngineSession(holdStart = true)
        lateinit var probe: WakeLockProbe
        var releasesAtForegroundExit: Int? = null
        val inputs = MjpegCaptureSessionInputs(leave = { releasesAtForegroundExit = probe.finishedReleases.get() })
        val owner = SupervisorJob()
        val session = inputs.createSession(CoroutineScope(owner + Dispatchers.Default), { _, _, _ -> engine })
        probe = WakeLockProbe { session.state.value.isStreaming }
        ShadowPowerManager.clearWakeLocks()
        FallibleWakeLockShadow.probe = probe
        session.start()
        try {
            withTimeout(5.seconds) { session.state.first { it.status == Status.Active } }
            if (checkBeforeReady) {
                session.updateKeepScreenAwake(true)
                assertNull(withTimeoutOrNull(250.milliseconds) { probe.acquisitions.receive() }, "Acquired before Ready")
            }
            engine.allowStartToReturn.complete(Unit)
            withTimeout(5.seconds) { session.state.first { it.isStreaming } }
            check(session, engine, probe, inputs)
            assertEquals(setOf(true), probe.streamingAtAcquire.toSet(), "Every acquire must begin during confirmed capture")
            assertEquals(probe.finishedReleases.get(), releasesAtForegroundExit, "Demotion must wait for the wake-lock worker")
        } finally {
            probe.resume.countDown()
            engine.releaseAllGates()
            session.requestStop(StopReason.Shutdown)
            try {
                withTimeout(5.seconds) { owner.cancelAndJoin() }
            } finally {
                FallibleWakeLockShadow.probe = null
                ShadowPowerManager.getLatestWakeLock()?.let { if (it.isHeld) it.release() }
                ShadowPowerManager.clearWakeLocks()
            }
        }
    }
}

internal enum class ReleaseFault { None, FirstCheck, Before, After, Always }

internal class WakeLockProbe(val isStreaming: () -> Boolean) {
    val streamingAtAcquire = CopyOnWriteArrayList<Boolean>()
    val releaseCalls = AtomicInteger()
    val finishedReleases = AtomicInteger()
    val blocked = CompletableDeferred<Unit>()
    val resume = CountDownLatch(1)
    val acquireFailed = CompletableDeferred<Unit>()
    val checkFailed = CompletableDeferred<Unit>()
    val acquisitions = Channel<Unit>(Channel.UNLIMITED)
    val releases = Channel<Unit>(Channel.UNLIMITED)

    @Volatile
    var fault = ReleaseFault.None

    @Volatile
    var failAcquire = false

    @Volatile
    var holdAcquire = false

    fun pause() {
        blocked.complete(Unit)
        check(resume.await(15, TimeUnit.SECONDS))
    }

    suspend fun acquired(): PowerManager.WakeLock {
        withTimeout(5.seconds) { acquisitions.receive() }
        return checkNotNull(ShadowPowerManager.getLatestWakeLock())
    }

    suspend fun released() = withTimeout(5.seconds) { releases.receive() }
}

@Implements(PowerManager.WakeLock::class)
internal class FallibleWakeLockShadow : ShadowPowerManager.ShadowWakeLock() {
    companion object {
        @Volatile
        var probe: WakeLockProbe? = null
    }

    @Implementation
    protected override fun acquire() {
        val current = probe ?: return super.acquire()
        current.streamingAtAcquire += current.isStreaming()
        if (current.failAcquire) {
            current.acquireFailed.complete(Unit)
            error("Acquire failed")
        }
        if (current.holdAcquire) current.pause()
        super.acquire()
        current.acquisitions.trySend(Unit)
    }

    @Implementation
    protected override fun isHeld(): Boolean {
        val current = probe
        if (current?.fault == ReleaseFault.FirstCheck && current.checkFailed.complete(Unit)) error("Held check failed")
        return super.isHeld()
    }

    @Implementation
    protected override fun release(flags: Int) {
        val current = probe ?: return super.release(flags)
        val call = current.releaseCalls.incrementAndGet()
        try {
            when (current.fault) {
                ReleaseFault.Always -> error("Persistent release failure")
                ReleaseFault.Before -> if (call == 1) error("Release failed") else current.pause()
                else -> Unit
            }
            super.release(flags)
            if (current.fault == ReleaseFault.After) error("Release reported a failure after releasing")
            current.releases.trySend(Unit)
        } finally {
            current.finishedReleases.incrementAndGet()
        }
    }
}
