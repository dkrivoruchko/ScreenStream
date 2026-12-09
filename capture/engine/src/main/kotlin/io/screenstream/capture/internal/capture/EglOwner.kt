package io.screenstream.capture.internal.capture

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import io.screenstream.capture.ScreenCaptureProblem

/**
 * Verifies the exact display, context, and read and draw surfaces at initial bind. Later GLES groups check the
 * recorded binding, graphics health, and binding thread. Inline callbacks can change the current context, so
 * [requireCurrentBinding] rechecks the tuple before Apply and GL retirement, before latching a Read, and before
 * accepting its filled result. [runGlesGroup] checks each ordinary outcome with one GL error probe. Group
 * failure makes the context unusable. A contained command [Exception] takes precedence over the probe, and
 * [CaptureBoundaryFailure] keeps its problem. A throwable that escapes the commands or postprobe before group
 * settlement makes the graph unusable and propagates unchanged.
 *
 * Each instance owns at most one EGL context lifetime. Once binding is attempted, context and pbuffer destruction
 * require unbind proof from the binding thread. [close] reports cleanup failure and retained resources
 * separately. Each eligible release is attempted at most once, and denying display initialization release is
 * permanent.
 */
internal class EglOwner(
    private val egl: EglPlatform = AndroidEglPlatform,
    private val gl: GlesPlatform = AndroidGlesPlatform,
) {
    internal class EglRetirementOutcome(
        internal val cleanupFailure: Throwable?,
        internal val residue: Throwable?,
        internal val namespaceDestroyedProof: GLNamespaceDestroyedProof?,
    )

    internal class GLNameResidue(private val owner: EglOwner, internal val cause: Throwable) {
        internal fun belongsTo(expected: EglOwner): Boolean = owner === expected
    }

    /** Evidence that this owner destroyed its exact context. Android surfaces and listeners require separate evidence. */
    internal class GLNamespaceDestroyedProof(
        private val owner: EglOwner,
    ) {
        internal fun retires(residue: GLNameResidue): Boolean = residue.belongsTo(owner)

        internal fun matches(expected: EglOwner): Boolean = owner === expected
    }

    internal enum class FragmentPrecision { High, Medium, }

    private class GLCapabilities(
        val maxWidthPx: Int,
        val maxHeightPx: Int,
        val fragmentPrecision: FragmentPrecision,
    )

    private class EglErrorException(message: String, errorCode: Int?) :
        Exception(if (errorCode == null) message else "$message with EGL error 0x${errorCode.toString(16)}")

    private class GLErrorException(phase: String, errorCode: Int) :
        Exception("$phase observed GL error 0x${errorCode.toString(16)}")

    private enum class Integrity { Healthy, Unusable, Destroyed, }

    private enum class BindingState { NeverAttempted, InitialBindEntered, Current, UnbindAttempted, Unbound, }

    private enum class ResourceRetirementState {
        Absent, Owned, Attempted, Retired;

        val isAbsentOrRetired: Boolean get() = this == Absent || this == Retired
    }

    private enum class DisplayInitializationState { Absent, AcquisitionEntered, Acquired, ReleaseDenied, ReleaseAttempted, Released, }

    private enum class ThreadLocalReleaseState { Blocked, Eligible, Attempted, Released, }

    private val namespaceDestroyedProof = GLNamespaceDestroyedProof(this)
    private var openAttempted = false
    private var displayInitialization = DisplayInitializationState.Absent
    private var displayInitializationReleaseFailure: Throwable? = null
    private var capabilities: GLCapabilities? = null
    private var display: EGLDisplay? = null
    private var context: EGLContext? = null
    private var pbuffer: EGLSurface? = null
    private var integrity: Integrity? = null
    private var bindingState = BindingState.NeverAttempted
    private var contextRetirement = ResourceRetirementState.Absent
    private var pbufferRetirement = ResourceRetirementState.Absent
    private var eglThreadReleaseState = ThreadLocalReleaseState.Blocked
    private var bindingThread: Thread? = null
    private var unbindFailure: Throwable? = null
    private var contextDestroyFailure: Throwable? = null
    private var pbufferDestroyFailure: Throwable? = null
    private var eglThreadReleaseFailure: Throwable? = null

    internal val isHealthy: Boolean
        get() = integrity == Integrity.Healthy

    internal fun open(): FragmentPrecision {
        check(!openAttempted) { "EGL open was already attempted" }
        openAttempted = true
        val eglDisplay = egl.getDefaultDisplay()
        if (eglDisplay === EGL14.EGL_NO_DISPLAY) {
            val errorCode = egl.getError().takeUnless { it == EGL14.EGL_SUCCESS }
            failEgl("eglGetDisplay returned EGL_NO_DISPLAY", errorCode)
        }
        display = eglDisplay
        displayInitialization = DisplayInitializationState.AcquisitionEntered
        if (!egl.initialize(eglDisplay)) {
            displayInitialization = DisplayInitializationState.Absent
            failEgl("eglInitialize failed")
        }
        displayInitialization = DisplayInitializationState.Acquired
        val attributes = intArrayOf(
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_CONFORMANT, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_DEPTH_SIZE, 0,
            EGL14.EGL_STENCIL_SIZE, 0,
            EGL14.EGL_NONE,
        )
        val chosenConfigs = arrayOfNulls<EGLConfig>(1)
        val chosenConfigCount = intArrayOf(-1)
        if (!egl.chooseConfig(eglDisplay, attributes, chosenConfigs, chosenConfigCount)) {
            failEgl("eglChooseConfig failed")
        }
        val selectedConfig = when (val count = chosenConfigCount[0]) {
            0 -> throw CaptureBoundaryFailure(
                problem = ScreenCaptureProblem.CaptureUnavailable,
                physicalCause = CapturePhysicalException("No EGL config matches the ES2 RGBA8888 pbuffer request"),
            )

            1 -> chosenConfigs[0] ?: failInternal("eglChooseConfig reported one config without returning it")
            else -> failInternal("eglChooseConfig returned an invalid config count ($count)")
        }

        val createdContext = egl.createContext(
            eglDisplay,
            selectedConfig,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
        ).also { returnedContext ->
            if (returnedContext === EGL14.EGL_NO_CONTEXT) failEgl("eglCreateContext failed")
            context = returnedContext
            contextRetirement = ResourceRetirementState.Owned
        }

        val createdPbuffer = egl.createPbufferSurface(
            eglDisplay,
            selectedConfig,
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE),
        ).also { returnedPbuffer ->
            if (returnedPbuffer === EGL14.EGL_NO_SURFACE) failEgl("eglCreatePbufferSurface failed")
            pbuffer = returnedPbuffer
            pbufferRetirement = ResourceRetirementState.Owned
        }

        bindingThread = Thread.currentThread()
        bindingState = BindingState.InitialBindEntered
        if (!egl.makeCurrent(eglDisplay, createdPbuffer, createdContext)) failEgl("eglMakeCurrent failed")
        requireCurrentTuple(
            eglDisplay,
            createdContext,
            createdPbuffer,
            "eglMakeCurrent did not install the exact owned display/context/pbuffer tuple",
        )
        bindingState = BindingState.Current
        integrity = Integrity.Healthy
        return queryAndCacheCapabilities().fragmentPrecision
    }

    private fun requireRecordedBindingOnCurrentThread() {
        if (integrity != Integrity.Healthy) failInternal("EGL context integrity is not healthy")
        if ((bindingState != BindingState.Current) || (bindingThread !== Thread.currentThread())) {
            failInternal("EGL binding is not validated on the Capture thread")
        }
    }

    internal fun requireCurrentBinding(rebindToCheckContextLoss: Boolean = false) {
        requireRecordedBindingOnCurrentThread()
        try {
            val ownedDisplay = checkNotNull(display)
            val ownedContext = checkNotNull(context)
            val ownedPbuffer = checkNotNull(pbuffer)
            val failureMessage = "Current EGL binding does not match the owned display, context and pbuffer"
            requireCurrentTuple(ownedDisplay, ownedContext, ownedPbuffer, failureMessage)
            if (!rebindToCheckContextLoss) return
            if (!egl.makeCurrent(ownedDisplay, ownedPbuffer, ownedContext)) {
                markUnusable()
                throw CaptureBoundaryFailure(
                    problem = ScreenCaptureProblem.InternalFailure,
                    physicalCause = EglErrorException("eglMakeCurrent readback check failed", egl.getError()),
                )
            }
            requireCurrentTuple(ownedDisplay, ownedContext, ownedPbuffer, failureMessage)
        } catch (failure: Throwable) {
            markUnusable()
            throw failure
        }
    }

    private fun requireCurrentTuple(ownedDisplay: EGLDisplay, ownedContext: EGLContext, ownedPbuffer: EGLSurface, failureMessage: String) {
        if ((egl.currentDisplay != ownedDisplay) || (egl.currentContext != ownedContext) ||
            (egl.currentReadSurface != ownedPbuffer) || (egl.currentDrawSurface != ownedPbuffer)
        ) {
            failInternal(failureMessage)
        }
    }

    internal inline fun runGlesGroup(crossinline commands: (GlesPlatform) -> Boolean) {
        requireRecordedBindingOnCurrentThread()
        try {
            var commandFailure: Exception? = null
            val commandsSucceeded = try {
                commands(gl)
            } catch (failure: Exception) {
                commandFailure = failure
                false
            }
            checkGlesGroupOutcome(commandsSucceeded, commandFailure)
        } catch (failure: Throwable) {
            markUnusable()
            throw failure
        }
    }

    internal fun checkGlesGroupOutcome(commandsSucceeded: Boolean, commandFailure: Exception? = null) {
        var errorProbeFailure: Exception? = null
        val glErrorCode = try {
            gl.getError()
        } catch (failure: Exception) {
            errorProbeFailure = failure
            GLES20.GL_NO_ERROR
        }
        if ((commandFailure == null) && (errorProbeFailure == null) && (glErrorCode == GLES20.GL_NO_ERROR) && commandsSucceeded) {
            return
        }

        integrity = Integrity.Unusable
        val primaryException = commandFailure ?: errorProbeFailure
        when (primaryException) {
            is CaptureBoundaryFailure -> throw primaryException
            null -> Unit
            else -> throw CaptureBoundaryFailure(problem = ScreenCaptureProblem.InternalFailure, physicalCause = primaryException)
        }
        if (glErrorCode != GLES20.GL_NO_ERROR) {
            val problem = if (glErrorCode == GLES20.GL_OUT_OF_MEMORY) {
                ScreenCaptureProblem.ResourceExhausted
            } else {
                ScreenCaptureProblem.InternalFailure
            }
            throw CaptureBoundaryFailure(problem = problem, physicalCause = GLErrorException("GLES postprobe", glErrorCode))
        }
        failInternal("GLES group returned malformed or unsuccessful evidence")
    }

    internal fun markUnusable() {
        if (integrity == Integrity.Healthy) integrity = Integrity.Unusable
    }

    internal fun checkTargetAndOutputLimits(plan: CapturePlan) {
        val limits = capabilities ?: failInternal("GL capabilities are unavailable")
        if ((plan.minimumTargetWidthPx > limits.maxWidthPx) || (plan.minimumTargetHeightPx > limits.maxHeightPx) ||
            (plan.outputWidthPx > limits.maxWidthPx) || (plan.outputHeightPx > limits.maxHeightPx)
        ) {
            throw CaptureBoundaryFailure(
                problem = ScreenCaptureProblem.ResourceExhausted,
                physicalCause = CapturePhysicalException("Target or output dimensions exceed GL capacity"),
            )
        }
    }

    private fun queryAndCacheCapabilities(): GLCapabilities {
        val maxTextureSizePx = IntArray(1)
        val maxViewportDimensionsPx = IntArray(2)
        val highFloatRange = IntArray(2)
        val highFloatPrecision = IntArray(1)
        var selectedPrecision: FragmentPrecision? = null
        var supportsExternalImage = false
        runGlesGroup { api ->
            api.getInteger(GLES20.GL_MAX_TEXTURE_SIZE, maxTextureSizePx)
            api.getInteger(GLES20.GL_MAX_VIEWPORT_DIMS, maxViewportDimensionsPx)
            api.getFragmentHighFloatPrecisionFormat(highFloatRange, highFloatPrecision)
            val extensions = api.getExtensions() ?: return@runGlesGroup false
            if (extensions.any { it != ' ' && (it.isWhitespace() || it.isISOControl()) }) {
                return@runGlesGroup false
            }
            supportsExternalImage = EXTERNAL_IMAGE_EXTENSION in extensions.split(' ')
            selectedPrecision = when {
                (highFloatRange[0] > 0) && (highFloatRange[1] > 0) && (highFloatPrecision[0] > 0) -> FragmentPrecision.High
                (highFloatRange[0] == 0) && (highFloatRange[1] == 0) && (highFloatPrecision[0] == 0) -> FragmentPrecision.Medium
                else -> null
            }
            (maxTextureSizePx[0] > 0) && (maxViewportDimensionsPx[0] > 0) && (maxViewportDimensionsPx[1] > 0) && (selectedPrecision != null)
        }
        if (!supportsExternalImage) {
            markUnusable()
            throw CaptureBoundaryFailure(
                problem = ScreenCaptureProblem.CaptureUnavailable,
                physicalCause = CapturePhysicalException("Current GLES context lacks $EXTERNAL_IMAGE_EXTENSION"),
            )
        }
        return GLCapabilities(
            maxWidthPx = minOf(maxTextureSizePx[0], maxViewportDimensionsPx[0]),
            maxHeightPx = minOf(maxTextureSizePx[0], maxViewportDimensionsPx[1]),
            fragmentPrecision = checkNotNull(selectedPrecision),
        ).also { capabilities = it }
    }

    /**
     * Release of display initialization requires both the context and pbuffer to be absent or retired and
     * [allowInitializationRelease] to be true. Destruction of the exact context retires its GL namespace regardless
     * of pbuffer, display initialization, or EGL thread-local cleanup. Capture requests handler thread shutdown separately.
     */
    internal fun close(allowInitializationRelease: Boolean): EglRetirementOutcome {
        val ownedDisplay = display ?: return EglRetirementOutcome(cleanupFailure = null, residue = null, namespaceDestroyedProof = null)

        if ((bindingState == BindingState.InitialBindEntered) || (bindingState == BindingState.Current)) {
            if (bindingThread !== Thread.currentThread()) {
                val residue = CapturePhysicalException("EGL teardown did not run on its binding thread")
                return EglRetirementOutcome(cleanupFailure = null, residue = residue, namespaceDestroyedProof = null)
            }
            unbindFailure = try {
                bindingState = BindingState.UnbindAttempted
                bindingThread = null
                integrity = Integrity.Unusable
                if (!egl.makeCurrent(ownedDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)) {
                    throw EglErrorException("eglMakeCurrent teardown failed", egl.getError())
                }
                if (egl.currentContext !== EGL14.EGL_NO_CONTEXT) {
                    throw CapturePhysicalException("eglMakeCurrent teardown returned true without clearing the current context")
                }
                bindingState = BindingState.Unbound
                eglThreadReleaseState = ThreadLocalReleaseState.Eligible
                null
            } catch (failure: Exception) {
                failure
            }
        }
        var firstCleanupFailure = unbindFailure
        val neverAttemptedBind = bindingState == BindingState.NeverAttempted
        if (!neverAttemptedBind && (bindingState != BindingState.Unbound)) {
            val residue = unbindFailure ?: CapturePhysicalException("EGL unbind returned without proving no current context")
            return EglRetirementOutcome(cleanupFailure = firstCleanupFailure, residue = residue, namespaceDestroyedProof = null)
        }

        val ownedContext = context
        if ((ownedContext != null) && (contextRetirement == ResourceRetirementState.Owned)) {
            contextDestroyFailure = try {
                contextRetirement = ResourceRetirementState.Attempted
                if (!egl.destroyContext(ownedDisplay, ownedContext)) {
                    throw EglErrorException("eglDestroyContext failed", egl.getError())
                }
                context = null
                contextRetirement = ResourceRetirementState.Retired
                integrity = Integrity.Destroyed
                null
            } catch (failure: Exception) {
                failure
            }
        }
        firstCleanupFailure = firstCleanupFailure ?: contextDestroyFailure

        val ownedPbuffer = pbuffer
        if ((ownedPbuffer != null) && (pbufferRetirement == ResourceRetirementState.Owned)) {
            pbufferDestroyFailure = try {
                pbufferRetirement = ResourceRetirementState.Attempted
                if (!egl.destroySurface(ownedDisplay, ownedPbuffer)) {
                    throw EglErrorException("eglDestroySurface failed", egl.getError())
                }
                pbuffer = null
                pbufferRetirement = ResourceRetirementState.Retired
                null
            } catch (failure: Exception) {
                failure
            }
        }
        firstCleanupFailure = firstCleanupFailure ?: pbufferDestroyFailure

        val contextAndPbufferAbsentOrRetired = contextRetirement.isAbsentOrRetired && pbufferRetirement.isAbsentOrRetired
        if (displayInitialization == DisplayInitializationState.Acquired) {
            if (!allowInitializationRelease) {
                // This denial is final: a later close must not introduce EGL work after TLS release.
                displayInitialization = DisplayInitializationState.ReleaseDenied
            } else if (contextAndPbufferAbsentOrRetired) {
                displayInitializationReleaseFailure = try {
                    displayInitialization = DisplayInitializationState.ReleaseAttempted
                    if (!egl.releaseDisplayInitialization(ownedDisplay)) {
                        throw EglErrorException("eglTerminate failed", egl.getError())
                    }
                    displayInitialization = DisplayInitializationState.Released
                    null
                } catch (failure: Exception) {
                    failure
                }
            }
        }
        firstCleanupFailure = firstCleanupFailure ?: displayInitializationReleaseFailure

        if (eglThreadReleaseState == ThreadLocalReleaseState.Eligible) {
            eglThreadReleaseFailure = try {
                eglThreadReleaseState = ThreadLocalReleaseState.Attempted
                if (!egl.releaseThread()) {
                    throw CapturePhysicalException("eglReleaseThread returned false")
                }
                eglThreadReleaseState = ThreadLocalReleaseState.Released
                null
            } catch (failure: Exception) {
                failure
            }
        }
        firstCleanupFailure = firstCleanupFailure ?: eglThreadReleaseFailure

        val residue = when {
            (contextRetirement == ResourceRetirementState.Owned) || (contextRetirement == ResourceRetirementState.Attempted) ->
                contextDestroyFailure ?: CapturePhysicalException("EGL context remains owned")

            (pbufferRetirement == ResourceRetirementState.Owned) || (pbufferRetirement == ResourceRetirementState.Attempted) ->
                pbufferDestroyFailure ?: CapturePhysicalException("EGL pbuffer remains owned")

            (displayInitialization != DisplayInitializationState.Absent) && (displayInitialization != DisplayInitializationState.Released) ->
                displayInitializationReleaseFailure ?: CapturePhysicalException("EGL display initialization remains owned or unproved")

            !neverAttemptedBind && (eglThreadReleaseState != ThreadLocalReleaseState.Released) ->
                eglThreadReleaseFailure ?: CapturePhysicalException("EGL thread release remains unproved")

            else -> null
        }
        if (residue == null) {
            display = null
        }
        return EglRetirementOutcome(
            cleanupFailure = firstCleanupFailure,
            residue = residue,
            namespaceDestroyedProof = namespaceDestroyedProof.takeIf { integrity == Integrity.Destroyed },
        )
    }

    private fun failEgl(message: String, errorCode: Int? = egl.getError()): Nothing {
        val problem = if (errorCode == EGL14.EGL_BAD_ALLOC) {
            ScreenCaptureProblem.ResourceExhausted
        } else {
            ScreenCaptureProblem.InternalFailure
        }
        throw CaptureBoundaryFailure(problem = problem, physicalCause = EglErrorException(message, errorCode))
    }

    private fun failInternal(message: String): Nothing {
        if (integrity == Integrity.Healthy) integrity = Integrity.Unusable
        throw CaptureBoundaryFailure(problem = ScreenCaptureProblem.InternalFailure, physicalCause = CapturePhysicalException(message))
    }

    private companion object {
        private const val EXTERNAL_IMAGE_EXTENSION = "GL_OES_EGL_image_external"
    }
}
