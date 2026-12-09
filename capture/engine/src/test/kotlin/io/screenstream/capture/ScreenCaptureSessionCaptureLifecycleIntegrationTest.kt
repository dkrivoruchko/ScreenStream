package io.screenstream.capture

import android.graphics.SurfaceTexture
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.opengl.EGL14
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.mockk.verifyOrder
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.internal.capture.CaptureApplyResult
import io.screenstream.capture.internal.capture.CaptureOpenResult
import io.screenstream.capture.internal.capture.CapturePhysicalException
import io.screenstream.capture.internal.capture.CapturePlan
import io.screenstream.capture.internal.capture.CaptureProjectionIdentity
import io.screenstream.capture.internal.capture.CaptureSourceIdentity
import io.screenstream.capture.internal.capture.CaptureTargetMode
import io.screenstream.capture.internal.capture.ProjectionStopCompletion
import io.screenstream.capture.internal.capture.SessionCaptureFactPort
import io.screenstream.capture.internal.capture.SessionCaptureOwner
import io.screenstream.capture.internal.runtime.HandlerTaskPoster
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.CapturePlatformFixture
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.drainAcceptedSessionWork
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.requestStopAndDrainSession
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.startActiveSession
import io.screenstream.capture.testutil.SessionHarness
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Exercises the Capture owner directly and through the Coordinator. Resource retirement is checked with exact
 * projection, display, and graphics calls on the fixture. Terminal State supplies separate logical evidence.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.TIRAMISU])
@LooperMode(LooperMode.Mode.PAUSED)
internal class ScreenCaptureSessionCaptureLifecycleIntegrationTest {
    private var savedNoDisplay: EGLDisplay? = null
    private var savedNoContext: EGLContext? = null
    private var savedNoSurface: EGLSurface? = null

    @BeforeTest
    fun installOpaqueEglSentinels() {
        savedNoDisplay = EGL14.EGL_NO_DISPLAY
        savedNoContext = EGL14.EGL_NO_CONTEXT
        savedNoSurface = EGL14.EGL_NO_SURFACE
        EGL14.EGL_NO_DISPLAY = mockk()
        EGL14.EGL_NO_CONTEXT = mockk()
        EGL14.EGL_NO_SURFACE = mockk()
    }

    @AfterTest
    fun restoreOpaqueEglSentinels() {
        EGL14.EGL_NO_DISPLAY = savedNoDisplay
        EGL14.EGL_NO_CONTEXT = savedNoContext
        EGL14.EGL_NO_SURFACE = savedNoSurface
    }

