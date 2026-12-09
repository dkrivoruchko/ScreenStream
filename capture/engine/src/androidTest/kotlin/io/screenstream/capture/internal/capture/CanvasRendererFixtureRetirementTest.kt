package io.screenstream.capture.internal.capture

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.view.Surface
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Interrupts the waiter with a real context current or after a completed native readback. */
@RunWith(AndroidJUnit4::class)
internal class CanvasRendererFixtureRetirementTest {
    @Test
    fun interruptedSetupRetiresALateSuccess() {
        interruptSetup(setupFailure = null)
    }

    @Test
    fun interruptedSetupRollsBackALateFailureAndPreservesItsCause() {
        interruptSetup(IllegalStateException("EGL setup failed after binding"))
    }

    private fun interruptSetup(setupFailure: Exception?) {
        val gate = CaptureThreadGate()
        val egl = RetirementEglPlatform(afterBind = {
            // EGL is current, but the fixture cannot publish the setup outcome before this gate returns.
            gate.pause()
            setupFailure?.let { throw it }
        })
        val caseName = if (setupFailure == null) "late-setup-success" else "late-setup-failure"
        val target = RetirementTargetPlatform()
        val fixture = CanvasRendererFixture(eglPlatform = egl, targetPlatform = target)
        val interruption = interruptRenderAndClose(fixture, gate, identityPixelCase(caseName))

        egl.assertReleased(caseName)
        if (setupFailure == null) {
            target.assertReleased(caseName)
            assertTrue(interruption.suppressed.isEmpty(), caseName)
        } else {
            target.assertNotCreated(caseName)
            assertSame(setupFailure, interruption.suppressed.single())
            assertTrue(setupFailure.suppressed.isEmpty(), "$caseName: rollback added a failure")
        }
    }

    @Test
    fun interruptedCleanupDrainsDisposalAfterShutdownRequest() {
        interruptDisposal(releaseFailure = null)
    }

    @Test
    fun interruptedCleanupReportsTheLateThreadReleaseFailure() {
        interruptDisposal(IllegalStateException("EGL thread retirement failed"))
    }

    private fun interruptDisposal(releaseFailure: Exception?) {
        val gate = CaptureThreadGate()
        val egl = RetirementEglPlatform(releaseFailure = releaseFailure)
        val target = RetirementTargetPlatform(afterListenerClear = gate::pause)
        val fixture = CanvasRendererFixture(eglPlatform = egl, targetPlatform = target)
        val renderCase = identityPixelCase("late-disposal")
        var filledRead: CanvasRendererFixture.Readback? = null
        val interruption = interruptRenderAndClose(fixture, gate, renderCase, releaseFailure) { filledRead = it }

        assertReadbackPixels(renderCase, RawPixelOracle.expected(renderCase.oracleInput), assertNotNull(filledRead))
        egl.assertReleased(renderCase.oracleInput.name)
        target.assertReleased(renderCase.oracleInput.name)
        assertTrue(interruption.suppressed.isEmpty())
    }

