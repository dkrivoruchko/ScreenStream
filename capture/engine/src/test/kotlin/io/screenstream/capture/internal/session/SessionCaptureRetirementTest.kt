package io.screenstream.capture.internal.session

import android.graphics.SurfaceTexture
import android.media.projection.MediaProjection
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.os.Build
import io.mockk.every
import io.mockk.slot
import io.mockk.verify
import io.mockk.verifyOrder
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.internal.capture.CapturePhysicalException
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.TIRAMISU])
@LooperMode(LooperMode.Mode.PAUSED)
internal class SessionCaptureRetirementTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    fun eglInitializationThrowKeepsItsCauseAndPrioritizesUnregisterFailureOverResidue() = runTest {
        val primary = IllegalStateException("EGL initialization threw")
        for (unregisterFailure in listOf(IllegalStateException("Callback unregister failed"), null, primary)) {
            val platform = CapturePlatformFixture()
            // Entry without a return leaves the EGL initialization unproved even when projection cleanup succeeds.
            every { platform.eglPlatform.initialize(any()) } throws primary
            if (unregisterFailure != null) {
                every { platform.projectionPlatform.unregisterCallback(refEq(platform.projection), any()) } throws unregisterFailure
            }
            shutdownHarness(platform).useForShutdownTest { harness ->
                val start = async(start = CoroutineStart.UNDISPATCHED) { runCatching { harness.session.start() } }
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Failed }
                val failure = assertIs<ScreenCaptureException>(start.await().exceptionOrNull())
                assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
                assertSame(primary, failure.cause)
                when {
                    unregisterFailure === primary -> assertTrue(failure.suppressed.isEmpty())
                    unregisterFailure == null -> assertIs<CapturePhysicalException>(failure.suppressed.singleOrNull())
                    else -> assertSame(unregisterFailure, failure.suppressed.singleOrNull())
                }
                assertTrue(primary.suppressed.isEmpty())
                harness.drainAcceptedWork()
                val terminal = assertIs<ScreenCaptureState.Failed>(harness.session.assertPublishedShutdown())
                assertEquals(failure.problem, terminal.problem)
                assertEquals(1, platform.projectionStopReturnCount())
                verify(exactly = 1) { platform.projectionPlatform.unregisterCallback(refEq(platform.projection), any()) }
                verify(exactly = 0) { platform.eglPlatform.releaseDisplayInitialization(any()) }
            }
        }
    }

    @Test
    fun firstAttachFailurePreservesPrimaryAndReportsDisplayReleaseFailure() = runTest {
        val shared = IllegalStateException("Initial attachment and display release failed")
        val failures = listOf(
            IllegalStateException("Initial Surface attachment failed") to IllegalStateException("VirtualDisplay release failed"),
            shared to shared,
            object : RuntimeException("Initial Surface attachment failed", null, false, false) {} to
                    IllegalStateException("VirtualDisplay release failed"),
        )
        for ((attachFailure, releaseFailure) in failures) {
            val platform = CapturePlatformFixture()
            every {
                platform.projectionPlatform.setSurface(refEq(platform.virtualDisplay), refEq(platform.initialSurface))
            } throws attachFailure
            every { platform.projectionPlatform.release(refEq(platform.virtualDisplay)) } throws releaseFailure

            shutdownHarness(platform).useForShutdownTest { harness ->
                val start = async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { harness.session.start(FULL_SIZE_PARAMETERS) }
                }
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Failed }
                val terminal = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
                val failure = assertIs<ScreenCaptureException>(start.await().exceptionOrNull())
                assertSame(ScreenCaptureProblem.InternalFailure, terminal.problem)
                assertSame(terminal.problem, failure.problem)
                assertSame(attachFailure, failure.cause)
                val expectedSuppressed = if (attachFailure === releaseFailure) emptyList() else listOf(releaseFailure)
                assertEquals(expectedSuppressed, failure.suppressed.toList())
                assertTrue(attachFailure.suppressed.isEmpty())

                harness.drainAcceptedWork()
                harness.session.assertPublishedShutdown()
                assertEquals(terminal, harness.session.state.value)
                assertEquals(1, platform.projectionStopCount())
                verifyOrder {
                    platform.projectionPlatform.createVirtualDisplay(refEq(platform.projection), 8, 6, 320)
                    platform.projectionPlatform.setSurface(refEq(platform.virtualDisplay), refEq(platform.initialSurface))
                    platform.projectionPlatform.release(refEq(platform.virtualDisplay))
                }
                verify(exactly = 1) {
                    platform.projectionPlatform.createVirtualDisplay(refEq(platform.projection), any(), any(), any())
                    platform.projectionPlatform.setSurface(refEq(platform.virtualDisplay), refEq(platform.initialSurface))
                    platform.projectionPlatform.release(refEq(platform.virtualDisplay))
                    platform.targetPlatform.clearFrameListener(refEq(platform.initialSurfaceTexture))
                }
                verify(exactly = 0) {
                    platform.projectionPlatform.setSurface(refEq(platform.virtualDisplay), isNull())
                    platform.targetPlatform.releaseSurface(refEq(platform.initialSurface))
                    platform.targetPlatform.releaseSurfaceTexture(refEq(platform.initialSurfaceTexture))
                }
            }
        }
    }

    @Test
    fun registeredProjectionDoubleStopRequestsOneDeferredCaptureRetirement() = runTest {
        val platform = CapturePlatformFixture()
        val parameters = FULL_SIZE_PARAMETERS
        shutdownHarness(platform).useForShutdownTest { harness ->
            startReadySession(harness, parameters)
            val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            harness.drainAcceptedWork()

            val callback = slot<MediaProjection.Callback>()
            verify(exactly = 1) { platform.projectionPlatform.registerCallback(refEq(platform.projection), capture(callback), any()) }

            fun verifyRetirement(expectedCount: Int) {
                verify(exactly = expectedCount) {
                    platform.projectionPlatform.unregisterCallback(refEq(platform.projection), refEq(callback.captured))
                    platform.projectionPlatform.release(refEq(platform.virtualDisplay))
                    platform.targetPlatform.releaseSurface(refEq(platform.initialSurface))
                    platform.targetPlatform.releaseSurfaceTexture(refEq(platform.initialSurfaceTexture))
                }
                assertEquals(expectedCount, platform.projectionStopCount())
                assertEquals(expectedCount, platform.projectionStopReturnCount())
            }

            platform.deliverProjectionStopped()
            platform.deliverProjectionStopped()
            assertEquals(active, harness.session.state.value)

            driveControlOnlyUntilTerminal(harness)
            val stopped = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
            val terminalStats = harness.session.stats.value
            assertSame(ScreenCaptureStopReason.ProjectionStopped, stopped.reason)
            assertEquals(parameters, stopped.requestedParameters)
            assertEquals(active.outputInfo, stopped.lastOutputInfo)
            verifyRetirement(expectedCount = 0)

            harness.drainAcceptedWork()
            verifyRetirement(expectedCount = 1)
            harness.session.assertPublishedShutdown()

            platform.deliverProjectionStopped()
            harness.drainAcceptedWork()
            assertEquals(stopped, harness.session.state.value)
            assertEquals(terminalStats, harness.session.stats.value)
            verifyRetirement(expectedCount = 1)
        }
    }

    @Test
    fun requestStopReturnsBeforeRetiringTheConfirmedReplacement() = runTest {
        val platform = CapturePlatformFixture()
        val parameters = FULL_SIZE_PARAMETERS
        val updated = parameters.copy(outputSize = OutputSize.ScaleFactor(0.5))
        shutdownHarness(platform).useForShutdownTest { harness ->
            startReadySession(harness, parameters)
            assertTrue(harness.session.tryUpdate(updated))
            harness.driveUntil {
                (harness.session.state.value as? ScreenCaptureState.Active)?.outputInfo?.parameters == updated
            }
            harness.drainAcceptedWork()

            val replacementOutput = assertIs<ScreenCaptureState.Active>(harness.session.state.value).outputInfo

            fun verifyReplacementRetired() {
                platform.verifyEglContextAndPbufferRetired()
                assertEquals(1, platform.projectionStopReturnCount())
                verify(exactly = 1) {
                    platform.targetPlatform.releaseSurface(refEq(platform.replacementSurface))
                    platform.projectionPlatform.release(refEq(platform.virtualDisplay))
                    platform.eglPlatform.releaseDisplayInitialization(any())
                }
            }

            harness.session.requestStop()
            verify(exactly = 0) {
                platform.targetPlatform.releaseSurface(refEq(platform.replacementSurface))
                platform.eglPlatform.destroyContext(any(), any())
                platform.eglPlatform.releaseDisplayInitialization(any())
                platform.projectionPlatform.release(any())
            }

            harness.drainAcceptedWork()
            val terminal = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
            assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
            assertEquals(updated, terminal.requestedParameters)
            assertEquals(replacementOutput, terminal.lastOutputInfo)
            verifyReplacementRetired()
            assertEquals(terminal, harness.session.assertPublishedShutdown())
            harness.session.requestStop()
            harness.drainAcceptedWork()
            assertEquals(terminal, harness.session.state.value)
            verifyReplacementRetired()
        }
    }

    @Test
    fun poisonedCaptureReleasesDisplayOnlyWhenExternalSurfaceTextureRetires() = runTest {
        listOf(false, true).forEach { retainSurfaceTexture ->
            val platform = CapturePlatformFixture()
            shutdownHarness(platform).useForShutdownTest { harness ->
                startReadySession(harness, FULL_SIZE_PARAMETERS)
                harness.drainAcceptedWork()
                val texture = slot<SurfaceTexture>()
                val display = slot<EGLDisplay>()
                val context = slot<EGLContext>()
                val pbuffer = slot<EGLSurface>()
                verify(exactly = 1) {
                    platform.targetPlatform.setDefaultBufferSize(capture(texture), 8, 6)
                    platform.eglPlatform.initialize(capture(display))
                }
                verify(exactly = 1) {
                    platform.eglPlatform.makeCurrent(refEq(display.captured), capture(pbuffer), capture(context))
                }
                if (retainSurfaceTexture) {
                    platform.failInitialSurfaceTextureRelease(IllegalStateException("SurfaceTexture retained"))
                }
                val readbackErrorReported = AtomicBoolean()
                platform.runOnceDuringNextReadback {
                    every { platform.glesPlatform.getError() } answers {
                        if (readbackErrorReported.compareAndSet(false, true)) GLES20.GL_INVALID_OPERATION else GLES20.GL_NO_ERROR
                    }
                }
                platform.deliverSourceFrame(17)
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Failed }
                assertTrue(readbackErrorReported.get(), "The readback probe did not receive GL_INVALID_OPERATION")
                val terminal = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
                assertSame(ScreenCaptureProblem.InternalFailure, terminal.problem)
                harness.drainAcceptedWork()
                verify(exactly = 1) {
                    platform.targetPlatform.releaseSurfaceTexture(refEq(texture.captured))
                    platform.eglPlatform.destroyContext(refEq(display.captured), refEq(context.captured))
                    platform.eglPlatform.destroySurface(refEq(display.captured), refEq(pbuffer.captured))
                    platform.eglPlatform.releaseThread()
                }
                assertEquals(terminal, harness.session.assertPublishedShutdown())
                harness.session.requestStop()
                harness.drainAcceptedWork()
                assertEquals(terminal, harness.session.state.value)
                verify(exactly = 1) { platform.targetPlatform.releaseSurfaceTexture(refEq(texture.captured)) }
                if (retainSurfaceTexture) {
                    verify(exactly = 0) { platform.eglPlatform.releaseDisplayInitialization(any()) }
                } else {
                    verify(exactly = 1) { platform.eglPlatform.releaseDisplayInitialization(refEq(display.captured)) }
                    verifyOrder {
                        platform.targetPlatform.releaseSurfaceTexture(refEq(texture.captured))
                        platform.eglPlatform.releaseDisplayInitialization(refEq(display.captured))
                    }
                }
            }
        }
    }
}