    // Verification: CAP-01
    @Test
    fun nullVirtualDisplayPreservesRootProblemOnlyWhenRetirementIsProvedClean() {
        val cases = listOf(
            NullDisplayCase(
                name = "clean retirement",
                callbackUnregisterFailure = null,
                expectedProblem = ScreenCaptureProblem.CaptureUnavailable,
            ),
            NullDisplayCase(
                name = "unproved projection retirement",
                callbackUnregisterFailure = IllegalStateException("Injected callback unregister failure"),
                expectedProblem = ScreenCaptureProblem.InternalFailure,
            ),
        )

        cases.forEach { case ->
            val platform = CapturePlatformFixture()
            every {
                platform.projectionPlatform.createVirtualDisplay(
                    refEq(platform.projection),
                    any(),
                    any(),
                    any(),
                )
            } returns null
            every {
                platform.projectionPlatform.unregisterCallback(refEq(platform.projection), any())
            } just Runs
            every { platform.projectionPlatform.stop(refEq(platform.projection)) } just Runs
            // The injected failure comes from callback unregistration. Projection stop still returns normally.
            case.callbackUnregisterFailure?.let { failure ->
                every {
                    platform.projectionPlatform.unregisterCallback(refEq(platform.projection), any())
                } throws failure
            }

            val captureHandler = Handler(Looper.getMainLooper())
            val projectionCallbackHandler = Handler(Looper.getMainLooper())
            val captureThread = mockk<HandlerThread>()
            every { captureThread.quitSafely() } returns true
            val poster = CaptureOnlyTaskPoster(captureHandler)
            val facts = RecordingCaptureFacts()
            val owner = SessionCaptureOwner(
                captureThread = captureThread,
                captureHandler = captureHandler,
                projectionCallbackHandler = projectionCallbackHandler,
                handlerTaskPoster = poster,
                factPort = facts,
                readbackClock = { 0L },
                platformSdkInt = Build.VERSION_CODES.TIRAMISU,
                projectionPlatform = platform.projectionPlatform,
                eglPlatform = platform.eglPlatform,
                glesPlatform = platform.glesPlatform,
                targetPlatform = platform.targetPlatform,
                projectionStopCompletion = ProjectionStopCompletion(),
            )

            owner.adoptProjection(platform.projection)
            assertSame(SessionCaptureOwner.PostResult.Accepted, owner.postOpen(capturePlan()))
            check(poster.enterNext()) { "Capture Open did not enter" }
            val failed = assertIs<CaptureOpenResult.Failed>(facts.openResult, case.name)

            assertSame(case.expectedProblem, failed.problem, case.name)
            assertIs<CapturePhysicalException>(failed.cause, case.name)
            assertContains(failed.cause.message.orEmpty(), "returned null", message = case.name)
            assertSame(case.callbackUnregisterFailure, failed.retirementFailure, case.name)
            val callback = slot<MediaProjection.Callback>()
            val display = slot<EGLDisplay>()
            val context = slot<EGLContext>()
            val pbuffer = slot<EGLSurface>()
            verify(exactly = 1) {
                platform.projectionPlatform.registerCallback(refEq(platform.projection), capture(callback), any())
                platform.eglPlatform.makeCurrent(
                    capture(display),
                    and(capture(pbuffer), neq(checkNotNull(EGL14.EGL_NO_SURFACE))),
                    capture(context),
                )
            }
            verify(exactly = 1) {
                platform.projectionPlatform.unregisterCallback(refEq(platform.projection), refEq(callback.captured))
                platform.projectionPlatform.stop(refEq(platform.projection))
                platform.targetPlatform.clearFrameListener(refEq(platform.initialSurfaceTexture))
                platform.targetPlatform.releaseSurface(refEq(platform.initialSurface))
                platform.targetPlatform.releaseSurfaceTexture(refEq(platform.initialSurfaceTexture))
                platform.eglPlatform.destroyContext(refEq(display.captured), refEq(context.captured))
                platform.eglPlatform.destroySurface(refEq(display.captured), refEq(pbuffer.captured))
                platform.eglPlatform.releaseThread()
            }
            verifyOrder {
                platform.targetPlatform.clearFrameListener(refEq(platform.initialSurfaceTexture))
                platform.targetPlatform.releaseSurface(refEq(platform.initialSurface))
            }
            verifyOrder {
                platform.targetPlatform.clearFrameListener(refEq(platform.initialSurfaceTexture))
                platform.targetPlatform.releaseSurfaceTexture(refEq(platform.initialSurfaceTexture))
            }
            verify(exactly = 0) {
                platform.projectionPlatform.setSurface(any(), any())
                platform.projectionPlatform.release(any())
                captureThread.quitSafely()
            }

            owner.requestRetirement()
            owner.requestRetirement()
            assertFalse(poster.enterNext(), "Physical retirement already returned during Open")
            verify(exactly = 1) {
                platform.projectionPlatform.unregisterCallback(refEq(platform.projection), refEq(callback.captured))
                platform.projectionPlatform.stop(refEq(platform.projection))
                platform.eglPlatform.destroyContext(refEq(display.captured), refEq(context.captured))
                platform.eglPlatform.destroySurface(refEq(display.captured), refEq(pbuffer.captured))
                captureThread.quitSafely()
            }
        }
    }

