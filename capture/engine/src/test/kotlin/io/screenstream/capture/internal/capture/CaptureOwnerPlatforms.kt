package io.screenstream.capture.internal.capture

import android.graphics.SurfaceTexture
import android.hardware.DataSpace
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.opengl.EGL14
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.os.Handler
import android.view.Surface
import io.mockk.mockk
import java.nio.Buffer
import kotlin.test.assertEquals
import kotlin.test.assertSame

internal data class DisplayConfiguration(val widthPx: Int, val heightPx: Int, val densityDpi: Int)

internal class CaptureOwnerProjectionPlatform(
    private val projection: MediaProjection,
    private val retirement: MutableList<RetirementEvent>,
) : ProjectionPlatform {
    private val display: VirtualDisplay = mockk()
    val surfacesAtResize = mutableListOf<Surface>()
    val explicitlyDetachedSurfaces = mutableListOf<Surface>()
    val offeredSurfaces = mutableListOf<Surface>()
    val creationRequests = mutableListOf<DisplayConfiguration>()
    val registeredCallbacks = mutableListOf<MediaProjection.Callback>()
    val registeredCallback get() = registeredCallbacks.single()
    val initialAttachment get() = offeredSurfaces.firstOrNull()
    val replacementSurfaceCount get() = offeredSurfaces.drop(1).size
    val resizeCount get() = surfacesAtResize.size
    val detachSurfaceCount get() = explicitlyDetachedSurfaces.size
    val releaseAttempts get() = retirement.count { it == RetirementEvent.DisplayReleaseAttempted }
    var unregisterAttempts = 0
        private set
    var stopCount = 0
        private set
    var configuredDisplay: DisplayConfiguration? = null
        private set
    var attachedSurface: Surface? = null
        private set
    var createDisplay: () -> VirtualDisplay? = { display }
    var onInitialSurfaceOffered: (() -> Unit)? = null
    var onReplacementEntered: (() -> Unit)? = null
    var onResizeEntered: (() -> Unit)? = null
    var onReleaseEntered: (() -> Unit)? = null
    var onUnregister: (() -> Unit)? = null
    var resizeFailure: Exception? = null
    var replacementFailure: Exception? = null
    var releaseFailure: Exception? = null
    var unregisterFailure: Exception? = null

    override fun registerCallback(projection: MediaProjection, callback: MediaProjection.Callback, handler: Handler) {
        assertSame(this.projection, projection)
        registeredCallbacks += callback
    }

    override fun createVirtualDisplay(projection: MediaProjection, widthPx: Int, heightPx: Int, densityDpi: Int): VirtualDisplay? {
        assertSame(this.projection, projection)
        assertEquals(1, registeredCallbacks.size, "The projection callback must be registered before display creation")
        val request = DisplayConfiguration(widthPx, heightPx, densityDpi)
        creationRequests += request
        return createDisplay()?.also { configuredDisplay = request }
    }

    override fun resize(display: VirtualDisplay, widthPx: Int, heightPx: Int, densityDpi: Int) {
        assertSame(this.display, display)
        surfacesAtResize += checkNotNull(attachedSurface)
        // A platform call can change the configuration before it throws.
        configuredDisplay = DisplayConfiguration(widthPx, heightPx, densityDpi)
        onResizeEntered?.invoke()
        resizeFailure?.let { throw it }
    }

    override fun setSurface(display: VirtualDisplay, surface: Surface?) {
        assertSame(this.display, display)
        if (surface == null) {
            explicitlyDetachedSurfaces += checkNotNull(attachedSurface)
            attachedSurface = null
            retirement += RetirementEvent.DisplayDetached
            return
        }
        check(configuredDisplay != null)
        offeredSurfaces += surface
        attachedSurface = surface
        if (offeredSurfaces.size == 1) {
            onInitialSurfaceOffered?.invoke()
        } else {
            onReplacementEntered?.invoke()
            replacementFailure?.let { throw it }
        }
    }

    override fun release(display: VirtualDisplay) {
        assertSame(this.display, display)
        retirement += RetirementEvent.DisplayReleaseAttempted
        onReleaseEntered?.invoke()
        releaseFailure?.let { throw it }
        attachedSurface = null
        retirement += RetirementEvent.DisplayReleased
    }

    override fun unregisterCallback(projection: MediaProjection, callback: MediaProjection.Callback) {
        assertSame(this.projection, projection)
        assertSame(registeredCallback, callback)
        unregisterAttempts++
        onUnregister?.invoke()
        unregisterFailure?.let { throw it }
        retirement += RetirementEvent.Unregistered
    }

    override fun stop(projection: MediaProjection) {
        assertSame(this.projection, projection)
        stopCount++
        retirement += RetirementEvent.ProjectionStopped
    }
}

