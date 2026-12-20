package io.screenstream.capture.internal.capture

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import io.mockk.mockk
import io.screenstream.capture.ColorMode
import io.screenstream.capture.ImageRect
import io.screenstream.capture.Mirror
import io.screenstream.capture.Rotation
import io.screenstream.capture.sink.Rgba8888Layout
import java.nio.Buffer
import java.nio.ByteBuffer
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class GraphicsTestEglPlatform : EglPlatform {
    private val display: EGLDisplay = mockk()
    private val config: EGLConfig = mockk()
    private val context: EGLContext = mockk()
    private val surface: EGLSurface = mockk()
    override var currentDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    override var currentContext: EGLContext = EGL14.EGL_NO_CONTEXT
    override var currentReadSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    override var currentDrawSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    var readbackBindingError = EGL14.EGL_SUCCESS
    var afterReadbackProbe: () -> Unit = {}

    fun restoreOwnedBinding() {
        currentDisplay = display
        currentContext = context
        currentReadSurface = surface
        currentDrawSurface = surface
    }

    override fun getDefaultDisplay(): EGLDisplay = display

    override fun initialize(display: EGLDisplay): Boolean {
        assertSame(this.display, display)
        return true
    }

    override fun chooseConfig(
        display: EGLDisplay,
        attributes: IntArray,
        configs: Array<EGLConfig?>,
        count: IntArray,
    ): Boolean {
        assertSame(this.display, display)
        configs[0] = config
        count[0] = 1
        return true
    }

    override fun createContext(display: EGLDisplay, config: EGLConfig, attributes: IntArray): EGLContext {
        assertSame(this.display, display)
        assertSame(this.config, config)
        return context
    }

    override fun createPbufferSurface(display: EGLDisplay, config: EGLConfig, attributes: IntArray): EGLSurface {
        assertSame(this.display, display)
        assertSame(this.config, config)
        return surface
    }

    override fun makeCurrent(display: EGLDisplay, surface: EGLSurface, context: EGLContext): Boolean {
        assertSame(this.display, display)
        if (context === EGL14.EGL_NO_CONTEXT) {
            assertSame(EGL14.EGL_NO_SURFACE, surface)
            currentDisplay = EGL14.EGL_NO_DISPLAY
            currentContext = EGL14.EGL_NO_CONTEXT
            currentReadSurface = EGL14.EGL_NO_SURFACE
            currentDrawSurface = EGL14.EGL_NO_SURFACE
        } else {
            assertSame(this.surface, surface)
            assertSame(this.context, context)
            val isReadbackProbe = currentContext === context
            if (isReadbackProbe && readbackBindingError != EGL14.EGL_SUCCESS) return false
            restoreOwnedBinding()
            if (isReadbackProbe) afterReadbackProbe()
        }
        return true
    }

    override fun destroyContext(display: EGLDisplay, context: EGLContext): Boolean {
        assertSame(this.display, display)
        assertSame(this.context, context)
        return true
    }

    override fun destroySurface(display: EGLDisplay, surface: EGLSurface): Boolean {
        assertSame(this.display, display)
        assertSame(this.surface, surface)
        return true
    }

    override fun releaseDisplayInitialization(display: EGLDisplay): Boolean = true
    override fun releaseThread(): Boolean = true
    override fun getError(): Int = readbackBindingError
}

/**
 * Models GL-name lifetimes and the output attachment used for readback. Synthetic bytes distinguish the
 * latched input and row boundaries. Only the device suite exercises shaders, filtering and native transfers.
 */
internal class GraphicsTestGlesPlatform : GlesPlatform {
    internal enum class SetupFault { VertexName, FragmentName, FragmentStatus, ProgramName, Link, Uniform, TextureName, FramebufferName }

    private data class Extent(val width: Int, val height: Int)
    private class Draw(val texture: Int, val seed: Int)

