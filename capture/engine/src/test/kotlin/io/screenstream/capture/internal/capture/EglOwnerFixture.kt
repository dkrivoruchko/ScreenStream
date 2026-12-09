package io.screenstream.capture.internal.capture

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import io.mockk.mockk
import io.screenstream.capture.ScreenCaptureProblem
import java.util.ArrayDeque
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class EglOwnerFixture(
    maxTextureSize: Int = 4_096,
    maxViewportWidth: Int = 4_096,
    maxViewportHeight: Int = 4_096,
    highFloatRange: IntArray = intArrayOf(127, 127),
    highFloatPrecision: Int = 23,
) {
    val egl = LifecycleEglPlatform()
    val gl = CapabilityGlesPlatform(
        maxTextureSize = maxTextureSize,
        maxViewportWidth = maxViewportWidth,
        maxViewportHeight = maxViewportHeight,
        highFloatRange = highFloatRange,
        highFloatPrecision = highFloatPrecision,
    )
    val owner = EglOwner(egl, gl)
    private var opening = false

    init {
        gl.beforeGlesOperation = {
            if (opening) assertNotNull(gl.nextProbe, "GLES work followed the capability error check during Open")
        }
        gl.beforeExtensionQuery = {
            assertTrue(opening, "The extension query must run during Open")
            assertTrue(egl.hasOwnedBinding(), "The extension query needs the owned current EGL binding")
        }
    }

    fun open(): EglOwner.FragmentPrecision {
        opening = true
        try {
            return owner.open().also { assertNull(gl.nextProbe, "Missing error check after capability discovery") }
        } finally {
            opening = false
        }
    }
}

internal fun openedEglFixture(): EglOwnerFixture = EglOwnerFixture().also { it.open() }

internal fun assertCleanCloseWithoutRetry(fixture: EglOwnerFixture) {
    val first = fixture.owner.close(allowInitializationRelease = true)
    val repeated = fixture.owner.close(allowInitializationRelease = true)

    assertNull(first.cleanupFailure)
    assertNull(first.residue)
    assertTrue(assertNotNull(first.namespaceDestroyedProof).matches(fixture.owner))
    assertTrue(fixture.egl.contextDestroyAttempted)
    assertTrue(fixture.egl.pbufferDestroyAttempted)
    assertTrue(fixture.egl.displayReleaseAttempted)
    assertTrue(fixture.egl.threadReleaseAttempted)
    assertNull(repeated.cleanupFailure)
    assertNull(repeated.residue)
    assertNull(repeated.namespaceDestroyedProof)
}

internal fun assertRejectsGlesWork(fixture: EglOwnerFixture) {
    val failure = assertFailsWith<CaptureBoundaryFailure> {
        fixture.owner.runGlesGroup { throw AssertionError("The unusable graph entered GLES work") }
    }
    assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
}

internal class LifecycleEglPlatform : EglPlatform {
    val ownedDisplay: EGLDisplay = mockk()
    var returnedDisplay: EGLDisplay = ownedDisplay
    val config: EGLConfig = mockk()
    val context: EGLContext = mockk()
    val pbuffer: EGLSurface = mockk()
    var configAttributes: IntArray? = null
        private set
    var contextAttributes: IntArray? = null
        private set
    var contextCreationAttempted = false
        private set
    var bindingAttempted = false
        private set
    var unbindAttempted = false
        private set
    var contextDestroyAttempted = false
        private set
    var pbufferDestroyAttempted = false
        private set
    var displayReleaseAttempted = false
        private set
    var threadReleaseAttempted = false
        private set
    var beforeGetDisplay: () -> Unit = {}
    var beforeCreateContext: () -> Unit = {}
    var currentDisplayFailure: Throwable? = null
    var chooseConfigResult = true
    var createContextResult = true
    var bindFailure: Throwable? = null
    var destroySurfaceResult = true
    var initializeResult = true
    var initializeFailure: Throwable? = null
    var displayReleaseResult = true
    var initializationReleaseFailure: Throwable? = null
    var selectedConfig: EGLConfig? = config
    var selectedConfigCount: Int? = 1
    var createdPbuffer: EGLSurface = pbuffer
    var createPbufferFailure: Throwable? = null
    var bindResult = true
    var unbindResult = true
    var unbindFailure: Throwable? = null
    var destroyContextResult = true
    var releaseThreadResult = true
    var destroyContextFailure: Throwable? = null
    var destroySurfaceFailure: Throwable? = null
    var releaseThreadFailure: Throwable? = null
    var bindCurrentDisplayOverride: EGLDisplay? = null
    var bindCurrentContextOverride: EGLContext? = null
    var bindCurrentReadSurfaceOverride: EGLSurface? = null
    var bindCurrentDrawSurfaceOverride: EGLSurface? = null
    var unbindCurrentContextOverride: EGLContext? = null
    private val errors = ArrayDeque<Int>()
    private var currentDisplayValue: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var currentContextValue: EGLContext = EGL14.EGL_NO_CONTEXT
    private var currentReadSurfaceValue: EGLSurface = EGL14.EGL_NO_SURFACE
    private var currentDrawSurfaceValue: EGLSurface = EGL14.EGL_NO_SURFACE
    private var initializationAcquired = false
    private var contextOutstanding = false
    private var pbufferOutstanding = false
    private var unbindConfirmed = false

