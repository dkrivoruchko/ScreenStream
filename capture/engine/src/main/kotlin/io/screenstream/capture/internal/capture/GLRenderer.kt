package io.screenstream.capture.internal.capture

import android.annotation.SuppressLint
import android.hardware.DataSpace
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Build.VERSION_CODES
import androidx.annotation.RequiresApi
import io.screenstream.capture.ColorMode
import io.screenstream.capture.Mirror
import io.screenstream.capture.Rotation
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.internal.runtime.ElapsedRealtimeClock
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * The vertex shader uses the CPU's inverse transform to map normalized output points back through mirror,
 * rotation, and crop into logical source coordinates normalized to the full source extent. The fragment
 * shader clamps logical coordinates at cut edges toward retained texel centers, subject to shader precision,
 * flips top-down Y with `1 - y`, then applies the acquired OES transform. Readback starts at the output's top row.
 * Upstream resampling still affects the result, so the clamp cannot establish a privacy boundary. The shader
 * approximates half-up RGB8 quantization and the grayscale reference at the selected precision, and writes
 * opaque alpha.
 */
internal class GLRenderer(
    private val eglOwner: EglOwner,
    private var targetOwner: TargetOwner,
    private val precision: EglOwner.FragmentPrecision,
    private val readbackClock: ElapsedRealtimeClock,
    private val platformSdkInt: Int,
) {
    internal class RetirementOutcome(
        internal val cleanupFailure: Throwable?,
        internal val residue: Throwable?,
        internal val glNameResidue: EglOwner.GLNameResidue? = null,
    )

    private enum class Retirement { Live, Attempted, Retired, }

    private enum class OutputAllocation { Failed, InsufficientColorDepth, Ready, }

    private val textureNames = IntArray(1)
    private val framebufferNames = IntArray(1)
    private val framebufferComponentBits = IntArray(1)
    private val shaderStatus = IntArray(1)
    private val programStatus = IntArray(1)
    private val surfaceTextureTransformMatrix = FloatArray(TargetPlatform.TRANSFORM_MATRIX_FLOAT_COUNT)
    private val outputToSourceMatrix = FloatArray(TargetPlatform.TRANSFORM_MATRIX_FLOAT_COUNT)
    private val positionBuffer: FloatBuffer = directFloatBuffer(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
    private val outputCoordinateBuffer: FloatBuffer = directFloatBuffer(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
    private var outputTextureName = 0
    private var framebufferName = 0
    private var pendingOutputTextureName = 0
    private var pendingFramebufferName = 0
    private var vertexShaderName = 0
    private var fragmentShaderName = 0
    private var programName = 0
    private var oesMatrixLocation = -1
    private var outputToSourceMatrixLocation = -1
    private var grayscaleLocation = -1
    private var sourceTextureLocation = -1
    private var imageMinXLocation = -1
    private var imageMaxXLocation = -1
    private var imageMinYLocation = -1
    private var imageMaxYLocation = -1
    private var outputLayout: Rgba8888Layout? = null
    private var colorMode: ColorMode = ColorMode.Color
    private var imageMinX = 0f
    private var imageMaxX = 1f
    private var imageMinY = 0f
    private var imageMaxY = 1f
    private var sourceOpportunityRestorableAfterReadFailure = true
    private var openAttempted = false
    private var retirement = Retirement.Live
    private var retirementFailure: Throwable? = null

    /**
     * After [readFrameInto] fails, this is `true` if that call stopped before attempting to latch the image.
     * Capture can use this evidence to make the reservation available again for a still-current source.
     */
    internal val canRestoreSourceOpportunityAfterReadFailure: Boolean
        get() = sourceOpportunityRestorableAfterReadFailure

    internal fun open(plan: CapturePlan) {
        check(!openAttempted) { "Renderer open was already attempted" }
        openAttempted = true
        eglOwner.checkTargetAndOutputLimits(plan)
        refreshImageParameters(plan)
        var output = OutputAllocation.Failed
        eglOwner.runGlesGroup { gl ->
            if (compileShader(gl, GLES20.GL_VERTEX_SHADER, VERTEX_SHADER) == 0) {
                return@runGlesGroup false
            }
            val source = if (precision == EglOwner.FragmentPrecision.High) FRAGMENT_SHADER_HIGHP else FRAGMENT_SHADER_MEDIUMP
            if (compileShader(gl, GLES20.GL_FRAGMENT_SHADER, source) == 0) {
                return@runGlesGroup false
            }
            val candidateProgram = gl.createProgram()
            if (candidateProgram == 0) return@runGlesGroup false
            programName = candidateProgram
            gl.attachShader(candidateProgram, vertexShaderName)
            gl.attachShader(candidateProgram, fragmentShaderName)
            gl.bindAttribLocation(candidateProgram, POSITION_ATTRIBUTE_INDEX, POSITION_ATTRIBUTE_NAME)
            gl.bindAttribLocation(candidateProgram, OUTPUT_COORDINATE_ATTRIBUTE_INDEX, OUTPUT_COORDINATE_ATTRIBUTE_NAME)
            gl.linkProgram(candidateProgram)
            programStatus[0] = GLES20.GL_FALSE
            gl.getProgramLinkStatus(candidateProgram, programStatus)
            if (programStatus[0] != GLES20.GL_TRUE) return@runGlesGroup false
            oesMatrixLocation = gl.getUniformLocation(candidateProgram, OES_MATRIX_UNIFORM_NAME)
            outputToSourceMatrixLocation = gl.getUniformLocation(candidateProgram, OUTPUT_TO_SOURCE_MATRIX_UNIFORM_NAME)
            grayscaleLocation = gl.getUniformLocation(candidateProgram, GRAYSCALE_UNIFORM_NAME)
            sourceTextureLocation = gl.getUniformLocation(candidateProgram, SOURCE_TEXTURE_UNIFORM_NAME)
            imageMinXLocation = gl.getUniformLocation(candidateProgram, IMAGE_MIN_X_UNIFORM_NAME)
            imageMaxXLocation = gl.getUniformLocation(candidateProgram, IMAGE_MAX_X_UNIFORM_NAME)
            imageMinYLocation = gl.getUniformLocation(candidateProgram, IMAGE_MIN_Y_UNIFORM_NAME)
            imageMaxYLocation = gl.getUniformLocation(candidateProgram, IMAGE_MAX_Y_UNIFORM_NAME)
            if ((oesMatrixLocation < 0) || (outputToSourceMatrixLocation < 0) ||
                (grayscaleLocation < 0) || (sourceTextureLocation < 0) ||
                (imageMinXLocation < 0) || (imageMaxXLocation < 0) ||
                (imageMinYLocation < 0) || (imageMaxYLocation < 0)
            ) {
                return@runGlesGroup false
            }
            gl.detachShader(candidateProgram, vertexShaderName)
            gl.detachShader(candidateProgram, fragmentShaderName)
            output = allocateOutput(gl, plan.rgbaLayout.widthPx, plan.rgbaLayout.heightPx, isReplacement = false)
            output != OutputAllocation.Failed
        }
        requireOutputColorDepth(output)
        eglOwner.runGlesGroup { gl ->
            gl.deleteShader(vertexShaderName)
            gl.deleteShader(fragmentShaderName)
            true
        }
        vertexShaderName = 0
        fragmentShaderName = 0
        outputLayout = plan.rgbaLayout
    }

    /**
     * Call after checking target and output limits. Transform, clamp, and color settings are refreshed even when
     * the output extent stays the same. An extent change deletes old output names and allocates replacements in one
     * checked group. A group failure leaves no usable rollback.
     */
    internal fun applyAfterPreflight(plan: CapturePlan) {
        val currentLayout = checkNotNull(outputLayout)
        refreshImageParameters(plan)
        if ((currentLayout.widthPx == plan.rgbaLayout.widthPx) && (currentLayout.heightPx == plan.rgbaLayout.heightPx)) {
            outputLayout = plan.rgbaLayout
            return
        }
        check(pendingFramebufferName == 0)
        check(pendingOutputTextureName == 0)
        var output = OutputAllocation.Failed
        eglOwner.runGlesGroup { gl ->
            if (framebufferName != 0) {
                framebufferNames[0] = framebufferName
                gl.deleteFramebuffers(framebufferNames)
            }
            if (outputTextureName != 0) {
                textureNames[0] = outputTextureName
                gl.deleteTextures(textureNames)
            }
            output = allocateOutput(gl, plan.rgbaLayout.widthPx, plan.rgbaLayout.heightPx, isReplacement = true)
            output != OutputAllocation.Failed
        }
        requireOutputColorDepth(output)
        framebufferName = pendingFramebufferName
        outputTextureName = pendingOutputTextureName
        pendingFramebufferName = 0
        pendingOutputTextureName = 0
        outputLayout = plan.rgbaLayout
    }

    internal fun replaceTarget(replacement: TargetOwner) {
        targetOwner = replacement
    }

    /**
     * Latches the source, renders to the output framebuffer, and reads its pixels into the caller's exact direct
     * writable [carrier]. Returns the elapsed-realtime duration in nanoseconds around the pixel read. This can
     * include waiting for earlier GPU work. On device API 33 and later, exact `DATASPACE_DISPLAY_P3` reports
     * `UnsupportedColorSpace` after latching if the GLES group stays healthy. The renderer skips drawing and pixel
     * readback.
     */
    internal fun readFrameInto(carrier: ByteBuffer): Long {
        sourceOpportunityRestorableAfterReadFailure = true
        val layout = checkNotNull(outputLayout)
        check(carrier.isExactWritableRgbaCarrier(layout.byteCount))
        return renderAndReadPixels(carrier, layout)
    }

    internal fun retireGLNamesAfterContextDestroyed(proof: EglOwner.GLNamespaceDestroyedProof): Boolean {
        if (!proof.matches(eglOwner)) return false
        framebufferName = 0
        outputTextureName = 0
        pendingFramebufferName = 0
        pendingOutputTextureName = 0
        programName = 0
        vertexShaderName = 0
        fragmentShaderName = 0
        retirement = Retirement.Retired
        return true
    }

    private fun renderAndReadPixels(carrier: ByteBuffer, layout: Rgba8888Layout): Long {
        val sourceSurfaceTexture = targetOwner.requireSurfaceTexture()
        val readbackCarrier: Buffer = carrier.duplicate()
        readbackCarrier.clear()
        var unsupportedColorSpaceFailure: CaptureBoundaryFailure? = null
        var readbackStartedNanos = 0L
        var readbackFinishedNanos = 0L
        eglOwner.requireReadBinding(probeContextLoss = false)
        eglOwner.runGlesGroup { gl ->
            // Invalidate restoration before updateTexImage: an entered call may consume the image even if it throws.
            sourceOpportunityRestorableAfterReadFailure = false
            val dataSpace = targetOwner.latchFrameAndReadDataSpace(sourceSurfaceTexture, surfaceTextureTransformMatrix)
            if (isDisplayP3DataSpace(dataSpace, platformSdkInt)) {
                unsupportedColorSpaceFailure = CaptureBoundaryFailure(
                    problem = ScreenCaptureProblem.UnsupportedColorSpace,
                    physicalCause = CapturePhysicalException("Display P3 source color space is unsupported"),
                )
                return@runGlesGroup true
            }
            gl.bindFramebuffer(framebufferName)
            gl.useProgram(programName)
            gl.viewport(layout.widthPx, layout.heightPx)
            gl.activeTexture(GLES20.GL_TEXTURE0)
            gl.bindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, targetOwner.requireOesTextureName())
            gl.uniform1i(sourceTextureLocation, 0)
            gl.uniformMatrix4fv(oesMatrixLocation, surfaceTextureTransformMatrix)
            gl.uniformMatrix4fv(outputToSourceMatrixLocation, outputToSourceMatrix)
            gl.uniform1f(grayscaleLocation, if (colorMode == ColorMode.Grayscale) 1f else 0f)
            gl.uniform1f(imageMinXLocation, imageMinX)
            gl.uniform1f(imageMaxXLocation, imageMaxX)
            gl.uniform1f(imageMinYLocation, imageMinY)
            gl.uniform1f(imageMaxYLocation, imageMaxY)
            positionBuffer.position(0)
            outputCoordinateBuffer.position(0)
            gl.vertexAttribPointer(POSITION_ATTRIBUTE_INDEX, positionBuffer)
            gl.vertexAttribPointer(OUTPUT_COORDINATE_ATTRIBUTE_INDEX, outputCoordinateBuffer)
            gl.enableVertexAttribArray(POSITION_ATTRIBUTE_INDEX)
            gl.enableVertexAttribArray(OUTPUT_COORDINATE_ATTRIBUTE_INDEX)
            gl.enableAllColorChannels()
            gl.setPackAlignmentToOne()
            gl.disable(GLES20.GL_BLEND)
            gl.disable(GLES20.GL_DEPTH_TEST)
            gl.disable(GLES20.GL_STENCIL_TEST)
            gl.disable(GLES20.GL_SCISSOR_TEST)
            gl.disable(GLES20.GL_CULL_FACE)
            gl.disable(GLES20.GL_DITHER)
            gl.drawTriangleStrip()
            readbackStartedNanos = readbackClock.nowNanos()
            gl.readPixels(layout.widthPx, layout.heightPx, readbackCarrier)
            readbackFinishedNanos = readbackClock.nowNanos()
            true
        }
        // A GLES group failure takes precedence over the saved data-space rejection.
        unsupportedColorSpaceFailure?.let { throw it }
        eglOwner.requireReadBinding(probeContextLoss = true)
        if ((carrier.position() != 0) || (carrier.limit() != layout.byteCount)) {
            throw CaptureBoundaryFailure(
                problem = ScreenCaptureProblem.InternalFailure,
                physicalCause = CapturePhysicalException("Direct carrier range changed during readback"),
            )
        }
        val readbackDurationNanos = try {
            Math.subtractExact(readbackFinishedNanos, readbackStartedNanos)
        } catch (failure: ArithmeticException) {
            throw CaptureBoundaryFailure(ScreenCaptureProblem.InternalFailure, failure)
        }
        if (readbackDurationNanos < 0L) {
            throw CaptureBoundaryFailure(ScreenCaptureProblem.InternalFailure, CapturePhysicalException("Readback clock moved backwards"))
        }
        return readbackDurationNanos
    }

    private fun refreshImageParameters(plan: CapturePlan) {
        computeOutputToSourceMatrix(plan, outputToSourceMatrix)
        colorMode = plan.colorMode
        val sourceWidthPx = plan.sourceWidthPx.toDouble()
        val sourceHeightPx = plan.sourceHeightPx.toDouble()
        val appliedSourceRect = plan.appliedSourceRect
        imageMinX = if (appliedSourceRect.leftPx > 0) {
            toFiniteFloat((appliedSourceRect.leftPx.toDouble() + 0.5) / sourceWidthPx)
        } else {
            0f
        }
        imageMaxX = if (appliedSourceRect.rightPx < plan.sourceWidthPx) {
            toFiniteFloat((appliedSourceRect.rightPx.toDouble() - 0.5) / sourceWidthPx)
        } else {
            1f
        }
        imageMinY = if (appliedSourceRect.topPx > 0) {
            toFiniteFloat((appliedSourceRect.topPx.toDouble() + 0.5) / sourceHeightPx)
        } else {
            0f
        }
        imageMaxY = if (appliedSourceRect.bottomPx < plan.sourceHeightPx) {
            toFiniteFloat((appliedSourceRect.bottomPx.toDouble() - 0.5) / sourceHeightPx)
        } else {
            1f
        }
    }

    internal fun close(): RetirementOutcome {
        if (retirement == Retirement.Retired) return RetirementOutcome(null, null)
        val ownsNames = (framebufferName != 0) || (outputTextureName != 0) ||
                (pendingFramebufferName != 0) || (pendingOutputTextureName != 0) ||
                (programName != 0) || (vertexShaderName != 0) || (fragmentShaderName != 0)
        if (!ownsNames) {
            retirement = Retirement.Retired
            return RetirementOutcome(cleanupFailure = null, residue = null)
        }
        if (!eglOwner.isHealthy) {
            val residue = retirementFailure ?: CapturePhysicalException("Renderer GL names remain in an unusable namespace")
            return RetirementOutcome(
                cleanupFailure = retirementFailure,
                residue = residue,
                glNameResidue = EglOwner.GLNameResidue(eglOwner, residue),
            )
        }
        if (retirement == Retirement.Attempted) {
            val residue = retirementFailure ?: CapturePhysicalException("Renderer GL-name deletion remains unproved")
            return RetirementOutcome(
                cleanupFailure = retirementFailure,
                residue = residue,
                glNameResidue = EglOwner.GLNameResidue(eglOwner, residue),
            )
        }
        retirementFailure = try {
            retirement = Retirement.Attempted
            eglOwner.runGlesGroup { gl ->
                if (framebufferName != 0) {
                    framebufferNames[0] = framebufferName
                    gl.deleteFramebuffers(framebufferNames)
                }
                if (outputTextureName != 0) {
                    textureNames[0] = outputTextureName
                    gl.deleteTextures(textureNames)
                }
                if ((pendingFramebufferName != 0) && (pendingFramebufferName != framebufferName)) {
                    framebufferNames[0] = pendingFramebufferName
                    gl.deleteFramebuffers(framebufferNames)
                }
                if ((pendingOutputTextureName != 0) && (pendingOutputTextureName != outputTextureName)) {
                    textureNames[0] = pendingOutputTextureName
                    gl.deleteTextures(textureNames)
                }
                if (programName != 0) {
                    gl.useProgram(0)
                    gl.deleteProgram(programName)
                }
                true
            }
            framebufferName = 0
            outputTextureName = 0
            pendingFramebufferName = 0
            pendingOutputTextureName = 0
            programName = 0
            vertexShaderName = 0
            fragmentShaderName = 0
            retirement = Retirement.Retired
            null
        } catch (failure: Exception) {
            failure
        }
        val residue = retirementFailure ?: if (retirement == Retirement.Retired) {
            null
        } else {
            CapturePhysicalException("Renderer GL-name deletion remains unproved")
        }
        return RetirementOutcome(
            cleanupFailure = retirementFailure,
            residue = residue,
            glNameResidue = residue?.let { EglOwner.GLNameResidue(eglOwner, it) },
        )
    }

    private fun compileShader(gl: GlesPlatform, type: Int, source: String): Int {
        val shader = gl.createShader(type)
        if (shader == 0) return 0
        if (type == GLES20.GL_VERTEX_SHADER) {
            vertexShaderName = shader
        } else {
            fragmentShaderName = shader
        }
        gl.shaderSource(shader, source)
        gl.compileShader(shader)
        shaderStatus[0] = GLES20.GL_FALSE
        gl.getShaderCompileStatus(shader, shaderStatus)
        return if (shaderStatus[0] == GLES20.GL_TRUE) shader else 0
    }

    private fun allocateOutput(gl: GlesPlatform, widthPx: Int, heightPx: Int, isReplacement: Boolean): OutputAllocation {
        textureNames[0] = 0
        gl.genTextures(textureNames)
        val texture = textureNames[0]
        if (texture == 0) return OutputAllocation.Failed
        if (isReplacement) {
            pendingOutputTextureName = texture
        } else {
            outputTextureName = texture
        }
        gl.bindTexture(GLES20.GL_TEXTURE_2D, texture)
        gl.texParameter(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        gl.texParameter(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
        gl.texParameter(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        gl.texParameter(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        gl.texImage2D(widthPx, heightPx)
        framebufferNames[0] = 0
        gl.genFramebuffers(framebufferNames)
        val framebuffer = framebufferNames[0]
        if (framebuffer == 0) return OutputAllocation.Failed
        if (isReplacement) {
            pendingFramebufferName = framebuffer
        } else {
            framebufferName = framebuffer
        }
        gl.bindFramebuffer(framebuffer)
        gl.framebufferTexture2D(texture)
        if (gl.checkFramebufferStatus() != GLES20.GL_FRAMEBUFFER_COMPLETE) return OutputAllocation.Failed
        val minimumBits = minOf(
            readOutputComponentBits(gl, GLES20.GL_RED_BITS),
            readOutputComponentBits(gl, GLES20.GL_GREEN_BITS),
            readOutputComponentBits(gl, GLES20.GL_BLUE_BITS),
        )
        return when {
            minimumBits < 0 -> OutputAllocation.Failed
            minimumBits < 8 -> OutputAllocation.InsufficientColorDepth
            else -> OutputAllocation.Ready
        }
    }

    private fun readOutputComponentBits(gl: GlesPlatform, component: Int): Int {
        framebufferComponentBits[0] = -1
        gl.getInteger(component, framebufferComponentBits)
        return framebufferComponentBits[0]
    }

    private fun requireOutputColorDepth(output: OutputAllocation) {
        if (output == OutputAllocation.InsufficientColorDepth) {
            eglOwner.markUnusable()
            throw CaptureBoundaryFailure(
                problem = ScreenCaptureProblem.CaptureUnavailable,
                physicalCause = CapturePhysicalException("Output framebuffer has fewer than eight bits in an RGB channel"),
            )
        }
    }

    private companion object {
        private const val POSITION_ATTRIBUTE_INDEX = 0
        private const val OUTPUT_COORDINATE_ATTRIBUTE_INDEX = 1
        private const val POSITION_ATTRIBUTE_NAME = "aPosition"
        private const val OUTPUT_COORDINATE_ATTRIBUTE_NAME = "aTexCoord"
        private const val OES_MATRIX_UNIFORM_NAME = "uOesMatrix"
        private const val OUTPUT_TO_SOURCE_MATRIX_UNIFORM_NAME = "uOutputToSourceMatrix"
        private const val GRAYSCALE_UNIFORM_NAME = "uGrayscale"
        private const val SOURCE_TEXTURE_UNIFORM_NAME = "uSourceTexture"
        private const val IMAGE_MIN_X_UNIFORM_NAME = "uImageMinX"
        private const val IMAGE_MAX_X_UNIFORM_NAME = "uImageMaxX"
        private const val IMAGE_MIN_Y_UNIFORM_NAME = "uImageMinY"
        private const val IMAGE_MAX_Y_UNIFORM_NAME = "uImageMaxY"

        private fun directFloatBuffer(values: FloatArray): FloatBuffer =
            ByteBuffer.allocateDirect(values.size * Float.SIZE_BYTES)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                    put(values)
                    position(0)
                }

        private fun computeOutputToSourceMatrix(plan: CapturePlan, destination: FloatArray) {
            val sourceWidthPx = plan.sourceWidthPx
            val sourceHeightPx = plan.sourceHeightPx
            val appliedSourceRect = plan.appliedSourceRect
            val appliedLeftPx = appliedSourceRect.leftPx
            val appliedTopPx = appliedSourceRect.topPx
            val appliedRightPx = appliedSourceRect.rightPx
            val appliedBottomPx = appliedSourceRect.bottomPx
            val croppedWidthPx = appliedRightPx - appliedLeftPx
            val croppedHeightPx = appliedBottomPx - appliedTopPx

            val mappedOrigin = DoubleArray(2)
            val mappedUnitX = DoubleArray(2)
            val mappedUnitY = DoubleArray(2)
            mapOutputPointToSource(
                outputXFraction = 0.0,
                outputYFraction = 0.0,
                sourceWidthPx = sourceWidthPx,
                sourceHeightPx = sourceHeightPx,
                appliedLeftPx = appliedLeftPx,
                appliedTopPx = appliedTopPx,
                croppedWidthPx = croppedWidthPx,
                croppedHeightPx = croppedHeightPx,
                rotation = plan.rotation,
                mirror = plan.mirror,
                destination = mappedOrigin,
            )
            mapOutputPointToSource(
                outputXFraction = 1.0,
                outputYFraction = 0.0,
                sourceWidthPx = sourceWidthPx,
                sourceHeightPx = sourceHeightPx,
                appliedLeftPx = appliedLeftPx,
                appliedTopPx = appliedTopPx,
                croppedWidthPx = croppedWidthPx,
                croppedHeightPx = croppedHeightPx,
                rotation = plan.rotation,
                mirror = plan.mirror,
                destination = mappedUnitX,
            )
            mapOutputPointToSource(
                outputXFraction = 0.0,
                outputYFraction = 1.0,
                sourceWidthPx = sourceWidthPx,
                sourceHeightPx = sourceHeightPx,
                appliedLeftPx = appliedLeftPx,
                appliedTopPx = appliedTopPx,
                croppedWidthPx = croppedWidthPx,
                croppedHeightPx = croppedHeightPx,
                rotation = plan.rotation,
                mirror = plan.mirror,
                destination = mappedUnitY,
            )
            destination.fill(0f)
            destination[0] = toFiniteFloat(mappedUnitX[0] - mappedOrigin[0])
            destination[1] = toFiniteFloat(mappedUnitX[1] - mappedOrigin[1])
            destination[4] = toFiniteFloat(mappedUnitY[0] - mappedOrigin[0])
            destination[5] = toFiniteFloat(mappedUnitY[1] - mappedOrigin[1])
            destination[10] = 1f
            destination[12] = toFiniteFloat(mappedOrigin[0])
            destination[13] = toFiniteFloat(mappedOrigin[1])
            destination[15] = 1f
        }

        @Suppress("LongParameterList")
        private fun mapOutputPointToSource(
            outputXFraction: Double,
            outputYFraction: Double,
            sourceWidthPx: Int,
            sourceHeightPx: Int,
            appliedLeftPx: Int,
            appliedTopPx: Int,
            croppedWidthPx: Int,
            croppedHeightPx: Int,
            rotation: Rotation,
            mirror: Mirror,
            destination: DoubleArray,
        ) {
            val swapsAxes = (rotation == Rotation.Degrees90) || (rotation == Rotation.Degrees270)
            val orientedWidthPx = if (swapsAxes) croppedHeightPx.toDouble() else croppedWidthPx.toDouble()
            val orientedHeightPx = if (swapsAxes) croppedWidthPx.toDouble() else croppedHeightPx.toDouble()
            var orientedX = outputXFraction * orientedWidthPx
            var orientedY = outputYFraction * orientedHeightPx
            when (mirror) {
                Mirror.None -> Unit
                Mirror.Horizontal -> orientedX = orientedWidthPx - orientedX
                Mirror.Vertical -> orientedY = orientedHeightPx - orientedY
            }
            val cropRelativeXPx: Double
            val cropRelativeYPx: Double
            when (rotation) {
                Rotation.Degrees0 -> {
                    cropRelativeXPx = orientedX
                    cropRelativeYPx = orientedY
                }

                Rotation.Degrees90 -> {
                    cropRelativeXPx = orientedY
                    cropRelativeYPx = croppedHeightPx - orientedX
                }

                Rotation.Degrees180 -> {
                    cropRelativeXPx = croppedWidthPx - orientedX
                    cropRelativeYPx = croppedHeightPx - orientedY
                }

                Rotation.Degrees270 -> {
                    cropRelativeXPx = croppedWidthPx - orientedY
                    cropRelativeYPx = orientedX
                }
            }
            destination[0] = (appliedLeftPx + cropRelativeXPx) / sourceWidthPx.toDouble()
            destination[1] = (appliedTopPx + cropRelativeYPx) / sourceHeightPx.toDouble()
        }

        private fun toFiniteFloat(value: Double): Float {
            require(value.isFinite() && (value in (-Float.MAX_VALUE.toDouble()..Float.MAX_VALUE.toDouble())))
            return value.toFloat()
        }

        @SuppressLint("NewApi")
        private fun isDisplayP3DataSpace(dataSpace: Int, platformSdkInt: Int): Boolean =
            TargetPlatform.supportsDataSpace(platformSdkInt) && Api33DataSpace.isDisplayP3(dataSpace)

        @RequiresApi(VERSION_CODES.TIRAMISU)
        private object Api33DataSpace {
            fun isDisplayP3(dataSpace: Int): Boolean = dataSpace == DataSpace.DATASPACE_DISPLAY_P3
        }

        private const val VERTEX_SHADER: String = """
            uniform mat4 $OUTPUT_TO_SOURCE_MATRIX_UNIFORM_NAME;
            attribute vec4 $POSITION_ATTRIBUTE_NAME;
            attribute vec4 $OUTPUT_COORDINATE_ATTRIBUTE_NAME;
            varying vec2 vImageCoord;
            void main() {
                gl_Position = $POSITION_ATTRIBUTE_NAME;
                vec4 framebufferCoordinate = vec4($OUTPUT_COORDINATE_ATTRIBUTE_NAME.x, $OUTPUT_COORDINATE_ATTRIBUTE_NAME.y, 0.0, 1.0);
                vec4 imageCoordinate = $OUTPUT_TO_SOURCE_MATRIX_UNIFORM_NAME * framebufferCoordinate;
                vImageCoord = imageCoordinate.xy;
            }
        """

        private const val FRAGMENT_EXTENSION: String = "#extension GL_OES_EGL_image_external : require\n"

        // Grayscale uses (77R + 150G + 29B) / 256 after RGB8 quantization, rounded half up.
        private const val FRAGMENT_BODY: String = """
            uniform mat4 $OES_MATRIX_UNIFORM_NAME;
            uniform float $GRAYSCALE_UNIFORM_NAME;
            uniform float $IMAGE_MIN_X_UNIFORM_NAME;
            uniform float $IMAGE_MAX_X_UNIFORM_NAME;
            uniform float $IMAGE_MIN_Y_UNIFORM_NAME;
            uniform float $IMAGE_MAX_Y_UNIFORM_NAME;
            varying vec2 vImageCoord;
            void main() {
                vec2 imageCoordinate = clamp(
                    vImageCoord,
                    vec2($IMAGE_MIN_X_UNIFORM_NAME, $IMAGE_MIN_Y_UNIFORM_NAME),
                    vec2($IMAGE_MAX_X_UNIFORM_NAME, $IMAGE_MAX_Y_UNIFORM_NAME)
                );
                vec4 oesCoordinate = $OES_MATRIX_UNIFORM_NAME * vec4(
                    imageCoordinate.x, 1.0 - imageCoordinate.y, 0.0, 1.0
                );
                vec4 sampled = texture2D($SOURCE_TEXTURE_UNIFORM_NAME, oesCoordinate.xy);
                vec3 color = clamp(sampled.rgb, 0.0, 1.0);
                vec3 rgb8 = min(vec3(255.0), max(vec3(0.0), floor(255.0 * color + vec3(0.5))));
                if ($GRAYSCALE_UNIFORM_NAME > 0.5) {
                    float gray8 = floor(
                        0.30078125 * rgb8.r + 0.5859375 * rgb8.g + 0.11328125 * rgb8.b + 0.5
                    );
                    rgb8 = vec3(gray8);
                }
                gl_FragColor = vec4(rgb8 / 255.0, 1.0);
            }
        """
        private const val FRAGMENT_SHADER_HIGHP: String = "${FRAGMENT_EXTENSION}precision highp float;\n" +
                "uniform highp samplerExternalOES $SOURCE_TEXTURE_UNIFORM_NAME;$FRAGMENT_BODY"
        private const val FRAGMENT_SHADER_MEDIUMP: String = "${FRAGMENT_EXTENSION}precision mediump float;\n" +
                "uniform mediump samplerExternalOES $SOURCE_TEXTURE_UNIFORM_NAME;$FRAGMENT_BODY"
    }
}