    private val textureSizes = mutableMapOf<Int, Extent>()
    private var boundTexture = 0
    private var boundFramebuffer = 0
    private val framebuffers = mutableMapOf<Int, Int?>()
    private var pendingDraw: Draw? = null
    private var viewport: Extent? = null
    private var packed = false
    private var fragmentShader = 0
    var setupFault: SetupFault? = null
    var beforePlanUniformUpload: () -> Unit = {}
    var afterFirstPixel: () -> Unit = {}

    val hasLiveFramebuffers: Boolean get() = framebuffers.isNotEmpty()

    private class Program {
        val attachedShaders = mutableSetOf<Int>()
        var linked = false
        var deletePending = false
    }

    private var nextName = 1
    private val programs = mutableMapOf<Int, Program>()
    private val shadersPendingDeletion = mutableSetOf<Int>()
    val liveShaders = mutableSetOf<Int>()
    val liveTextures = mutableSetOf<Int>()
    var currentProgram = 0
        private set
    var incompleteFramebuffer = false
    var outputRedBits = 8
    var outputGreenBits: Int? = 8
    var outputBlueBits = 8
    var shaderCompiles = true
    var nextError: Int = GLES20.GL_NO_ERROR
    var shaderDeletionError: Int = GLES20.GL_NO_ERROR
    var beforeShaderCreation: () -> Unit = {}
    var beforeTextureCreation: () -> Unit = {}
    var beforeTextureBind: () -> Unit = {}
    var beforeNameDeletion: () -> Unit = {}
    var beforePackAlignment: () -> Unit = {}
    var beforeDraw: () -> Unit = {}
    var beforePixelWrite: () -> Unit = {}
    var afterPixelWrite: () -> Unit = {}
    var pixelSeed: () -> Int = { 0 }

    fun hasLiveProgram(program: Int): Boolean = program in programs

    override fun getError(): Int {
        val error = nextError
        nextError = GLES20.GL_NO_ERROR
        return error
    }

    override fun getExtensions(): String = "GL_OES_EGL_image_external"

    override fun getInteger(name: Int, values: IntArray) {
        when (name) {
            GLES20.GL_MAX_TEXTURE_SIZE -> values[0] = 4096
            GLES20.GL_MAX_VIEWPORT_DIMS -> {
                values[0] = 4096
                values[1] = 4096
            }

            GLES20.GL_RED_BITS -> values[0] = outputRedBits
            GLES20.GL_GREEN_BITS -> outputGreenBits?.let { values[0] = it }
            GLES20.GL_BLUE_BITS -> values[0] = outputBlueBits
            else -> throw AssertionError("Unexpected integer query: $name")
        }
    }

    override fun getFragmentHighFloatPrecisionFormat(range: IntArray, precision: IntArray) {
        range[0] = 127
        range[1] = 127
        precision[0] = 23
    }

    override fun genTextures(names: IntArray) {
        beforeTextureCreation()
        if (setupFault == SetupFault.TextureName) return
        names[0] = nextName++
        liveTextures += names[0]
    }

    override fun bindTexture(target: Int, texture: Int) {
        beforeTextureBind()
        assertTrue(texture in liveTextures)
        if (target == GLES20.GL_TEXTURE_2D) boundTexture = texture
    }

    override fun texParameter(target: Int, name: Int, value: Int) = Unit
    override fun texImage2D(widthPx: Int, heightPx: Int) {
        assertTrue(boundTexture in liveTextures)
        invalidateDrawFor(boundTexture)
        textureSizes[boundTexture] = Extent(widthPx, heightPx)
    }

    override fun deleteTextures(names: IntArray) {
        beforeNameDeletion()
        invalidateDrawFor(names[0])
        textureSizes.remove(names[0])
        assertTrue(liveTextures.remove(names[0]), "Deleting a texture that is no longer live")
    }

    override fun genFramebuffers(names: IntArray) {
        if (setupFault == SetupFault.FramebufferName) return
        names[0] = nextName++
        framebuffers[names[0]] = null
    }