    private fun interruptRenderAndClose(
        fixture: CanvasRendererFixture,
        gate: CaptureThreadGate,
        renderCase: RawPixelCase,
        expectedReleaseFailure: Exception? = null,
        onReadback: (CanvasRendererFixture.Readback) -> Unit = {},
    ): InterruptedException {
        data class RenderOutcome(val renderFailure: Throwable?, val shutdownRequestFailure: Throwable?)

        val caseName = renderCase.oracleInput.name
        val renderResult = FutureTask {
            val shutdownRequestFailure: Throwable?
            val renderFailure = try {
                runCatching {
                    fixture.render(resolvePixelPlan(renderCase), renderCase.oracleInput.targetImage, caseName, onReadback = onReadback)
                }.exceptionOrNull()
            } finally {
                // Post behind render teardown even when the coordinator cannot wait for the caller.
                shutdownRequestFailure = runCatching { fixture.requestClose() }.exceptionOrNull()
            }
            RenderOutcome(renderFailure, shutdownRequestFailure)
        }
        val caller = Thread(renderResult, "raw-pixel-render-caller")
        var callerStarted = false
        var renderOutcome: RenderOutcome? = null
        var primary: Throwable? = null
        var coordinatorInterrupted = false
        val cleanupFailure: Throwable?
        fun recordFailure(failure: Throwable) {
            val previous = primary
            if (previous == null) {
                primary = failure
            } else if (previous !== failure) {
                previous.addSuppressed(failure)
            }
        }

        fun recordCoordinatorWaitFailure(failure: Throwable) {
            if (failure is InterruptedException) coordinatorInterrupted = true
            recordFailure(failure)
        }

        try {
            caller.start()
            callerStarted = true
            gate.awaitEntry()
            caller.interrupt()
            // The caller attempts to post shutdown before publishing this result. Once the gate is released,
            // any accepted listener fence can enqueue its disposal turn.
            val outcome = renderResult.get(GATE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
            renderOutcome = outcome
            val failure = outcome.renderFailure
            if (failure !is InterruptedException) {
                recordFailure(AssertionError("Expected a render wait interruption, got $failure", failure))
            }
            outcome.shutdownRequestFailure?.let(::recordFailure)
        } catch (failure: Throwable) {
            recordCoordinatorWaitFailure(failure)
        } finally {
            gate.release()
            runCatching {
                caller.join(GATE_TIMEOUT_MILLIS)
                check(!caller.isAlive) { "$caseName render caller did not settle" }
            }.onFailure(::recordCoordinatorWaitFailure)
            cleanupFailure = runCatching {
                if (callerStarted) fixture.awaitClosed() else fixture.close()
            }.exceptionOrNull()
            if (cleanupFailure is InterruptedException) {
                recordCoordinatorWaitFailure(cleanupFailure)
                // Complete the join even if the coordinator was interrupted while shutdown was draining.
                Thread.interrupted()
                runCatching { fixture.awaitClosed() }.onFailure(::recordCoordinatorWaitFailure)
            }
        }
        if (renderOutcome == null && renderResult.isDone) {
            val outcome = runCatching { renderResult.get() }.onFailure(::recordCoordinatorWaitFailure).getOrNull()
            outcome?.renderFailure?.let(::recordFailure)
            outcome?.shutdownRequestFailure?.let(::recordFailure)
        }
        val renderFailure = renderOutcome?.renderFailure
        if (primary != null) {
            cleanupFailure?.let(::recordFailure)
            if (renderFailure is InterruptedException && renderFailure.suppressed.isNotEmpty()) {
                recordFailure(renderFailure)
            }
        }
        if (coordinatorInterrupted) Thread.currentThread().interrupt()
        primary?.let { throw it }
        // Only the pending cleanup report, claimed after join, can carry the injected release failure.
        // Propagate any other failure (including a join timeout) before reading capture-thread state.
        if (expectedReleaseFailure == null) {
            cleanupFailure?.let { throw it }
        } else {
            assertNotNull(cleanupFailure, "$caseName: missing injected thread-release failure")
            if (cleanupFailure !is AssertionError || cleanupFailure.suppressed.singleOrNull() !== expectedReleaseFailure) {
                throw cleanupFailure
            }
        }
        return assertIs<InterruptedException>(renderFailure, "$caseName: expected the render caller to be interrupted")
    }

    private class CaptureThreadGate {
        private val entered = CountDownLatch(1)
        private val released = CountDownLatch(1)

        fun pause() {
            entered.countDown()
            check(released.await(2 * GATE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) { "Capture gate was never released" }
        }

        fun awaitEntry() {
            assertTrue(entered.await(GATE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS), "Capture gate was not reached")
        }

        fun release() {
            released.countDown()
        }
    }

    private class RetirementTargetPlatform(
        private val afterListenerClear: () -> Unit = {},
    ) : TargetPlatform by AndroidTargetPlatform {
        private enum class Release { Listener, Surface, SurfaceTexture }

        private var texture: SurfaceTexture? = null
        private var surface: Surface? = null
        private val completed = mutableListOf<Pair<Release, Any>>()

        override fun createSurfaceTexture(oesTextureName: Int): SurfaceTexture {
            check(texture == null) { "A SurfaceTexture was already acquired" }
            return AndroidTargetPlatform.createSurfaceTexture(oesTextureName).also { texture = it }
        }

        override fun createSurface(surfaceTexture: SurfaceTexture): Surface {
            check(surface == null) { "A Surface was already acquired" }
            return AndroidTargetPlatform.createSurface(surfaceTexture).also { surface = it }
        }

        override fun clearFrameListener(surfaceTexture: SurfaceTexture) {
            AndroidTargetPlatform.clearFrameListener(surfaceTexture)
            completed += Release.Listener to surfaceTexture
            afterListenerClear()
        }

        override fun releaseSurface(surface: Surface) {
            AndroidTargetPlatform.releaseSurface(surface)
            completed += Release.Surface to surface
        }

        override fun releaseSurfaceTexture(surfaceTexture: SurfaceTexture) {
            AndroidTargetPlatform.releaseSurfaceTexture(surfaceTexture)
            completed += Release.SurfaceTexture to surfaceTexture
        }

        fun assertNotCreated(caseName: String) {
            assertNull(texture, caseName)
            assertNull(surface, caseName)
            assertTrue(completed.isEmpty(), caseName)
        }

        fun assertReleased(caseName: String) {
            val acquiredTexture = assertNotNull(texture, caseName)
            val acquiredSurface = assertNotNull(surface, caseName)
            assertEquals(listOf(Release.Listener, Release.Surface, Release.SurfaceTexture), completed.map { it.first }, caseName)
            assertSame(acquiredTexture, completed[0].second, "$caseName: listener clear")
            assertSame(acquiredSurface, completed[1].second, "$caseName: Surface release")
            assertSame(acquiredTexture, completed[2].second, "$caseName: SurfaceTexture release")
        }
    }

    private class RetirementEglPlatform(
        private val afterBind: () -> Unit = {},
        private val releaseFailure: Exception? = null,
    ) : EglPlatform by AndroidEglPlatform {
        private var setupBound = false
        private var contextRetired = false
        private var pbufferRetired = false
        private var displayReleased = false
        private var threadReleased = false

        fun assertReleased(caseName: String) {
            assertTrue(contextRetired, "$caseName: EGL context destruction did not succeed")
            assertTrue(pbufferRetired, "$caseName: EGL pbuffer destruction did not succeed")
            assertTrue(displayReleased, "$caseName: EGL display release did not succeed")
            assertTrue(threadReleased, "$caseName: native EGL thread release did not succeed")
        }

        override fun makeCurrent(display: EGLDisplay, surface: EGLSurface, context: EGLContext): Boolean {
            val success = AndroidEglPlatform.makeCurrent(display, surface, context)
            if (success && context !== EGL14.EGL_NO_CONTEXT && !setupBound) {
                setupBound = true
                afterBind()
            }
            return success
        }

        override fun destroyContext(display: EGLDisplay, context: EGLContext): Boolean =
            AndroidEglPlatform.destroyContext(display, context).also { contextRetired = it }

        override fun destroySurface(display: EGLDisplay, surface: EGLSurface): Boolean =
            AndroidEglPlatform.destroySurface(display, surface).also { pbufferRetired = it }

        override fun releaseDisplayInitialization(display: EGLDisplay): Boolean =
            AndroidEglPlatform.releaseDisplayInitialization(display).also { displayReleased = it }

        override fun releaseThread(): Boolean {
            val released = AndroidEglPlatform.releaseThread()
            threadReleased = released
            // Fault the reported outcome after the native thread resources have actually been released.
            if (released && releaseFailure != null) throw releaseFailure
            return released
        }
    }

    private companion object {
        private const val GATE_TIMEOUT_MILLIS = 10_000L
    }
}
