package io.screenstream.capture.internal.capture

import android.graphics.Color
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.screenstream.capture.ColorMode
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.Mirror
import io.screenstream.capture.OutputSize
import io.screenstream.capture.Rotation
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.SourceRegion
import io.screenstream.capture.internal.session.topology.SessionPlanResolution
import org.junit.runner.RunWith
import java.nio.Buffer
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Compares real Canvas/OES/GLES readback with [RawPixelOracle] and literal dimensions and pixel expectations.
 * Tolerances follow the naturally selected shader precision. Separate gated cases verify resource cleanup when
 * a fixture caller stops waiting during setup or disposal.
 */
@RunWith(AndroidJUnit4::class)
internal class GLRendererRawPixelTest {
    // Verification: IMG-01
    // Verification: CAP-04
    @Test
    fun fullTargetCasesMatchIndependentCpuOracle() {
        val cases = mutableListOf<RenderCase>()
        val rotationCases = listOf(
            RotationCase(Rotation.Degrees0, outputWidthPx = 5, outputHeightPx = 3),
            RotationCase(Rotation.Degrees90, outputWidthPx = 3, outputHeightPx = 5),
            RotationCase(Rotation.Degrees180, outputWidthPx = 5, outputHeightPx = 3),
            RotationCase(Rotation.Degrees270, outputWidthPx = 3, outputHeightPx = 5),
        )
        for (rotationCase in rotationCases) {
            for (mirror in Mirror.entries) {
                cases += fullCase(
                    name = "rotation=${rotationCase.rotation},mirror=$mirror",
                    parameters = ScreenCaptureParameters(
                        outputSize = OutputSize.ScaleFactor(1.0),
                        rotation = rotationCase.rotation,
                        mirror = mirror,
                    ),
                    outputWidthPx = rotationCase.outputWidthPx,
                    outputHeightPx = rotationCase.outputHeightPx,
                )
            }
        }
        cases += fullCase(
            name = "left-half",
            parameters = ScreenCaptureParameters(
                sourceRegion = SourceRegion.LeftHalf,
                outputSize = OutputSize.ScaleFactor(1.0),
            ),
            outputWidthPx = 2,
            outputHeightPx = 3,
        )
        cases += fullCase(
            name = "right-half",
            parameters = ScreenCaptureParameters(
                sourceRegion = SourceRegion.RightHalf,
                outputSize = OutputSize.ScaleFactor(1.0),
            ),
            outputWidthPx = 3,
            outputHeightPx = 3,
        )
        cases += fullCase(
            name = "crop-1-0-1-1",
            parameters = ScreenCaptureParameters(
                crop = REQUIRED_CROP,
                outputSize = OutputSize.ScaleFactor(1.0),
            ),
            outputWidthPx = 3,
            outputHeightPx = 2,
        )
        cases += fullCase(
            name = "scale-factor-2",
            parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(2.0)),
            outputWidthPx = 10,
            outputHeightPx = 6,
        )
        cases += fullCase(
            name = "stretch-8x8",
            parameters = ScreenCaptureParameters(
                outputSize = OutputSize.TargetSize(8, 8, OutputSize.ContentMode.Stretch),
            ),
            outputWidthPx = 8,
            outputHeightPx = 8,
            useGuardedCarrier = true,
        )
        cases += fullCase(
            name = "aspect-fit-8x8",
            parameters = ScreenCaptureParameters(
                outputSize = OutputSize.TargetSize(8, 8, OutputSize.ContentMode.AspectFit),
            ),
            outputWidthPx = 8,
            outputHeightPx = 5,
        )
        cases += fullCase(
            name = "grayscale-fractional-stretch",
            parameters = ScreenCaptureParameters(
                outputSize = OutputSize.TargetSize(8, 8, OutputSize.ContentMode.Stretch),
                colorMode = ColorMode.Grayscale,
            ),
            outputWidthPx = 8,
            outputHeightPx = 8,
        )
        cases += fullCase(
            name = "left-half-scale-2-retained-edge",
            parameters = ScreenCaptureParameters(
                sourceRegion = SourceRegion.LeftHalf,
                outputSize = OutputSize.ScaleFactor(2.0),
            ),
            outputWidthPx = 4,
            outputHeightPx = 6,
            anchors = listOf(
                PixelAnchor(x = 3, y = 0, red = 179, green = 77, blue = 38),
                PixelAnchor(x = 1, y = 0, red = 236, green = 19, blue = 10),
            ),
        )
        cases += fullCase(
            name = "crop-1-0-1-1-scale-2-retained-edges",
            parameters = ScreenCaptureParameters(
                crop = REQUIRED_CROP,
                outputSize = OutputSize.ScaleFactor(2.0),
            ),
            outputWidthPx = 6,
            outputHeightPx = 4,
            anchors = listOf(
                PixelAnchor(x = 0, y = 0, red = 179, green = 77, blue = 38),
                PixelAnchor(x = 5, y = 0, red = 0, green = 255, blue = 255),
                PixelAnchor(x = 0, y = 3, red = 64, green = 64, blue = 64),
                PixelAnchor(x = 2, y = 1, red = 62, green = 42, blue = 35),
            ),
        )
        cases += fullCase(
            name = "crop-scale-2-rotated-mirrored-retained-edges",
            parameters = ScreenCaptureParameters(
                crop = REQUIRED_CROP,
                outputSize = OutputSize.ScaleFactor(2.0),
                rotation = Rotation.Degrees90,
                mirror = Mirror.Horizontal,
            ),
            outputWidthPx = 4,
            outputHeightPx = 6,
            anchors = listOf(
                PixelAnchor(x = 0, y = 0, red = 179, green = 77, blue = 38),
                PixelAnchor(x = 0, y = 5, red = 0, green = 255, blue = 255),
                PixelAnchor(x = 3, y = 0, red = 64, green = 64, blue = 64),
                PixelAnchor(x = 1, y = 2, red = 62, green = 42, blue = 35),
            ),
        )
        cases += fullCase(
            name = "single-retained-pixel-scale-2",
            parameters = ScreenCaptureParameters(
                crop = CropInsetsPx(left = 2, top = 1, right = 2, bottom = 1),
                outputSize = OutputSize.ScaleFactor(2.0),
            ),
            outputWidthPx = 2,
            outputHeightPx = 2,
            anchors = listOf(
                PixelAnchor(x = 0, y = 0, red = 128, green = 128, blue = 128),
                PixelAnchor(x = 1, y = 0, red = 128, green = 128, blue = 128),
                PixelAnchor(x = 0, y = 1, red = 128, green = 128, blue = 128),
                PixelAnchor(x = 1, y = 1, red = 128, green = 128, blue = 128),
            ),
        )
        cases += expandedFullCase(
            name = "full-closure-left-half-subscale",
            parameters = ScreenCaptureParameters(
                sourceRegion = SourceRegion.LeftHalf,
                outputSize = OutputSize.ScaleFactor(0.5),
            ),
            outputWidthPx = 3,
            outputHeightPx = 3,
        )
        cases += expandedFullCase(
            name = "full-closure-crop-subscale",
            parameters = ScreenCaptureParameters(
                crop = REQUIRED_CROP,
                outputSize = OutputSize.ScaleFactor(0.5),
            ),
            outputWidthPx = 4,
            outputHeightPx = 3,
            anchors = listOf(PixelAnchor(x = 0, y = 2, red = 91, green = 27, blue = 197)),
        )
        cases += expandedFullCase(
            name = "full-closure-target-size",
            parameters = ScreenCaptureParameters(
                outputSize = OutputSize.TargetSize(5, 3, OutputSize.ContentMode.Stretch),
            ),
            outputWidthPx = 5,
            outputHeightPx = 3,
        )
        cases += expandedFullCase(
            name = "full-closure-required-aspect-multiple",
            parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(0.9)),
            outputWidthPx = 9,
            outputHeightPx = 5,
        )

        verifyCases(cases)
    }

    // Verification: IMG-01
    @Test
    fun downscaledAndProvisionalFullMatchIndependentCpuOracle() {
        val requestedParameters = ScreenCaptureParameters(
            outputSize = OutputSize.ScaleFactor(0.5),
            rotation = Rotation.Degrees90,
            mirror = Mirror.Horizontal,
        )
        val neutralProvisionalParameters = ScreenCaptureParameters(
            outputSize = OutputSize.TargetSize(1, 1, OutputSize.ContentMode.Stretch),
        )
        verifyCases(
            listOf(
                RenderCase(
                    resolverSdkInt = Build.VERSION_CODES.S_V2,
                    sourceDimensionsAreAuthoritative = true,
                    oracleCase = RawPixelOracle.Case(
                        name = "authoritative-downscaled-rotated-mirrored",
                        parameters = requestedParameters,
                        logicalWidthPx = 10,
                        logicalHeightPx = 6,
                        targetImage = RawPixelOracle.fiveByThreeTarget,
                        expectedTargetMode = RawPixelOracle.TargetMode.Downscaled,
                        expectedTargetWidthPx = 5,
                        expectedTargetHeightPx = 3,
                        expectedOutputWidthPx = 3,
                        expectedOutputHeightPx = 5,
                    ),
                ),
                RenderCase(
                    resolverSdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
                    sourceDimensionsAreAuthoritative = false,
                    oracleCase = RawPixelOracle.Case(
                        name = "provisional-forced-full-leaf",
                        // Models API 34 before dimensions are authoritative: the provisional plan keeps a Full 10x6
                        // Target and a separate neutral 1x1 output. It does not test Session admission or make
                        // requested parameters effective.
                        parameters = neutralProvisionalParameters,
                        logicalWidthPx = 10,
                        logicalHeightPx = 6,
                        targetImage = RawPixelOracle.expandedTenBySixTarget,
                        expectedTargetMode = RawPixelOracle.TargetMode.Full,
                        expectedTargetWidthPx = 10,
                        expectedTargetHeightPx = 6,
                        expectedOutputWidthPx = 1,
                        expectedOutputHeightPx = 1,
                    ),
                    provisionalRequest = requestedParameters.copy(
                        crop = REQUIRED_CROP,
                        colorMode = ColorMode.Grayscale,
                    ),
                ),
            ),
        )
    }

    // Verification: IMG-01
    @Test
    fun nonOpaqueAcquiredInputProducesOpaqueOutput() {
        val renderCase = identityCase("non-opaque-input")
        val oracleCase = renderCase.oracleCase
        val plan = resolvePlan(renderCase)
        val rendered = CanvasRendererFixture().use { fixture ->
            fixture.render(plan, oracleCase.targetImage, oracleCase.name, canvasFillColor = Color.argb(0x40, 0, 0, 0))
        }

        assertIdentityGrid(oracleCase, rendered.transform)
        val byteCount = oracleCase.expectedOutputWidthPx * oracleCase.expectedOutputHeightPx * 4
        assertEquals(byteCount, rendered.carrier.limit())
        // If the stack supplies opaque input, alpha passthrough would also pass this test.
        val opaqueBlack = ByteArray(byteCount) { if (it % 4 == 3) 0xFF.toByte() else 0 }
        assertContentEquals(opaqueBlack, ByteArray(byteCount) { rendered.carrier.get(it) })
    }

    // Verification: IMG-02
    @Test
    fun sameTargetApplyRestoresWholeSourceSampling() {
        val parameters = ScreenCaptureParameters(
            outputSize = OutputSize.TargetSize(8, 8, OutputSize.ContentMode.Stretch),
        )
        val wholeSourceAnchors = listOf(
            PixelAnchor(x = 0, y = 3, red = 255, green = 0, blue = 207),
            PixelAnchor(x = 3, y = 7, red = 61, green = 120, blue = 108),
        )
        val cases = listOf(
            fullCase("whole-source", parameters, 8, 8, wholeSourceAnchors),
            fullCase(
                "restricted-source",
                parameters.copy(crop = CropInsetsPx(left = 1, top = 1, right = 1, bottom = 1)),
                8,
                8,
            ),
            fullCase("restored-whole-source", parameters, 8, 8, wholeSourceAnchors),
        )
        val plans = cases.map(::resolvePlan)
        val references = cases.map { RawPixelOracle.expected(it.oracleCase) }
        for (index in cases.indices) {
            assertOutputDimensions(cases[index].oracleCase.name, plans[index], references[index])
        }

        CanvasRendererFixture().use { fixture ->
            val reads = fixture.renderSequence(plans, RawPixelOracle.fiveByThreeTarget, "same-Target Apply")
            // Identical fixture pixels can come from a stale image. Compare timestamps on this one Target.
            val acquiredTimestamps = reads.map { it.acquiredTimestampNanos }
            assertTrue(
                acquiredTimestamps.zipWithNext().all { (previous, current) -> current > previous },
                "Fresh-frame premise failed: successive Canvas posts must advance the acquired timestamp. " +
                        "Acquired timestamps (ns): $acquiredTimestamps",
            )
            for (index in cases.indices) {
                assertPixels(cases[index], references[index], reads[index])
            }
        }
    }

    // Verification: TST-02
    @Test
    fun interruptedSetupRetiresLateSuccessAndRollsBackLateFailure() {
        for (setupFailure in listOf(null, IllegalStateException("EGL setup failed after binding"))) {
            val gate = CaptureThreadPause()
            val egl = RetirementEgl(afterBind = {
                // EGL is current, but the fixture cannot publish the setup outcome before this gate returns.
                gate.pause()
                setupFailure?.let { throw it }
            })
            val caseName = if (setupFailure == null) "late-setup-success" else "late-setup-failure"
            val fixture = CanvasRendererFixture(eglPlatform = egl)
            val outcome = interruptRenderAndClose(fixture, gate, identityCase(caseName))

            assertNull(outcome.cleanupFailure, caseName)
            assertTrue(egl.contextRetired, "$caseName: EGL did not retire the acquired context")
            if (setupFailure == null) {
                assertTrue(outcome.interruption.suppressed.isEmpty(), caseName)
            } else {
                assertSame(setupFailure, outcome.interruption.suppressed.single())
                assertTrue(setupFailure.suppressed.isEmpty(), "$caseName: rollback added a failure")
            }
        }
    }

    // Verification: TST-02
    @Test
    fun interruptedCleanupDrainsDisposalAfterShutdownRequest() {
        for (releaseFailure in listOf(null, IllegalStateException("EGL thread retirement failed"))) {
            val gate = CaptureThreadPause()
            val egl = RetirementEgl(releaseFailure = releaseFailure)
            val target = object : TargetPlatform by AndroidTargetPlatform {
                override fun clearFrameListener(surfaceTexture: SurfaceTexture) {
                    AndroidTargetPlatform.clearFrameListener(surfaceTexture)
                    gate.pause()
                }
            }
            val fixture = CanvasRendererFixture(eglPlatform = egl, targetPlatform = target)
            val renderCase = identityCase("late-disposal")
            var filledRead: CanvasRendererFixture.Readback? = null
            val outcome = interruptRenderAndClose(fixture, gate, renderCase) { filledRead = it }

            assertPixels(renderCase, RawPixelOracle.expected(renderCase.oracleCase), assertNotNull(filledRead))
            assertTrue(egl.contextRetired, "Disposal did not retire the EGL context")
            assertTrue(outcome.interruption.suppressed.isEmpty())
            if (releaseFailure == null) {
                assertNull(outcome.cleanupFailure)
            } else {
                val cleanupFailure = assertIs<AssertionError>(outcome.cleanupFailure)
                assertSame(releaseFailure, cleanupFailure.suppressed.single())
            }
        }
    }

    private fun identityCase(name: String): RenderCase =
        fullCase(name, ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0)), 5, 3)

    private class InterruptedRender(val interruption: InterruptedException, val cleanupFailure: Throwable?)

    private fun interruptRenderAndClose(
        fixture: CanvasRendererFixture,
        gate: CaptureThreadPause,
        renderCase: RenderCase,
        onReadback: (CanvasRendererFixture.Readback) -> Unit = {},
    ): InterruptedRender {
        data class RenderOutcome(val renderFailure: Throwable?, val shutdownRequestFailure: Throwable?)

        val caseName = renderCase.oracleCase.name
        val renderResult = FutureTask {
            val shutdownRequestFailure: Throwable?
            val renderFailure = try {
                runCatching {
                    fixture.render(resolvePlan(renderCase), renderCase.oracleCase.targetImage, caseName, onReadback = onReadback)
                }.exceptionOrNull()
            } finally {
                // Post behind render teardown even when the coordinator cannot wait for the caller.
                shutdownRequestFailure = runCatching { fixture.requestClose() }.exceptionOrNull()
            }
            RenderOutcome(renderFailure, shutdownRequestFailure)
        }
        val caller = Thread(renderResult, "sce-img01-caller")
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
        val interruption = assertIs<InterruptedException>(renderFailure, "$caseName: expected the render caller to be interrupted")
        return InterruptedRender(interruption, cleanupFailure)
    }

    private fun fullCase(
        name: String,
        parameters: ScreenCaptureParameters,
        outputWidthPx: Int,
        outputHeightPx: Int,
        anchors: List<PixelAnchor> = emptyList(),
        useGuardedCarrier: Boolean = false,
    ): RenderCase = RenderCase(
        resolverSdkInt = Build.VERSION_CODES.S_V2,
        sourceDimensionsAreAuthoritative = true,
        oracleCase = RawPixelOracle.Case(
            name = name,
            parameters = parameters,
            logicalWidthPx = 5,
            logicalHeightPx = 3,
            targetImage = RawPixelOracle.fiveByThreeTarget,
            expectedTargetMode = RawPixelOracle.TargetMode.Full,
            expectedTargetWidthPx = 5,
            expectedTargetHeightPx = 3,
            expectedOutputWidthPx = outputWidthPx,
            expectedOutputHeightPx = outputHeightPx,
        ),
        anchors = anchors,
        useGuardedCarrier = useGuardedCarrier,
    )

    private fun expandedFullCase(
        name: String,
        parameters: ScreenCaptureParameters,
        outputWidthPx: Int,
        outputHeightPx: Int,
        anchors: List<PixelAnchor> = emptyList(),
    ): RenderCase = RenderCase(
        resolverSdkInt = Build.VERSION_CODES.S_V2,
        sourceDimensionsAreAuthoritative = true,
        oracleCase = RawPixelOracle.Case(
            name = name,
            parameters = parameters,
            logicalWidthPx = 10,
            logicalHeightPx = 6,
            targetImage = RawPixelOracle.expandedTenBySixTarget,
            expectedTargetMode = RawPixelOracle.TargetMode.Full,
            expectedTargetWidthPx = 10,
            expectedTargetHeightPx = 6,
            expectedOutputWidthPx = outputWidthPx,
            expectedOutputHeightPx = outputHeightPx,
        ),
        anchors = anchors,
    )

    private fun verifyCases(cases: List<RenderCase>) {
        CanvasRendererFixture().use { fixture ->
            for (renderCase in cases) {
                val oracleCase = renderCase.oracleCase
                val expected = RawPixelOracle.expected(oracleCase)
                val plan = resolvePlan(renderCase)
                assertOutputDimensions(oracleCase.name, plan, expected)
                val rendered = if (renderCase.useGuardedCarrier) {
                    val loan = GuardedCarrier(plan.rgbaCarrierByteCount)
                    fixture.render(plan, oracleCase.targetImage, oracleCase.name, loan.carrier).also {
                        loan.assertGuards(oracleCase.name)
                    }
                } else {
                    fixture.render(plan, oracleCase.targetImage, oracleCase.name)
                }
                assertPixels(renderCase, expected, rendered)
            }
        }
    }

    private fun resolvePlan(renderCase: RenderCase): CapturePlan {
        val oracleCase = renderCase.oracleCase
        val resolved = SessionPlanResolution.resolve(
            requestedParameters = renderCase.provisionalRequest ?: oracleCase.parameters,
            sourceWidthPx = oracleCase.logicalWidthPx,
            sourceHeightPx = oracleCase.logicalHeightPx,
            densityDpi = DENSITY_DPI,
            platformSdkInt = renderCase.resolverSdkInt,
            sourceDimensionsAreAuthoritative = renderCase.sourceDimensionsAreAuthoritative,
        )
        return assertIs<SessionPlanResolution.Resolved>(resolved, "${oracleCase.name}: plan was rejected").capturePlan
    }

    private fun assertOutputDimensions(
        caseName: String,
        plan: CapturePlan,
        expected: RawPixelOracle.ExpectedImage,
    ) {
        assertEquals(expected.widthPx, plan.outputWidthPx, "$caseName: output width")
        assertEquals(expected.heightPx, plan.outputHeightPx, "$caseName: output height")
    }

    private fun assertIdentityGrid(oracleCase: RawPixelOracle.Case, matrix: FloatArray) {
        val width = oracleCase.targetImage.widthPx
        val height = oracleCase.targetImage.heightPx
        for (y in 0 until height) {
            val v = (y + 0.5) / height
            val flippedV = 1.0 - v
            for (x in 0 until width) {
                val u = (x + 0.5) / width
                val mappedU = matrix[0] * u + matrix[4] * flippedV + matrix[12]
                val mappedV = matrix[1] * u + matrix[5] * flippedV + matrix[13]
                val errorX = abs(mappedU - u) * width
                val errorY = abs(mappedV - v) * height
                assertTrue(
                    errorX <= GRID_TOLERANCE_TEXELS && errorY <= GRID_TOLERANCE_TEXELS,
                    "${oracleCase.name}: identity-grid premise failed at ($x,$y), texel error=($errorX,$errorY), " +
                            "transform=${matrix.contentToString()}",
                )
            }
        }
    }

    private fun assertPixels(
        renderCase: RenderCase,
        expected: RawPixelOracle.ExpectedImage,
        rendered: CanvasRendererFixture.Readback,
    ) {
        val oracleCase = renderCase.oracleCase
        assertIdentityGrid(oracleCase, rendered.transform)
        val tolerance = when (rendered.precision) {
            EglOwner.FragmentPrecision.High -> HIGH_PRECISION_TOLERANCE
            EglOwner.FragmentPrecision.Medium -> MEDIUM_PRECISION_TOLERANCE
        }
        val carrier = rendered.carrier
        assertEquals(0, carrier.position(), "${oracleCase.name}: carrier position")
        assertEquals(expected.widthPx * expected.heightPx * 4, carrier.limit(), "${oracleCase.name}: carrier limit")
        for (y in 0 until expected.heightPx) {
            for (x in 0 until expected.widthPx) {
                val offset = ((y * expected.widthPx) + x) * 4
                val red = carrier.get(offset).toInt() and 0xFF
                val green = carrier.get(offset + 1).toInt() and 0xFF
                val blue = carrier.get(offset + 2).toInt() and 0xFF
                val alpha = carrier.get(offset + 3).toInt() and 0xFF
                val actualChannels = intArrayOf(red, green, blue)
                for (channel in 0..2) {
                    val expectedChannel = expected.channelAt(x, y, channel)
                    val error = abs(actualChannels[channel] - expectedChannel)
                    assertTrue(
                        error <= tolerance,
                        "${oracleCase.name}: ${rendered.precision}, pixel=($x,$y), channel=$channel, expected=$expectedChannel, " +
                                "actual=${actualChannels[channel]}, tolerance=$tolerance",
                    )
                }
                assertEquals(255, alpha, "${oracleCase.name}: pixel=($x,$y), alpha")
                if (oracleCase.parameters.colorMode == ColorMode.Grayscale) {
                    assertEquals(red, green, "${oracleCase.name}: pixel=($x,$y), grayscale R/G")
                    assertEquals(green, blue, "${oracleCase.name}: pixel=($x,$y), grayscale G/B")
                }
            }
        }
        for (anchor in renderCase.anchors) {
            val offset = ((anchor.y * expected.widthPx) + anchor.x) * 4
            val literalChannels = intArrayOf(anchor.red, anchor.green, anchor.blue)
            for (channel in 0..2) {
                assertEquals(
                    literalChannels[channel],
                    expected.channelAt(anchor.x, anchor.y, channel),
                    "${oracleCase.name}: literal CPU anchor=(${anchor.x},${anchor.y}), channel=$channel",
                )
                val actual = carrier.get(offset + channel).toInt() and 0xFF
                val error = abs(actual - literalChannels[channel])
                assertTrue(
                    error <= tolerance,
                    "${oracleCase.name}: literal actual anchor=(${anchor.x},${anchor.y}), channel=$channel, " +
                            "expected=${literalChannels[channel]}, actual=$actual, tolerance=$tolerance",
                )
            }
            assertEquals(
                255,
                expected.channelAt(anchor.x, anchor.y, 3),
                "${oracleCase.name}: literal CPU anchor=(${anchor.x},${anchor.y}), alpha",
            )
            assertEquals(
                255,
                carrier.get(offset + 3).toInt() and 0xFF,
                "${oracleCase.name}: literal actual anchor=(${anchor.x},${anchor.y}), alpha",
            )
        }
    }

    private class RenderCase(
        val resolverSdkInt: Int,
        val sourceDimensionsAreAuthoritative: Boolean,
        val oracleCase: RawPixelOracle.Case,
        val anchors: List<PixelAnchor> = emptyList(),
        val provisionalRequest: ScreenCaptureParameters? = null,
        val useGuardedCarrier: Boolean = false,
    )

    private class PixelAnchor(
        val x: Int,
        val y: Int,
        val red: Int,
        val green: Int,
        val blue: Int,
    )

    private class RotationCase(
        val rotation: Rotation,
        val outputWidthPx: Int,
        val outputHeightPx: Int,
    )

    private class GuardedCarrier(byteCount: Int) {
        private val endOfLoan = GUARD_SIZE + byteCount
        private val backing = ByteBuffer.allocateDirect(endOfLoan + GUARD_SIZE)
        val carrier: ByteBuffer

        init {
            for (offset in 0 until GUARD_SIZE) {
                backing.put(offset, GUARD_BYTE)
                backing.put(endOfLoan + offset, GUARD_BYTE)
            }
            val window = backing.duplicate()
            val range: Buffer = window
            range.position(GUARD_SIZE)
            range.limit(endOfLoan)
            carrier = window.slice()
        }

        fun assertGuards(caseName: String) {
            for (offset in 0 until GUARD_SIZE) {
                assertEquals(GUARD_BYTE, backing.get(offset), "$caseName: prefix guard byte $offset")
                assertEquals(GUARD_BYTE, backing.get(endOfLoan + offset), "$caseName: suffix guard byte $offset")
            }
        }
    }

    private class CaptureThreadPause {
        private val entered = CountDownLatch(1)
        private val released = CountDownLatch(1)

        fun pause() {
            entered.countDown()
            released.await()
        }

        fun awaitEntry() {
            assertTrue(entered.await(GATE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS), "Capture gate was not reached")
        }

        fun release() {
            released.countDown()
        }
    }

    private class RetirementEgl(
        private val afterBind: () -> Unit = {},
        private val releaseFailure: Exception? = null,
    ) : EglPlatform by AndroidEglPlatform {
        private var setupBound = false
        var contextRetired = false
            private set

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

        override fun releaseThread(): Boolean {
            val released = AndroidEglPlatform.releaseThread()
            // Fault the reported outcome after the native thread resources have actually been released.
            if (released && releaseFailure != null) throw releaseFailure
            return released
        }
    }

    private companion object {
        private const val GATE_TIMEOUT_MILLIS = 10_000L
        private const val DENSITY_DPI = 320
        private const val HIGH_PRECISION_TOLERANCE = 2
        private const val MEDIUM_PRECISION_TOLERANCE = 6
        private const val GRID_TOLERANCE_TEXELS = 1e-3
        private const val GUARD_SIZE = 16
        private const val GUARD_BYTE: Byte = 0x5A
        private val REQUIRED_CROP = CropInsetsPx(left = 1, top = 0, right = 1, bottom = 1)
    }
}