    override fun bindFramebuffer(framebuffer: Int) {
        assertTrue(framebuffer in framebuffers)
        boundFramebuffer = framebuffer
    }

    override fun framebufferTexture2D(texture: Int) {
        assertTrue(boundFramebuffer in framebuffers)
        val previous = framebuffers.put(boundFramebuffer, texture)
        if (previous != texture) invalidateDrawFor(previous)
    }

    override fun checkFramebufferStatus(): Int =
        if (incompleteFramebuffer || attachedExtent() == null) GLES20.GL_FRAMEBUFFER_INCOMPLETE_ATTACHMENT else GLES20.GL_FRAMEBUFFER_COMPLETE

    private fun attachedExtent(): Extent? = framebuffers[boundFramebuffer]?.let { textureSizes[it] }

    private fun invalidateDrawFor(texture: Int?) {
        if (pendingDraw?.texture == texture) pendingDraw = null
    }

    override fun deleteFramebuffers(names: IntArray) {
        beforeNameDeletion()
        assertTrue(names[0] in framebuffers, "Deleting a framebuffer that is no longer live")
        invalidateDrawFor(framebuffers.remove(names[0]))
    }

    override fun createShader(type: Int): Int {
        beforeShaderCreation()
        if (type == GLES20.GL_VERTEX_SHADER && setupFault == SetupFault.VertexName) return 0
        if (type == GLES20.GL_FRAGMENT_SHADER && setupFault == SetupFault.FragmentName) return 0
        return nextName++.also {
            liveShaders += it
            if (type == GLES20.GL_FRAGMENT_SHADER) fragmentShader = it
        }
    }

    override fun shaderSource(shader: Int, source: String) = Unit
    override fun compileShader(shader: Int) = Unit

    override fun getShaderCompileStatus(shader: Int, status: IntArray) {
        // Simulate an unwritten fragment status after a successful vertex compile.
        if (shader == fragmentShader && setupFault == SetupFault.FragmentStatus) return
        status[0] = if (shaderCompiles) GLES20.GL_TRUE else GLES20.GL_FALSE
    }

    override fun deleteShader(shader: Int) {
        beforeNameDeletion()
        if (shaderDeletionError != GLES20.GL_NO_ERROR) {
            nextError = shaderDeletionError
            return
        }
        assertTrue(shader in liveShaders, "Deleting a shader that is no longer live")
        shadersPendingDeletion += shader
        retireShaderIfDetached(shader)
    }

    override fun createProgram(): Int = if (setupFault == SetupFault.ProgramName) 0 else nextName++.also { programs[it] = Program() }

    override fun attachShader(program: Int, shader: Int) {
        assertTrue(shader in liveShaders)
        programs.getValue(program).attachedShaders += shader
    }

    override fun bindAttribLocation(program: Int, index: Int, name: String) = Unit

    override fun linkProgram(program: Int) {
        val candidate = programs.getValue(program)
        candidate.linked = setupFault != SetupFault.Link && candidate.attachedShaders.isNotEmpty() &&
                liveShaders.containsAll(candidate.attachedShaders)
    }

    override fun getProgramLinkStatus(program: Int, status: IntArray) {
        status[0] = if (programs.getValue(program).linked) GLES20.GL_TRUE else GLES20.GL_FALSE
    }

    override fun getUniformLocation(program: Int, name: String): Int = if (setupFault == SetupFault.Uniform) -1 else nextName++

    override fun detachShader(program: Int, shader: Int) {
        assertTrue(programs.getValue(program).attachedShaders.remove(shader), "Detaching a shader that is not attached")
        retireShaderIfDetached(shader)
    }

    override fun deleteProgram(program: Int) {
        beforeNameDeletion()
        if (program == currentProgram) {
            programs.getValue(program).deletePending = true
        } else {
            retireProgram(program)
        }
    }

    override fun useProgram(program: Int) {
        if (program != 0) assertTrue(programs.getValue(program).linked)
        if (currentProgram != program && programs[currentProgram]?.deletePending == true) {
            retireProgram(currentProgram)
        }
        currentProgram = program
    }

