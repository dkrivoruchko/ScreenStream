package io.screenstream.capture.internal.capture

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
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import org.robolectric.Shadows.shadowOf
import java.nio.Buffer
import java.nio.ByteBuffer
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Checks every byte transported from the synthetic readback. The fixture does not run shaders. */
internal fun assertSyntheticRgba(pixels: ByteArray, widthPx: Int, heightPx: Int, seed: Int) {
    require(widthPx > 0 && heightPx > 0) { "Expected positive image dimensions" }
    assertEquals(widthPx.toLong() * heightPx * 4, pixels.size.toLong())
    val expected = ByteArray(pixels.size) { offset ->
        val red = seed + (offset / 4) * 4
        when (offset % 4) {
            0 -> red.toByte()
            1 -> (red + 37).toByte()
            2 -> (red + 83).toByte()
            else -> 0xFF.toByte()
        }
    }
    assertContentEquals(expected, pixels)
}

/** Counts both stop paths, including requests that enter and then throw. */
internal sealed class SessionCapturePlatform {
    val projection: MediaProjection = mockk()
    val projectionPlatform: ProjectionPlatform = mockk()
    val eglPlatform: EglPlatform = mockk()
    val glesPlatform: GlesPlatform = mockk()
    val targetPlatform: TargetPlatform = mockk()

    private val projectionStops = AtomicInteger()
    private val returnedStops = AtomicInteger()
    var onProjectionStop: () -> Unit = {}

    fun projectionStopCount(): Int = projectionStops.get()

    fun projectionStopReturnCount(): Int = returnedStops.get()

    private fun stopProjection() {
        projectionStops.incrementAndGet()
        onProjectionStop()
        returnedStops.incrementAndGet()
    }

    fun verifyNoCaptureOpened() {
        verify(exactly = 0) {
            projectionPlatform.registerCallback(any(), any(), any())
            projectionPlatform.createVirtualDisplay(any(), any(), any(), any())
        }
        verify { eglPlatform wasNot Called }
        verify { glesPlatform wasNot Called }
        verify { targetPlatform wasNot Called }
    }

    init {
        every { projection.stop() } answers { stopProjection() }
        every { projectionPlatform.stop(refEq(projection)) } answers { stopProjection() }
    }
}

/** Only projection retirement is expected. No EGL handles or graphics setup are needed. */
internal class UnopenedCapturePlatform : SessionCapturePlatform()

/** Projection, target and graphics doubles for a session. Install EglSentinelRule before construction. */
internal class CapturePlatformFixture : SessionCapturePlatform() {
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
    private val targetTextures = mutableMapOf<Int, SurfaceTexture>()
    private val frameListeners = IdentityHashMap<SurfaceTexture, FrameListenerRegistration>()
    private val surfaceTexturesBySurface = IdentityHashMap<Surface, SurfaceTexture>()
    private val offeredFrames = IdentityHashMap<SurfaceTexture, SourceFrame>()
    private var attachedSurface: Surface? = null
    private var attachedSurfaceTexture: SurfaceTexture? = null
    private var latchedFrame: SourceFrame? = null
    private val readProbe = AtomicReference<AtomicBoolean?>()
    private val surfaceOfferProbe = AtomicReference<AtomicBoolean?>()
    var onInitialDisplayCreation: (() -> Unit)? = null
    private val nextReadbackAction = AtomicReference<((ByteBuffer) -> Unit)?>(null)
    private val nextSourceUpdateFailure = AtomicReference<Exception?>(null)
    private val nextSurfaceTextureCreationFailure = AtomicReference<Surface.OutOfResourcesException?>(null)

    @Volatile
    private var didReturnInitialVirtualDisplay = false

    // EglSentinelRule installs the opaque handles for the duration of each test.
    private var currentDisplay: EGLDisplay = checkNotNull(EGL14.EGL_NO_DISPLAY)
    private var currentContext: EGLContext = checkNotNull(EGL14.EGL_NO_CONTEXT)
    private var currentSurface: EGLSurface = checkNotNull(EGL14.EGL_NO_SURFACE)