    override val currentDisplay: EGLDisplay
        get() {
            checkThreadNotReleased()
            currentDisplayFailure?.let { throw it }
            return currentDisplayValue
        }

    override val currentContext: EGLContext
        get() {
            checkThreadNotReleased()
            if (unbindAttempted && unbindResult && currentContextValue === EGL14.EGL_NO_CONTEXT) {
                unbindConfirmed = true
            }
            return currentContextValue
        }

    override val currentReadSurface: EGLSurface
        get() {
            checkThreadNotReleased()
            return currentReadSurfaceValue
        }

    override val currentDrawSurface: EGLSurface
        get() {
            checkThreadNotReleased()
            return currentDrawSurfaceValue
        }

    fun hasOwnedBinding(): Boolean = currentDisplayValue === ownedDisplay && currentContextValue === context &&
            currentReadSurfaceValue === pbuffer && currentDrawSurfaceValue === pbuffer

    fun enqueueError(value: Int) {
        errors.addLast(value)
    }

    override fun getDefaultDisplay(): EGLDisplay {
        checkThreadNotReleased()
        beforeGetDisplay()
        return returnedDisplay
    }

    override fun initialize(display: EGLDisplay): Boolean {
        checkThreadNotReleased()
        assertSame(ownedDisplay, display)
        initializeFailure?.let { throw it }
        initializationAcquired = initializeResult
        return initializeResult
    }

    override fun chooseConfig(
        display: EGLDisplay,
        attributes: IntArray,
        configs: Array<EGLConfig?>,
        count: IntArray,
    ): Boolean {
        checkThreadNotReleased()
        assertSame(ownedDisplay, display)
        configAttributes = attributes.copyOf()
        if (!chooseConfigResult) return false
        configs[0] = selectedConfig
        selectedConfigCount?.let { count[0] = it }
        return true
    }

    override fun createContext(display: EGLDisplay, config: EGLConfig, attributes: IntArray): EGLContext {
        checkThreadNotReleased()
        beforeCreateContext()
        contextCreationAttempted = true
        assertSame(ownedDisplay, display)
        assertSame(this.config, config)
        contextAttributes = attributes.copyOf()
        if (!createContextResult) return EGL14.EGL_NO_CONTEXT
        contextOutstanding = true
        return context
    }

    override fun createPbufferSurface(display: EGLDisplay, config: EGLConfig, attributes: IntArray): EGLSurface {
        checkThreadNotReleased()
        assertSame(ownedDisplay, display)
        assertSame(this.config, config)
        createPbufferFailure?.let { throw it }
        pbufferOutstanding = createdPbuffer !== EGL14.EGL_NO_SURFACE
        return createdPbuffer
    }

    override fun makeCurrent(display: EGLDisplay, surface: EGLSurface, context: EGLContext): Boolean {
        checkThreadNotReleased()
        assertSame(ownedDisplay, display)
        if (context === EGL14.EGL_NO_CONTEXT) {
            assertTrue(bindingAttempted, "Unbinding without a binding attempt")
            assertFalse(unbindAttempted, "Unbind was retried")
            assertSame(EGL14.EGL_NO_SURFACE, surface)
            unbindAttempted = true
            unbindFailure?.let { throw it }
            if (unbindResult) {
                currentDisplayValue = EGL14.EGL_NO_DISPLAY
                currentContextValue = unbindCurrentContextOverride ?: EGL14.EGL_NO_CONTEXT
                currentReadSurfaceValue = EGL14.EGL_NO_SURFACE
                currentDrawSurfaceValue = EGL14.EGL_NO_SURFACE
            }
            return unbindResult
        }
        assertSame(this.context, context)
        assertSame(pbuffer, surface)
        bindingAttempted = true
        bindFailure?.let { throw it }
        if (bindResult) {
            currentDisplayValue = bindCurrentDisplayOverride ?: display
            currentContextValue = bindCurrentContextOverride ?: context
            currentReadSurfaceValue = bindCurrentReadSurfaceOverride ?: surface
            currentDrawSurfaceValue = bindCurrentDrawSurfaceOverride ?: surface
        }
        return bindResult
    }