internal data class BufferSize(val texture: SurfaceTexture, val widthPx: Int, val heightPx: Int)

internal class CaptureOwnerTargetPlatform(private val retirement: MutableList<RetirementEvent>) : TargetPlatform {
    internal class FrameListenerRegistration(val listener: SurfaceTexture.OnFrameAvailableListener, val handler: Handler)

    internal class Target {
        val texture: SurfaceTexture = mockk()
        val surface: Surface = mockk()
        var textureName = 0
        var registration: FrameListenerRegistration? = null
        var onListenerInstalled: (() -> Unit)? = null
        var onClear: (() -> Unit)? = null
        var clearAttempts = 0
        var surfaceCreationFailure: Exception? = null
        var surfaceReleaseFailure: Exception? = null
        var textureReleaseFailure: Exception? = null
    }

    val initial = Target()
    val candidate = Target()
    private val targets = mutableListOf(initial, candidate)
    private var next = 0
    val createdSurfaceTextures = mutableListOf<SurfaceTexture>()
    val configuredBufferSizes = mutableListOf<BufferSize>()
    val surfaceReleaseAttempts = mutableListOf<Surface>()
    val releasedSurfaces = mutableListOf<Surface>()
    val surfaceTextureReleaseAttempts = mutableListOf<SurfaceTexture>()
    val releasedSurfaceTextures = mutableListOf<SurfaceTexture>()
    val latchAttempts = mutableListOf<SurfaceTexture>()
    val frameAccesses = mutableListOf<SurfaceTexture>()
    var dataSpace = DataSpace.DATASPACE_SRGB
    var onCreateSurfaceTexture: (() -> Unit)? = null
    var onConfigureBuffer: (() -> Unit)? = null
    var onLatch: (() -> Unit)? = null
    var onTransform: ((FloatArray) -> Unit)? = null
    var onDataSpace: (() -> Unit)? = null

    private fun target(texture: SurfaceTexture) = targets.single { it.texture === texture }

    // Retain the original registration to simulate callbacks queued before listener removal.
    fun registrationFor(texture: SurfaceTexture) = checkNotNull(target(texture).registration)

    fun listenerFor(texture: SurfaceTexture) = registrationFor(texture).listener

    override fun createSurfaceTexture(oesTextureName: Int): SurfaceTexture {
        val target = targets.getOrNull(next) ?: Target().also { targets += it }
        next++
        check(oesTextureName != 0 && targets.none { it.textureName == oesTextureName })
        target.textureName = oesTextureName
        onCreateSurfaceTexture?.invoke()
        createdSurfaceTextures += target.texture
        return target.texture
    }

    override fun setDefaultBufferSize(surfaceTexture: SurfaceTexture, widthPx: Int, heightPx: Int) {
        configuredBufferSizes += BufferSize(surfaceTexture, widthPx, heightPx)
        onConfigureBuffer?.invoke()
    }

    override fun createSurface(surfaceTexture: SurfaceTexture): Surface {
        val target = target(surfaceTexture)
        target.surfaceCreationFailure?.let { throw it }
        return target.surface
    }

    override fun setFrameListener(surfaceTexture: SurfaceTexture, listener: SurfaceTexture.OnFrameAvailableListener, handler: Handler) {
        val target = target(surfaceTexture)
        target.registration = FrameListenerRegistration(listener, handler)
        target.onListenerInstalled?.invoke()
    }

    override fun clearFrameListener(surfaceTexture: SurfaceTexture) {
        val target = target(surfaceTexture)
        target.clearAttempts++
        target.onClear?.invoke()
        retirement += RetirementEvent.ListenerCleared
    }

    override fun updateTexImage(surfaceTexture: SurfaceTexture) {
        frameAccesses += surfaceTexture
        latchAttempts += surfaceTexture
        onLatch?.invoke()
    }

