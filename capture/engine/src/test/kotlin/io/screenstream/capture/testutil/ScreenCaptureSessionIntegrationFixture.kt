package io.screenstream.capture.testutil

import android.graphics.SurfaceTexture
import android.hardware.DataSpace
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.os.Handler
import android.view.Surface
import io.mockk.Called
import io.mockk.MockKVerificationScope
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.internal.capture.EglPlatform
import io.screenstream.capture.internal.capture.GlesPlatform
import io.screenstream.capture.internal.capture.ProjectionPlatform
import io.screenstream.capture.internal.capture.TargetPlatform
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.yield
import org.robolectric.Shadows.shadowOf
import java.nio.Buffer
import java.nio.ByteBuffer
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * Shared arrangements for public ScreenCaptureSession integration contracts.
 * Mutable test state lives in each nested fixture instance.
 */
internal object ScreenCaptureSessionIntegrationFixture {
    internal suspend fun startActiveSession(
        harness: SessionHarness,
        parameters: ScreenCaptureParameters,
    ) = coroutineScope {
        val start = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            harness.session.start(parameters)
        }
        repeat(32) {
            if (start.isCompleted) return@coroutineScope start.await()
            var progressed = harness.enterNextWorkerSuccessfully()
            if (!start.isCompleted) progressed = harness.enterNextControlTask() || progressed
            if (!start.isCompleted) progressed = harness.enterNextCaptureTask() || progressed
            // An active Unconfined event loop can queue the caller's resume.
            yield()
            check(progressed || start.isCompleted) { "Controlled Session work became idle before start returned" }
        }
        check(start.isCompleted) { "Start did not return within the bounded Session drive" }
        start.await()
    }

    /** Requests stop, drives public terminal state, and drains work currently visible to the controlled lanes. */
    internal fun requestStopAndDrainSession(harness: SessionHarness) {
        harness.session.requestStop()
        if ((harness.session.state.value !is ScreenCaptureState.Stopped) &&
            (harness.session.state.value !is ScreenCaptureState.Failed)
        ) {
            driveControlAndCaptureUntil(harness) {
                harness.session.state.value is ScreenCaptureState.Stopped ||
                        harness.session.state.value is ScreenCaptureState.Failed
            }
        }
        drainAcceptedSessionWork(harness)
    }

    /** Drives just the two handler lanes. Worker and delayed-task entry remains under the test's control. */
    internal fun driveControlAndCaptureUntil(harness: SessionHarness, condition: () -> Boolean) {
        repeat(32) {
            if (condition()) return
            harness.enterNextControlTask()
            harness.enterNextCaptureTask()
        }
        check(condition()) { "Controlled Session work did not reach the requested public condition" }
    }

    /** Drives the immediate queues to fixture quiescence. Tests assert cleanup through the exact resource boundary. */
    internal fun drainAcceptedSessionWork(harness: SessionHarness) {
        repeat(32) {
            var progressed = harness.enterNextWorkerSuccessfully()
            progressed = harness.enterNextControlTask() || progressed
            progressed = harness.enterNextCaptureTask() || progressed
            if (!progressed) return
        }
        error("Controlled Session work did not quiesce within the bounded drain")
    }

    /** Checks the modeled RGBA payload at both ends of the carrier. */
    internal fun assertFixtureRgba(pixels: ByteArray, widthPx: Int, heightPx: Int, seed: Int) {
        assertEquals(widthPx * heightPx * 4, pixels.size)
        fun expectedPixel(red: Int) = byteArrayOf(red.toByte(), (red + 37).toByte(), (red + 83).toByte(), 0xFF.toByte())
        assertContentEquals(expectedPixel(seed), pixels.copyOfRange(0, 4))
        assertContentEquals(expectedPixel(seed + pixels.size - 4), pixels.copyOfRange(pixels.size - 4, pixels.size))
    }

    internal class CapturePlatformFixture {
        val projection: MediaProjection = mockk()
        val projectionPlatform: ProjectionPlatform = mockk()
        val eglPlatform: EglPlatform = mockk()
        val glesPlatform: GlesPlatform = mockk()
        val targetPlatform: TargetPlatform = mockk()

        val virtualDisplay: VirtualDisplay = mockk()
        val initialSurface: Surface = mockk()
        val initialSurfaceTexture: SurfaceTexture = mockk()
        val replacementSurface: Surface = mockk()

        private val eglDisplay: EGLDisplay = mockk()
        private val eglConfig: EGLConfig = mockk()
        private val eglContext: EGLContext = mockk()
        private val eglPbuffer: EGLSurface = mockk()
        private val replacementSurfaceTexture: SurfaceTexture = mockk()
        private val initialOesTextureName = 101
        private var generatedTextureCount = 0
        private var generatedFramebufferCount = 0
        private var projectionCallback: MediaProjection.Callback? = null
        private var projectionCallbackHandler: Handler? = null

        private class FrameListenerRegistration(
            val listener: SurfaceTexture.OnFrameAvailableListener,
            val handler: Handler,
        )

        private class SourceFrame(val seed: Int, val dataSpace: Int)

        private val targetGate = Any()
        private val frameListeners = IdentityHashMap<SurfaceTexture, FrameListenerRegistration>()
        private val surfaceTexturesBySurface = IdentityHashMap<Surface, SurfaceTexture>()
        private val offeredFrames = IdentityHashMap<SurfaceTexture, SourceFrame>()
        private var attachedSurfaceTexture: SurfaceTexture? = null
        private var latchedFrame: SourceFrame? = null
        private val sourceUpdates = AtomicInteger()
        private val nextReadbackAction = AtomicReference<((ByteBuffer) -> Unit)?>(null)
        private val nextSourceUpdateFailure = AtomicReference<Exception?>(null)
        private val nextSurfaceTextureCreationFailure = AtomicReference<Surface.OutOfResourcesException?>(null)
        private var didReturnInitialVirtualDisplay = false

        // Robolectric may leave EGL14's opaque native sentinels null. Fill missing values for this fixture so real
        // EglOwner teardown can pass the same non-null NO_* handles through its Kotlin boundary.
        private val noDisplay = EGL14.EGL_NO_DISPLAY ?: mockk<EGLDisplay>().also { EGL14.EGL_NO_DISPLAY = it }
        private val noContext = EGL14.EGL_NO_CONTEXT ?: mockk<EGLContext>().also { EGL14.EGL_NO_CONTEXT = it }
        private val noSurface = EGL14.EGL_NO_SURFACE ?: mockk<EGLSurface>().also { EGL14.EGL_NO_SURFACE = it }
        private var currentDisplay: EGLDisplay = noDisplay
        private var currentContext: EGLContext = noContext
        private var currentSurface: EGLSurface = noSurface
        private val createdSurfaceTextures = mutableListOf<SurfaceTexture>()
        private val createdSurfaces = mutableListOf<Surface>()
        private val createdTextures = mutableListOf<Int>()
        private val createdFramebuffers = mutableListOf<Int>()
        private val deletedTextureNames = mutableListOf<Int>()
        private val deletedFramebufferNames = mutableListOf<Int>()

        fun projectionStopCount(): Int =
            recordedStopAttempts { projection.stop() } +
                    recordedStopAttempts { projectionPlatform.stop(refEq(projection)) }

        private fun recordedStopAttempts(call: MockKVerificationScope.() -> Unit): Int {
            // Count recorded invocations, including when a test replaces the stop answer with a throwing one.
            var lastFailure: AssertionError? = null
            for (count in 0..2) {
                try {
                    verify(exactly = count, verifyBlock = call)
                    return count
                } catch (failure: AssertionError) {
                    lastFailure = failure
                }
            }
            throw AssertionError("Could not verify zero, one, or two projection-stop attempts on this seam", lastFailure)
        }

        fun verifyEglContextAndPbufferRetired() {
            verify(exactly = 1) {
                eglPlatform.destroyContext(refEq(eglDisplay), refEq(eglContext))
                eglPlatform.destroySurface(refEq(eglDisplay), refEq(eglPbuffer))
            }
        }

        fun verifySuccessfulRetirement() {
            check(currentDisplay === EGL14.EGL_NO_DISPLAY)
            check(currentContext === EGL14.EGL_NO_CONTEXT)
            check(currentSurface === EGL14.EGL_NO_SURFACE)
            verifyEglContextAndPbufferRetired()
            verify(exactly = 1) {
                projectionPlatform.unregisterCallback(refEq(projection), any())
                projectionPlatform.stop(refEq(projection))
                eglPlatform.releaseDisplayInitialization(refEq(eglDisplay))
                eglPlatform.releaseThread()
                glesPlatform.deleteShader(301)
                glesPlatform.deleteShader(302)
                glesPlatform.deleteProgram(401)
            }
            if (didReturnInitialVirtualDisplay) verify(exactly = 1) { projectionPlatform.release(refEq(virtualDisplay)) }
            createdSurfaceTextures.forEach { texture ->
                verify(exactly = 1) {
                    targetPlatform.clearFrameListener(refEq(texture))
                    targetPlatform.releaseSurfaceTexture(refEq(texture))
                }
            }
            createdSurfaces.forEach { surface -> verify(exactly = 1) { targetPlatform.releaseSurface(refEq(surface)) } }
            assertEquals(createdTextures.sorted(), deletedTextureNames.sorted())
            assertEquals(createdFramebuffers.sorted(), deletedFramebufferNames.sorted())
        }

        fun failInitialSurfaceTextureRelease(failure: Exception) {
            every { targetPlatform.releaseSurfaceTexture(refEq(initialSurfaceTexture)) } throws failure
        }


        init {
            configureProjection()
            configureEgl()
            configureGles()
            configureTarget()
        }

        fun verifyUntouched() {
            verify { projectionPlatform wasNot Called }
            verify { eglPlatform wasNot Called }
            verify { glesPlatform wasNot Called }
            verify { targetPlatform wasNot Called }
        }

        fun initialVirtualDisplayReturned(): Boolean = didReturnInitialVirtualDisplay

        fun deliverCapturedContentResize(widthPx: Int, heightPx: Int) {
            deliverProjectionCallback { callback ->
                callback.onCapturedContentResize(widthPx, heightPx)
            }
        }

        fun deliverCapturedContentVisibilityChanged(isVisible: Boolean) {
            deliverProjectionCallback { callback ->
                callback.onCapturedContentVisibilityChanged(isVisible)
            }
        }

        fun deliverProjectionStopped() {
            deliverProjectionCallback(MediaProjection.Callback::onStop)
        }

        fun deliverSourceFrame(rgbaSeed: Int, dataSpace: Int = DataSpace.DATASPACE_UNKNOWN) {
            val (surfaceTexture, registration) = synchronized(targetGate) {
                val current = checkNotNull(attachedSurfaceTexture) { "The virtual display has no attached Target" }
                offeredFrames[current] = SourceFrame(rgbaSeed, dataSpace)
                current to checkNotNull(frameListeners[current]) {
                    "The attached Target has no current frame listener"
                }
            }
            check(registration.handler.post { registration.listener.onFrameAvailable(surfaceTexture) })
            shadowOf(registration.handler.looper).idle()
        }

        fun runOnceDuringNextReadback(action: (ByteBuffer) -> Unit) {
            check(nextReadbackAction.compareAndSet(null, action)) { "A readback action is already armed" }
        }

        fun failNextSourceUpdate(failure: Exception) {
            check(nextSourceUpdateFailure.compareAndSet(null, failure)) { "A source-update failure is already armed" }
        }

        fun failNextReplacementSurfaceTextureCreation(failure: Surface.OutOfResourcesException) {
            check(nextSurfaceTextureCreationFailure.compareAndSet(null, failure)) {
                "A replacement SurfaceTexture-creation failure is already armed"
            }
        }

        fun sourceUpdateCount(): Int = sourceUpdates.get()

        fun verifyOpenBoundaries(widthPx: Int, heightPx: Int, densityDpi: Int) {
            verifyInitialProjectionBoundaries(widthPx, heightPx, densityDpi)
            verify {
                eglPlatform.makeCurrent(refEq(eglDisplay), refEq(eglPbuffer), refEq(eglContext))
            }
            verify {
                glesPlatform.getInteger(GLES20.GL_MAX_TEXTURE_SIZE, any())
                glesPlatform.getInteger(GLES20.GL_MAX_VIEWPORT_DIMS, any())
            }
        }

        fun verifyInitialProjectionBoundaries(widthPx: Int, heightPx: Int, densityDpi: Int) {
            verify(exactly = 1) {
                projectionPlatform.registerCallback(refEq(projection), any(), any())
            }
            verify {
                targetPlatform.createSurfaceTexture(initialOesTextureName)
                targetPlatform.setDefaultBufferSize(refEq(initialSurfaceTexture), widthPx, heightPx)
                targetPlatform.createSurface(refEq(initialSurfaceTexture))
                targetPlatform.setFrameListener(refEq(initialSurfaceTexture), any(), any())
            }
            verify(exactly = 1) {
                projectionPlatform.createVirtualDisplay(refEq(projection), any(), any(), any())
                projectionPlatform.setSurface(refEq(virtualDisplay), refEq(initialSurface))
            }
            verifyOrder {
                projectionPlatform.registerCallback(refEq(projection), any(), any())
                projectionPlatform.createVirtualDisplay(refEq(projection), widthPx, heightPx, densityDpi)
                projectionPlatform.setSurface(refEq(virtualDisplay), refEq(initialSurface))
            }
        }

        fun verifyAuthoritativeResizeBoundaries(widthPx: Int, heightPx: Int, densityDpi: Int) {
            verify(exactly = 1) {
                projectionPlatform.resize(refEq(virtualDisplay), widthPx, heightPx, densityDpi)
                targetPlatform.setDefaultBufferSize(refEq(replacementSurfaceTexture), widthPx, heightPx)
                targetPlatform.createSurface(refEq(replacementSurfaceTexture))
                targetPlatform.setFrameListener(refEq(replacementSurfaceTexture), any(), any())
                projectionPlatform.setSurface(refEq(virtualDisplay), refEq(replacementSurface))
            }
        }

        fun verifySingleSurfaceReplacement() {
            verify(exactly = 1) {
                projectionPlatform.createVirtualDisplay(refEq(projection), any(), any(), any())
                projectionPlatform.setSurface(refEq(virtualDisplay), refEq(initialSurface))
                projectionPlatform.setSurface(refEq(virtualDisplay), refEq(replacementSurface))
            }
            verify(exactly = 2) { projectionPlatform.setSurface(refEq(virtualDisplay), isNull(inverse = true)) }
            verify(exactly = 0) { projectionPlatform.setSurface(refEq(virtualDisplay), isNull()) }
        }

        fun verifyNoProjectionTopologyChanges() {
            verify(exactly = 1) {
                projectionPlatform.createVirtualDisplay(refEq(projection), any(), any(), any())
                projectionPlatform.setSurface(refEq(virtualDisplay), any())
                projectionPlatform.setSurface(refEq(virtualDisplay), refEq(initialSurface))
            }
            verify(exactly = 0) {
                projectionPlatform.resize(refEq(virtualDisplay), any(), any(), any())
                projectionPlatform.setSurface(refEq(virtualDisplay), isNull())
            }
        }

        fun verifyNoReplacementTargetWasCreated() {
            verify(exactly = 0) {
                targetPlatform.createSurfaceTexture(match { it != initialOesTextureName })
            }
        }

        private fun deliverProjectionCallback(action: (MediaProjection.Callback) -> Unit) {
            val callback = checkNotNull(projectionCallback)
            val handler = checkNotNull(projectionCallbackHandler)
            check(handler.post { action(callback) })
            shadowOf(handler.looper).idle()
        }

        private fun configureProjection() {
            every { projection.stop() } just Runs
            every { projectionPlatform.registerCallback(refEq(projection), any(), any()) } answers {
                projectionCallback = secondArg()
                projectionCallbackHandler = thirdArg()
            }
            every {
                projectionPlatform.createVirtualDisplay(refEq(projection), any(), any(), any())
            } answers {
                didReturnInitialVirtualDisplay = true
                virtualDisplay
            }
            every { projectionPlatform.unregisterCallback(refEq(projection), any()) } just Runs
            every { projectionPlatform.stop(refEq(projection)) } just Runs
            every { projectionPlatform.release(refEq(virtualDisplay)) } just Runs
            every { projectionPlatform.resize(refEq(virtualDisplay), any(), any(), any()) } just Runs
            every { projectionPlatform.setSurface(refEq(virtualDisplay), any()) } answers {
                val surface = secondArg<Surface>()
                synchronized(targetGate) {
                    attachedSurfaceTexture = checkNotNull(surfaceTexturesBySurface[surface])
                }
            }
            every { projectionPlatform.setSurface(refEq(virtualDisplay), isNull()) } answers {
                synchronized(targetGate) { attachedSurfaceTexture = null }
            }
        }

        private fun configureEgl() {
            every { eglPlatform.currentDisplay } answers { currentDisplay }
            every { eglPlatform.currentContext } answers { currentContext }
            every { eglPlatform.currentReadSurface } answers { currentSurface }
            every { eglPlatform.currentDrawSurface } answers { currentSurface }
            every { eglPlatform.getDefaultDisplay() } returns eglDisplay
            every { eglPlatform.initialize(refEq(eglDisplay)) } returns true
            every { eglPlatform.chooseConfig(refEq(eglDisplay), any(), any(), any()) } answers {
                arg<Array<EGLConfig?>>(2)[0] = eglConfig
                arg<IntArray>(3)[0] = 1
                true
            }
            every { eglPlatform.createContext(refEq(eglDisplay), refEq(eglConfig), any()) } returns eglContext
            every { eglPlatform.createPbufferSurface(refEq(eglDisplay), refEq(eglConfig), any()) } returns eglPbuffer
            every { eglPlatform.makeCurrent(refEq(eglDisplay), refEq(eglPbuffer), refEq(eglContext)) } answers {
                currentDisplay = eglDisplay
                currentContext = eglContext
                currentSurface = eglPbuffer
                true
            }
            every { eglPlatform.makeCurrent(refEq(eglDisplay), EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT) } answers {
                currentDisplay = EGL14.EGL_NO_DISPLAY
                currentContext = EGL14.EGL_NO_CONTEXT
                currentSurface = EGL14.EGL_NO_SURFACE
                true
            }
            every { eglPlatform.destroyContext(refEq(eglDisplay), refEq(eglContext)) } returns true
            every { eglPlatform.destroySurface(refEq(eglDisplay), refEq(eglPbuffer)) } returns true
            every { eglPlatform.releaseDisplayInitialization(refEq(eglDisplay)) } returns true
            every { eglPlatform.releaseThread() } returns true
        }

        private fun configureGles() {
            every { glesPlatform.getError() } returns GLES20.GL_NO_ERROR
            every { glesPlatform.getExtensions() } returns "GL_OES_EGL_image_external"
            every { glesPlatform.getInteger(any(), any()) } answers {
                val values = secondArg<IntArray>()
                when (firstArg<Int>()) {
                    GLES20.GL_MAX_TEXTURE_SIZE -> values[0] = 4_096
                    GLES20.GL_MAX_VIEWPORT_DIMS -> {
                        values[0] = 4_096
                        values[1] = 4_096
                    }

                    GLES20.GL_RED_BITS, GLES20.GL_GREEN_BITS, GLES20.GL_BLUE_BITS -> values[0] = 8
                    else -> error("Unexpected GLES integer query")
                }
            }
            every { glesPlatform.getFragmentHighFloatPrecisionFormat(any(), any()) } answers {
                firstArg<IntArray>().fill(0)
                secondArg<IntArray>().fill(0)
            }
            every { glesPlatform.genTextures(any()) } answers {
                firstArg<IntArray>()[0] = (initialOesTextureName + generatedTextureCount++)
                    .also { createdTextures += it }
            }
            every { glesPlatform.bindTexture(any(), any()) } just Runs
            every { glesPlatform.texParameter(any(), any(), any()) } just Runs
            every { glesPlatform.texImage2D(any(), any()) } just Runs
            every { glesPlatform.genFramebuffers(any()) } answers {
                firstArg<IntArray>()[0] = (201 + generatedFramebufferCount++)
                    .also { createdFramebuffers += it }
            }
            every { glesPlatform.deleteTextures(any()) } answers { deletedTextureNames.addAll(firstArg<IntArray>().toList()) }
            every { glesPlatform.deleteFramebuffers(any()) } answers { deletedFramebufferNames.addAll(firstArg<IntArray>().toList()) }
            every { glesPlatform.bindFramebuffer(any()) } just Runs
            every { glesPlatform.framebufferTexture2D(any()) } just Runs
            every { glesPlatform.checkFramebufferStatus() } returns GLES20.GL_FRAMEBUFFER_COMPLETE
            every { glesPlatform.createShader(GLES20.GL_VERTEX_SHADER) } returns 301
            every { glesPlatform.createShader(GLES20.GL_FRAGMENT_SHADER) } returns 302
            every { glesPlatform.shaderSource(any(), any()) } just Runs
            every { glesPlatform.compileShader(any()) } just Runs
            every { glesPlatform.getShaderCompileStatus(any(), any()) } answers {
                secondArg<IntArray>()[0] = GLES20.GL_TRUE
            }
            every { glesPlatform.createProgram() } returns 401
            every { glesPlatform.attachShader(any(), any()) } just Runs
            every { glesPlatform.bindAttribLocation(any(), any(), any()) } just Runs
            every { glesPlatform.linkProgram(any()) } just Runs
            every { glesPlatform.getProgramLinkStatus(any(), any()) } answers {
                secondArg<IntArray>()[0] = GLES20.GL_TRUE
            }
            every { glesPlatform.getUniformLocation(any(), any()) } returns 1
            every { glesPlatform.detachShader(any(), any()) } just Runs
            every { glesPlatform.deleteShader(301) } just Runs
            every { glesPlatform.deleteShader(302) } just Runs
            every { glesPlatform.deleteProgram(401) } just Runs
            every { glesPlatform.useProgram(any()) } just Runs
            every { glesPlatform.viewport(any(), any()) } just Runs
            every { glesPlatform.activeTexture(any()) } just Runs
            every { glesPlatform.uniform1i(any(), any()) } just Runs
            every { glesPlatform.uniform1f(any(), any()) } just Runs
            every { glesPlatform.uniformMatrix4fv(any(), any()) } just Runs
            every { glesPlatform.vertexAttribPointer(any(), any()) } just Runs
            every { glesPlatform.enableVertexAttribArray(any()) } just Runs
            every { glesPlatform.enableAllColorChannels() } just Runs
            every { glesPlatform.setPackAlignmentToOne() } just Runs
            every { glesPlatform.disable(any()) } just Runs
            every { glesPlatform.drawTriangleStrip() } just Runs
            every { glesPlatform.readPixels(any(), any(), any()) } answers {
                // This fixture writes synthetic RGBA bytes directly; it does not execute a shader.
                val widthPx = firstArg<Int>()
                val heightPx = secondArg<Int>()
                val destination = thirdArg<Buffer>() as ByteBuffer
                check(destination.capacity() == widthPx * heightPx * 4)
                val seed = synchronized(targetGate) { checkNotNull(latchedFrame).seed }
                nextReadbackAction.getAndSet(null)?.invoke(destination)
                for (pixelByteOffset in 0 until destination.capacity() step 4) {
                    destination.put(pixelByteOffset, (seed + pixelByteOffset).toByte())
                    destination.put(pixelByteOffset + 1, (seed + pixelByteOffset + 37).toByte())
                    destination.put(pixelByteOffset + 2, (seed + pixelByteOffset + 83).toByte())
                    destination.put(pixelByteOffset + 3, 0xFF.toByte())
                }
            }
        }

        private fun configureTarget() {
            every { targetPlatform.createSurfaceTexture(any()) } answers {
                if (firstArg<Int>() == initialOesTextureName) {
                    initialSurfaceTexture.also { createdSurfaceTextures += it }
                } else {
                    nextSurfaceTextureCreationFailure.getAndSet(null)?.let { throw it }
                    replacementSurfaceTexture.also { createdSurfaceTextures += it }
                }
            }
            every { targetPlatform.setDefaultBufferSize(refEq(initialSurfaceTexture), any(), any()) } just Runs
            every { targetPlatform.setDefaultBufferSize(refEq(replacementSurfaceTexture), any(), any()) } just Runs
            every { targetPlatform.createSurface(refEq(initialSurfaceTexture)) } answers {
                synchronized(targetGate) { surfaceTexturesBySurface[initialSurface] = initialSurfaceTexture }
                initialSurface.also { createdSurfaces += it }
            }
            every { targetPlatform.createSurface(refEq(replacementSurfaceTexture)) } answers {
                synchronized(targetGate) { surfaceTexturesBySurface[replacementSurface] = replacementSurfaceTexture }
                replacementSurface.also { createdSurfaces += it }
            }
            every { targetPlatform.setFrameListener(any(), any(), any()) } answers {
                val surfaceTexture = firstArg<SurfaceTexture>()
                synchronized(targetGate) {
                    frameListeners[surfaceTexture] = FrameListenerRegistration(
                        listener = secondArg<SurfaceTexture.OnFrameAvailableListener>(),
                        handler = thirdArg<Handler>(),
                    )
                }
            }
            every { targetPlatform.updateTexImage(any()) } answers {
                val surfaceTexture = firstArg<SurfaceTexture>()
                synchronized(targetGate) {
                    check(surfaceTexture === attachedSurfaceTexture) { "Readback targeted a detached SurfaceTexture" }
                    latchedFrame = checkNotNull(offeredFrames[surfaceTexture])
                }
                sourceUpdates.incrementAndGet()
                nextSourceUpdateFailure.getAndSet(null)?.let { throw it }
            }
            every { targetPlatform.dataSpace(any()) } answers {
                val surfaceTexture = firstArg<SurfaceTexture>()
                synchronized(targetGate) {
                    check(surfaceTexture === attachedSurfaceTexture) { "Dataspace queried from a detached SurfaceTexture" }
                    checkNotNull(latchedFrame).dataSpace
                }
            }
            every { targetPlatform.getTransformMatrix(any(), any()) } answers {
                val surfaceTexture = firstArg<SurfaceTexture>()
                synchronized(targetGate) {
                    check(surfaceTexture === attachedSurfaceTexture) { "Transform queried from a detached SurfaceTexture" }
                }
                val matrix = secondArg<FloatArray>()
                matrix.fill(0f)
                matrix[0] = 1f
                matrix[5] = 1f
                matrix[10] = 1f
                matrix[15] = 1f
            }
            every { targetPlatform.clearFrameListener(refEq(replacementSurfaceTexture)) } answers {
                synchronized(targetGate) {
                    frameListeners.remove(replacementSurfaceTexture)
                    offeredFrames.remove(replacementSurfaceTexture)
                }
            }
            every { targetPlatform.releaseSurface(refEq(replacementSurface)) } just Runs
            every { targetPlatform.releaseSurfaceTexture(refEq(replacementSurfaceTexture)) } just Runs
            every { targetPlatform.clearFrameListener(refEq(initialSurfaceTexture)) } answers {
                synchronized(targetGate) {
                    frameListeners.remove(initialSurfaceTexture)
                    offeredFrames.remove(initialSurfaceTexture)
                }
            }
            every { targetPlatform.releaseSurface(refEq(initialSurface)) } just Runs
            every { targetPlatform.releaseSurfaceTexture(refEq(initialSurfaceTexture)) } just Runs
        }
    }
}