    // Verification: API-03
    // Verification: CAP-01
    // Verification: CAP-03
    // Verification: SES-08
    @Test
    fun firstAttachFailurePreservesPrimaryAndReportsDisplayReleaseFailure() = runTest {
        val platform = CapturePlatformFixture()
        val attachFailure = IllegalStateException("Initial Surface attachment failed")
        val releaseFailure = IllegalStateException("VirtualDisplay release failed")
        every {
            platform.projectionPlatform.setSurface(refEq(platform.virtualDisplay), refEq(platform.initialSurface))
        } throws attachFailure
        every { platform.projectionPlatform.release(refEq(platform.virtualDisplay)) } throws releaseFailure

        SessionHarness(
            bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
            metrics = CaptureMetrics(8, 6, 320),
            platformSdkInt = Build.VERSION_CODES.TIRAMISU,
            projection = platform.projection,
            projectionPlatform = platform.projectionPlatform,
            eglPlatform = platform.eglPlatform,
            glesPlatform = platform.glesPlatform,
            targetPlatform = platform.targetPlatform,
        ).use { harness ->
            val start = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { harness.session.start(ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))) }
            }
            harness.driveUntil { harness.session.state.value is ScreenCaptureState.Failed }
            val terminal = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
            val failure = assertIs<ScreenCaptureException>(start.await().exceptionOrNull())
            assertSame(ScreenCaptureProblem.InternalFailure, terminal.problem)
            assertSame(terminal.problem, failure.problem)
            assertSame(attachFailure, failure.cause)
            assertSame(releaseFailure, failure.suppressed.single())
            assertTrue(attachFailure.suppressed.isEmpty())

            drainAcceptedSessionWork(harness)
            withTimeout(1.seconds) { harness.session.stop() }
            assertEquals(terminal, harness.session.state.value)
            verifyOrder {
                platform.projectionPlatform.createVirtualDisplay(refEq(platform.projection), 8, 6, 320)
                platform.projectionPlatform.setSurface(refEq(platform.virtualDisplay), refEq(platform.initialSurface))
                platform.projectionPlatform.release(refEq(platform.virtualDisplay))
                platform.projectionPlatform.stop(refEq(platform.projection))
            }
            verify(exactly = 1) {
                platform.projectionPlatform.createVirtualDisplay(refEq(platform.projection), any(), any(), any())
                platform.projectionPlatform.setSurface(refEq(platform.virtualDisplay), refEq(platform.initialSurface))
                platform.projectionPlatform.release(refEq(platform.virtualDisplay))
                platform.projectionPlatform.stop(refEq(platform.projection))
                platform.targetPlatform.clearFrameListener(refEq(platform.initialSurfaceTexture))
            }
            verify(exactly = 0) {
                platform.projectionPlatform.setSurface(refEq(platform.virtualDisplay), isNull())
                platform.targetPlatform.releaseSurface(refEq(platform.initialSurface))
                platform.targetPlatform.releaseSurfaceTexture(refEq(platform.initialSurfaceTexture))
            }
        }
    }

    // Verification: CAP-01
    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun registeredProjectionDoubleStopRequestsOneDeferredCaptureRetirement() = runTest {
        val platform = CapturePlatformFixture()
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        SessionHarness(
            bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
            metrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320),
            platformSdkInt = Build.VERSION_CODES.TIRAMISU,
            projection = platform.projection,
            projectionPlatform = platform.projectionPlatform,
            eglPlatform = platform.eglPlatform,
            glesPlatform = platform.glesPlatform,
            targetPlatform = platform.targetPlatform,
        ).use { harness ->
            startActiveSession(harness, parameters)
            val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            drainAcceptedSessionWork(harness)
            verify(exactly = 2) { platform.glesPlatform.deleteShader(any()) }

            platform.deliverProjectionStopped()
            platform.deliverProjectionStopped()
            assertEquals(active, harness.session.state.value)

            check(harness.enterNextControlTask()) { "Current projection stop did not enter Coordinator Control" }
            val stopped = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
            assertSame(ScreenCaptureStopReason.ProjectionStopped, stopped.reason)
            assertEquals(parameters, stopped.requestedParameters)
            assertEquals(active.outputInfo, stopped.lastOutputInfo)

            verifyNoCaptureRetirementEffects(platform)
            check(harness.enterNextCaptureTask()) { "Projection stop did not request Capture retirement" }

            verify(exactly = 1) {
                platform.projectionPlatform.setSurface(any(), null)
                platform.projectionPlatform.release(any())
                platform.projectionPlatform.unregisterCallback(refEq(platform.projection), any())
                platform.projectionPlatform.stop(refEq(platform.projection))
                platform.targetPlatform.clearFrameListener(any())
                platform.targetPlatform.releaseSurface(any())
                platform.targetPlatform.releaseSurfaceTexture(any())
                platform.glesPlatform.deleteFramebuffers(any())
                platform.glesPlatform.deleteProgram(any())
            }
            verify(exactly = 2) { platform.glesPlatform.deleteShader(any()) }

            platform.verifySuccessfulRetirement()
            platform.deliverProjectionStopped()
            drainAcceptedSessionWork(harness)
            assertEquals(stopped, harness.session.state.value)
            verify(exactly = 1) {
                platform.projectionPlatform.unregisterCallback(refEq(platform.projection), any())
                platform.projectionPlatform.stop(refEq(platform.projection))
            }
        }
    }

    // Verification: SES-02
    // Verification: CAP-03
    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun requestStopReturnsBeforeRetiringTheConfirmedReplacement() = runTest {
        val platform = CapturePlatformFixture()
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        val updated = parameters.copy(outputSize = OutputSize.ScaleFactor(0.5))
        SessionHarness(
            bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
            metrics = CaptureMetrics(8, 6, 320),
            platformSdkInt = Build.VERSION_CODES.TIRAMISU,
            projection = platform.projection,
            projectionPlatform = platform.projectionPlatform,
            eglPlatform = platform.eglPlatform,
            glesPlatform = platform.glesPlatform,
            targetPlatform = platform.targetPlatform,
        ).use { harness ->
            try {
                startActiveSession(harness, parameters)
                harness.session.updateParameters(updated)
                harness.driveUntil {
                    (harness.session.state.value as? ScreenCaptureState.Active)?.outputInfo?.parameters == updated
                }
                drainAcceptedSessionWork(harness)

                platform.verifySingleSurfaceReplacement()
                verifyOrder {
                    platform.projectionPlatform.createVirtualDisplay(refEq(platform.projection), 8, 6, 320)
                    platform.projectionPlatform.setSurface(refEq(platform.virtualDisplay), refEq(platform.initialSurface))
                    platform.projectionPlatform.setSurface(refEq(platform.virtualDisplay), refEq(platform.replacementSurface))
                    platform.targetPlatform.releaseSurface(refEq(platform.initialSurface))
                }

                harness.session.requestStop()
                verify(exactly = 0) {
                    platform.targetPlatform.releaseSurface(refEq(platform.replacementSurface))
                    platform.eglPlatform.destroyContext(any(), any())
                    platform.eglPlatform.releaseDisplayInitialization(any())
                    platform.projectionPlatform.release(any())
                }

                drainAcceptedSessionWork(harness)
                val terminal = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
                assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
                assertEquals(updated, terminal.requestedParameters)
                platform.verifySuccessfulRetirement()
                harness.session.requestStop()
                drainAcceptedSessionWork(harness)
                assertEquals(terminal, harness.session.state.value)
                platform.verifySuccessfulRetirement()
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: CAP-03
    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun poisonedCaptureReleasesDisplayOnlyWhenExternalSurfaceTextureRetires() = runTest {
        listOf(false, true).forEach { retainSurfaceTexture ->
            val platform = CapturePlatformFixture()
            SessionHarness(
                bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
                metrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320),
                platformSdkInt = Build.VERSION_CODES.TIRAMISU,
                projection = platform.projection,
                projectionPlatform = platform.projectionPlatform,
                eglPlatform = platform.eglPlatform,
                glesPlatform = platform.glesPlatform,
                targetPlatform = platform.targetPlatform,
            ).use { harness ->
                startActiveSession(harness, ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0)))
                drainAcceptedSessionWork(harness)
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
                platform.runOnceDuringNextReadback {
                    every { platform.glesPlatform.getError() } returnsMany listOf(GLES20.GL_INVALID_OPERATION, GLES20.GL_NO_ERROR)
                }
                platform.deliverSourceFrame(17)
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Failed }
                val terminal = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
                assertSame(ScreenCaptureProblem.InternalFailure, terminal.problem)
                drainAcceptedSessionWork(harness)
                verify(exactly = 1) {
                    platform.targetPlatform.releaseSurfaceTexture(refEq(texture.captured))
                    platform.eglPlatform.destroyContext(refEq(display.captured), refEq(context.captured))
                    platform.eglPlatform.destroySurface(refEq(display.captured), refEq(pbuffer.captured))
                    platform.eglPlatform.releaseThread()
                }
                harness.session.requestStop()
                drainAcceptedSessionWork(harness)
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

    private fun verifyNoCaptureRetirementEffects(platform: CapturePlatformFixture) {
        verify(exactly = 0) {
            platform.projectionPlatform.setSurface(any<VirtualDisplay>(), null)
            platform.projectionPlatform.release(any())
            platform.projectionPlatform.unregisterCallback(refEq(platform.projection), any())
            platform.projectionPlatform.stop(refEq(platform.projection))
            platform.targetPlatform.clearFrameListener(any())
            platform.targetPlatform.releaseSurface(any<Surface>())
            platform.targetPlatform.releaseSurfaceTexture(any())
            platform.eglPlatform.destroyContext(any(), any())
            platform.eglPlatform.destroySurface(any(), any())
            platform.eglPlatform.releaseThread()
            platform.glesPlatform.deleteTextures(any())
            platform.glesPlatform.deleteFramebuffers(any())
            platform.glesPlatform.deleteProgram(any())
        }
    }

    private fun capturePlan(): CapturePlan = CapturePlan(
        appliedSourceRect = ImageRect.create(leftPx = 0, topPx = 0, rightPx = 8, bottomPx = 6),
        rotation = Rotation.Degrees0,
        mirror = Mirror.None,
        colorMode = ColorMode.Color,
        sourceWidthPx = 8,
        sourceHeightPx = 6,
        densityDpi = 320,
        targetMode = CaptureTargetMode.Full,
        minimumTargetWidthPx = 8,
        minimumTargetHeightPx = 6,
        rgbaLayout = Rgba8888Layout.create(widthPx = 8, heightPx = 6),
    )

    private class CaptureOnlyTaskPoster(
        private val captureHandler: Handler,
    ) : HandlerTaskPoster {
        private val tasks = ArrayDeque<Runnable>()

        override fun post(handler: Handler, task: Runnable): Boolean {
            if (handler !== captureHandler) throw AssertionError("Task escaped the Capture Handler")
            tasks.addLast(task)
            return true
        }

        override fun postDelayed(handler: Handler, task: Runnable, delayMillis: Long): Boolean =
            throw AssertionError("Delayed post was not expected")

        override fun removeCallbacks(handler: Handler, task: Runnable) {
            throw AssertionError("Callback removal was not expected")
        }

        fun enterNext(): Boolean = tasks.removeFirstOrNull()?.let { task ->
            task.run()
            true
        } ?: false
    }

    private class RecordingCaptureFacts : SessionCaptureFactPort {
        var openResult: CaptureOpenResult? = null
            private set

        override fun onOpenReturned(result: CaptureOpenResult) {
            check(openResult == null)
            openResult = result
        }

        override fun onApplyReturned(result: CaptureApplyResult) = error("Unexpected Capture Apply")
        override fun onSourceAvailable(sourceIdentity: CaptureSourceIdentity) = error("Unexpected source")
        override fun onProjectionStopped(projectionIdentity: CaptureProjectionIdentity) = error("Unexpected projection stop")

        override fun onCapturedContentResize(projectionIdentity: CaptureProjectionIdentity, widthPx: Int, heightPx: Int) =
            error("Unexpected captured-content resize")

        override fun onCapturedContentVisibilityChanged(projectionIdentity: CaptureProjectionIdentity, isVisible: Boolean) =
            error("Unexpected captured-content visibility")

        override fun onCaptureNotificationException(failure: Exception) {
            throw AssertionError("Unexpected Capture callback failure", failure)
        }
    }

    private class NullDisplayCase(
        val name: String,
        val callbackUnregisterFailure: Exception?,
        val expectedProblem: ScreenCaptureProblem,
    )
}