    override fun getTransformMatrix(surfaceTexture: SurfaceTexture, destination: FloatArray) {
        frameAccesses += surfaceTexture
        destination.fill(0f)
        for (index in 0..15 step 5) destination[index] = 1f
        onTransform?.invoke(destination)
    }

    override fun dataSpace(surfaceTexture: SurfaceTexture): Int {
        frameAccesses += surfaceTexture
        onDataSpace?.invoke()
        return dataSpace
    }

    override fun releaseSurface(surface: Surface) {
        surfaceReleaseAttempts += surface
        targets.single { it.surface === surface }.surfaceReleaseFailure?.let { throw it }
        releasedSurfaces += surface
        retirement += RetirementEvent.SurfaceReleased
    }

    override fun releaseSurfaceTexture(surfaceTexture: SurfaceTexture) {
        surfaceTextureReleaseAttempts += surfaceTexture
        target(surfaceTexture).textureReleaseFailure?.let { throw it }
        releasedSurfaceTextures += surfaceTexture
        retirement += RetirementEvent.TextureReleased
    }
}

/** Record successful EGL returns. Disturb only the reported current binding, leaving the owned handles intact. */
internal class CaptureOwnerEglPlatform(
    private val retirement: MutableList<RetirementEvent>,
    val binding: GraphicsTestEglPlatform = GraphicsTestEglPlatform(),
) : EglPlatform by binding {
    var nextBindingFailure: Exception? = null
    override val currentDisplay: EGLDisplay
        get() {
            nextBindingFailure?.let {
                nextBindingFailure = null
                throw it
            }
            return binding.currentDisplay
        }

    override fun makeCurrent(display: EGLDisplay, surface: EGLSurface, context: EGLContext): Boolean =
        binding.makeCurrent(display, surface, context).also {
            if (it && context === EGL14.EGL_NO_CONTEXT) retirement += RetirementEvent.Unbound
        }

    override fun destroyContext(display: EGLDisplay, context: EGLContext): Boolean =
        binding.destroyContext(display, context).also { if (it) retirement += RetirementEvent.ContextDestroyed }

    override fun destroySurface(display: EGLDisplay, surface: EGLSurface): Boolean =
        binding.destroySurface(display, surface).also { if (it) retirement += RetirementEvent.PbufferDestroyed }

    override fun releaseDisplayInitialization(display: EGLDisplay): Boolean =
        binding.releaseDisplayInitialization(display).also { if (it) retirement += RetirementEvent.InitializationReleased }

    override fun releaseThread(): Boolean =
        binding.releaseThread().also { if (it) retirement += RetirementEvent.ThreadReleased }
}

internal class CaptureOwnerGlesPlatform(
    val graphics: GraphicsTestGlesPlatform = GraphicsTestGlesPlatform(),
) : GlesPlatform by graphics {
    val textureDeletionAttempts = mutableListOf<Int>()
    val outputTextures = mutableListOf<Int>()
    var nextAllocationReturnsName = true
    var nextAllocationError = GLES20.GL_NO_ERROR
    var deletionError: (Int) -> Int = { GLES20.GL_NO_ERROR }
    var extensionString = "GL_OES_EGL_image_external"
    var readbackAttempts = 0
        private set

    override fun getExtensions(): String = extensionString

    override fun genTextures(names: IntArray) {
        if (nextAllocationReturnsName) graphics.genTextures(names) else names[0] = 0
        // Output replacement deletes and allocates in one group. Keep the first error until getError.
        if (graphics.nextError == GLES20.GL_NO_ERROR) graphics.nextError = nextAllocationError
        nextAllocationReturnsName = true
        nextAllocationError = GLES20.GL_NO_ERROR
    }

    override fun deleteTextures(names: IntArray) {
        textureDeletionAttempts += names[0]
        val failure = deletionError(names[0])
        if (failure == GLES20.GL_NO_ERROR) graphics.deleteTextures(names) else graphics.nextError = failure
    }

    override fun framebufferTexture2D(texture: Int) {
        outputTextures += texture
        graphics.framebufferTexture2D(texture)
    }

    override fun readPixels(widthPx: Int, heightPx: Int, readbackBuffer: Buffer) {
        readbackAttempts++
        graphics.readPixels(widthPx, heightPx, readbackBuffer)
    }
}