    fun verifyEglContextAndPbufferRetired() {
        verify(exactly = 1) {
            eglPlatform.destroyContext(refEq(eglDisplay), refEq(eglContext))
            eglPlatform.destroySurface(refEq(eglDisplay), refEq(eglPbuffer))
        }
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

    fun attachedTarget(): Pair<Surface, SurfaceTexture> = synchronized(targetGate) {
        checkNotNull(attachedSurface) to checkNotNull(attachedSurfaceTexture)
    }

    fun probeReadCalls(attempted: AtomicBoolean): AutoCloseable = armProbe(readProbe, attempted)

    fun probeSurfaceOffers(attempted: AtomicBoolean): AutoCloseable = armProbe(surfaceOfferProbe, attempted)

    private fun armProbe(slot: AtomicReference<AtomicBoolean?>, attempted: AtomicBoolean): AutoCloseable {
        check(slot.compareAndSet(null, attempted))
        return AutoCloseable { check(slot.compareAndSet(attempted, null)) }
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

    private fun deliverProjectionCallback(action: (MediaProjection.Callback) -> Unit) {
        val callback = checkNotNull(projectionCallback)
        val handler = checkNotNull(projectionCallbackHandler)
        check(handler.post { action(callback) })
        shadowOf(handler.looper).idle()
    }

    private fun configureProjection() {
        every { projectionPlatform.registerCallback(refEq(projection), any(), any()) } answers {
            projectionCallback = secondArg()
            projectionCallbackHandler = thirdArg()
        }
        every {
            projectionPlatform.createVirtualDisplay(refEq(projection), any(), any(), any())
        } answers {
            onInitialDisplayCreation?.invoke()
            didReturnInitialVirtualDisplay = true
            virtualDisplay
        }
        every { projectionPlatform.unregisterCallback(refEq(projection), any()) } just Runs
        every { projectionPlatform.release(refEq(virtualDisplay)) } just Runs
        every { projectionPlatform.resize(refEq(virtualDisplay), any(), any(), any()) } just Runs
        every { projectionPlatform.setSurface(refEq(virtualDisplay), any()) } answers {
            surfaceOfferProbe.get()?.set(true)
            val surface = secondArg<Surface>()
            synchronized(targetGate) {
                attachedSurface = surface
                attachedSurfaceTexture = checkNotNull(surfaceTexturesBySurface[surface])
            }
        }
        every { projectionPlatform.setSurface(refEq(virtualDisplay), isNull()) } answers {
            surfaceOfferProbe.get()?.set(true)
            synchronized(targetGate) {
                attachedSurface = null
                attachedSurfaceTexture = null
            }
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
        }
        every { glesPlatform.bindTexture(any(), any()) } just Runs
        every { glesPlatform.texParameter(any(), any(), any()) } just Runs
        every { glesPlatform.texImage2D(any(), any()) } just Runs
        every { glesPlatform.genFramebuffers(any()) } answers {
            firstArg<IntArray>()[0] = (201 + generatedFramebufferCount++)
        }
        every { glesPlatform.deleteTextures(any()) } just Runs
        every { glesPlatform.deleteFramebuffers(any()) } just Runs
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
            readProbe.get()?.set(true)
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
            val name = firstArg<Int>()
            if (name != initialOesTextureName) nextSurfaceTextureCreationFailure.getAndSet(null)?.let { throw it }
            synchronized(targetGate) {
                assertFalse(name in targetTextures, "Reused OES texture name $name")
                // Only successful allocations consume the named handles used by resize and retry tests.
                val texture = when (targetTextures.size) {
                    0 -> initialSurfaceTexture
                    1 -> replacementSurfaceTexture
                    else -> mockk<SurfaceTexture>()
                }
                targetTextures[name] = texture
                texture
            }
        }
        every { targetPlatform.setDefaultBufferSize(any(), any(), any()) } just Runs
        every { targetPlatform.createSurface(any()) } answers {
            val texture = firstArg<SurfaceTexture>()
            synchronized(targetGate) {
                assertTrue(targetTextures.values.any { it === texture }, "Unknown SurfaceTexture")
                assertFalse(surfaceTexturesBySurface.containsValue(texture), "SurfaceTexture already has a Surface")
                val surface = when {
                    texture === initialSurfaceTexture -> initialSurface
                    texture === replacementSurfaceTexture -> replacementSurface
                    else -> mockk<Surface>()
                }
                surfaceTexturesBySurface[surface] = texture
                surface
            }
        }
        every { targetPlatform.setFrameListener(any(), any(), any()) } answers {
            val texture = firstArg<SurfaceTexture>()
            val listener = secondArg<SurfaceTexture.OnFrameAvailableListener>()
            synchronized(targetGate) {
                assertTrue(surfaceTexturesBySurface.containsValue(texture), "Unknown listener target")
                assertFalse(frameListeners.containsKey(texture), "SurfaceTexture already has a frame listener")
                assertTrue(frameListeners.values.none { it.listener === listener }, "Frame listener already registered")
                frameListeners[texture] = FrameListenerRegistration(listener, thirdArg())
            }
        }
        every { targetPlatform.updateTexImage(any()) } answers {
            readProbe.get()?.set(true)
            val surfaceTexture = firstArg<SurfaceTexture>()
            synchronized(targetGate) {
                check(surfaceTexture === attachedSurfaceTexture) { "Readback targeted a detached SurfaceTexture" }
                latchedFrame = checkNotNull(offeredFrames[surfaceTexture])
            }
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
        every { targetPlatform.clearFrameListener(any()) } answers {
            val texture = firstArg<SurfaceTexture>()
            synchronized(targetGate) {
                frameListeners.remove(texture)
                offeredFrames.remove(texture)
            }
        }
        every { targetPlatform.releaseSurface(any()) } just Runs
        every { targetPlatform.releaseSurfaceTexture(any()) } just Runs
    }
}