    private fun retireProgram(program: Int) {
        val retired = assertNotNull(programs.remove(program), "Deleting a program that is no longer live")
        retired.attachedShaders.forEach(::retireShaderIfDetached)
    }

    private fun retireShaderIfDetached(shader: Int) {
        if (shader in shadersPendingDeletion && programs.values.none { shader in it.attachedShaders }) {
            shadersPendingDeletion.remove(shader)
            liveShaders.remove(shader)
        }
    }

    override fun viewport(widthPx: Int, heightPx: Int) {
        viewport = Extent(widthPx, heightPx)
    }

    override fun activeTexture(textureUnit: Int) = Unit
    override fun uniform1i(location: Int, value: Int) = Unit
    override fun uniform1f(location: Int, value: Float) = beforePlanUniformUpload()
    override fun uniformMatrix4fv(location: Int, values: FloatArray) = Unit
    override fun vertexAttribPointer(index: Int, values: Buffer) = Unit
    override fun enableVertexAttribArray(index: Int) = Unit
    override fun enableAllColorChannels() = Unit
    override fun setPackAlignmentToOne() {
        beforePackAlignment()
        packed = true
    }

    override fun disable(capability: Int) = Unit

    override fun drawTriangleStrip() {
        beforeDraw()
        assertEquals(assertNotNull(attachedExtent()), viewport, "Drawing must cover the active output")
        assertTrue(programs.getValue(currentProgram).linked, "Draw requires a live linked program")
        assertNull(pendingDraw, "Expected one draw per readback")
        pendingDraw = Draw(assertNotNull(framebuffers[boundFramebuffer]), pixelSeed())
    }

    override fun readPixels(widthPx: Int, heightPx: Int, readbackBuffer: Buffer) {
        val draw = assertNotNull(pendingDraw, "Readback requires a fresh draw")
        pendingDraw = null
        assertEquals(draw.texture, framebuffers[boundFramebuffer], "Readback must use the drawn texture")
        beforePixelWrite()
        val destination = readbackBuffer as ByteBuffer
        val byteCount = 4 * widthPx * heightPx
        assertEquals(Extent(widthPx, heightPx), attachedExtent(), "Readback shape must match the drawn attachment")
        assertTrue(packed && destination.isDirect && !destination.isReadOnly)
        assertTrue(destination.remaining() >= byteCount, "Pixel transfer would overrun the destination range")
        val start = destination.position()
        for (row in 0 until heightPx) {
            for (index in 0 until widthPx * 4) {
                destination.put(start + row * widthPx * 4 + index, (draw.seed + row * 16 + index).toByte())
                if (row == 0 && index == 3) afterFirstPixel()
            }
        }
        afterPixelWrite()
    }
}

internal fun graphicsTestPlan(
    widthPx: Int = 2,
    heightPx: Int = 1,
    layout: Rgba8888Layout = Rgba8888Layout.create(widthPx, heightPx),
    colorMode: ColorMode = ColorMode.Color,
): CapturePlan = CapturePlan(
    appliedSourceRect = ImageRect.create(0, 0, widthPx, heightPx),
    rotation = Rotation.Degrees0,
    mirror = Mirror.None,
    colorMode = colorMode,
    sourceWidthPx = widthPx,
    sourceHeightPx = heightPx,
    densityDpi = 1,
    targetMode = CaptureTargetMode.Full,
    minimumTargetWidthPx = widthPx,
    minimumTargetHeightPx = heightPx,
    rgbaLayout = layout,
)

internal fun destroyGraphicsTestNamespace(): EglOwner.GLNamespaceDestroyedProof {
    val owner = EglOwner(GraphicsTestEglPlatform(), GraphicsTestGlesPlatform())
    owner.open()
    val result = owner.close(allowInitializationRelease = true)
    assertNull(result.cleanupFailure)
    assertNull(result.residue)
    return assertNotNull(result.namespaceDestroyedProof)
}