    override fun destroyContext(display: EGLDisplay, context: EGLContext): Boolean {
        checkThreadNotReleased()
        requireConfirmedUnbindIfNeeded()
        assertSame(ownedDisplay, display)
        assertSame(this.context, context)
        assertTrue(contextOutstanding, "No context was acquired")
        assertFalse(contextDestroyAttempted, "Context destruction was retried")
        contextDestroyAttempted = true
        destroyContextFailure?.let { throw it }
        if (destroyContextResult) contextOutstanding = false
        return destroyContextResult
    }

    override fun destroySurface(display: EGLDisplay, surface: EGLSurface): Boolean {
        checkThreadNotReleased()
        requireConfirmedUnbindIfNeeded()
        assertSame(ownedDisplay, display)
        assertSame(pbuffer, surface)
        assertTrue(pbufferOutstanding, "No pbuffer was acquired")
        assertFalse(pbufferDestroyAttempted, "Pbuffer destruction was retried")
        pbufferDestroyAttempted = true
        destroySurfaceFailure?.let { throw it }
        if (destroySurfaceResult) pbufferOutstanding = false
        return destroySurfaceResult
    }

    override fun releaseDisplayInitialization(display: EGLDisplay): Boolean {
        checkThreadNotReleased()
        assertSame(ownedDisplay, display)
        assertTrue(initializationAcquired, "No display initialization was acquired")
        assertFalse(contextOutstanding || pbufferOutstanding, "Display release preceded destruction")
        assertFalse(displayReleaseAttempted, "Display release was retried")
        displayReleaseAttempted = true
        initializationReleaseFailure?.let { throw it }
        return displayReleaseResult
    }

    override fun releaseThread(): Boolean {
        checkThreadNotReleased()
        requireConfirmedUnbindIfNeeded()
        assertTrue(bindingAttempted, "Thread release without a binding attempt")
        threadReleaseAttempted = true
        releaseThreadFailure?.let { throw it }
        return releaseThreadResult
    }

    override fun getError(): Int {
        checkThreadNotReleased()
        return errors.pollFirst() ?: EGL14.EGL_SUCCESS
    }

    private fun checkThreadNotReleased() {
        assertFalse(threadReleaseAttempted, "An EGL operation followed thread release")
    }

    private fun requireConfirmedUnbindIfNeeded() {
        assertTrue(!bindingAttempted || unbindConfirmed, "Retirement preceded confirmation of unbinding")
    }
}

// Only capability discovery and error probes are needed by this suite.
internal class CapabilityGlesPlatform(
    private val maxTextureSize: Int,
    private val maxViewportWidth: Int,
    private val maxViewportHeight: Int,
    highFloatRange: IntArray,
    private val highFloatPrecision: Int,
) : GlesPlatform by GraphicsTestGlesPlatform() {
    private val highFloatRange = highFloatRange.copyOf()

    var extensionError = GLES20.GL_NO_ERROR
    private var extensionsQueried = false
    var nextProbe: (() -> Int)? = {
        assertTrue(extensionsQueried, "The capability error check preceded the extension query")
        extensionError
    }
    var beforeGlesOperation: () -> Unit = {}
    var beforeExtensionQuery: () -> Unit = {}

    override fun getError(): Int {
        beforeGlesOperation()
        val probe = nextProbe ?: unexpected("glGetError() without a pending error check")
        // Consume the check even if the scripted probe throws.
        nextProbe = null
        return probe()
    }

    var extensionString: String? = "GL_OES_EGL_image_external"

    override fun getExtensions(): String? {
        beforeGlesOperation()
        beforeExtensionQuery()
        extensionsQueried = true
        return extensionString
    }

    override fun getInteger(name: Int, values: IntArray) {
        beforeGlesOperation()
        when (name) {
            GLES20.GL_MAX_TEXTURE_SIZE -> values[0] = maxTextureSize
            GLES20.GL_MAX_VIEWPORT_DIMS -> {
                values[0] = maxViewportWidth
                values[1] = maxViewportHeight
            }

            else -> unexpected("getInteger($name)")
        }
    }

    override fun getFragmentHighFloatPrecisionFormat(range: IntArray, precision: IntArray) {
        beforeGlesOperation()
        range[0] = highFloatRange[0]
        range[1] = highFloatRange[1]
        precision[0] = highFloatPrecision
    }

    private fun unexpected(operation: String): Nothing =
        throw AssertionError("Unexpected GLES call: $operation")
}
