package io.screenstream.capture.internal.capture

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.os.Build
import android.os.Handler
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Compares real Canvas/OES/GLES readback with [RawPixelOracle] and literal plan and pixel expectations. Tolerances
 * follow the naturally selected shader precision. Separate gated cases verify cleanup and capture-thread exit
 * when a fixture caller stops waiting during setup or disposal.
 */
@RunWith(AndroidJUnit4::class)
internal class GLRendererRawPixelTest {
    // Verification: IMG-01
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

    // Verification: TST-02
    @Test
    fun interruptedSetupRetiresLateSuccessAndRollsBackLateFailure() {
        for (setupFailure in listOf(null, IllegalStateException("EGL setup failed after binding"))) {
            val gate = CaptureThreadPause()
            val egl = RecordingEgl {
                // EGL is current, but the fixture cannot publish the setup outcome before this gate returns.
                gate.pause()
                setupFailure?.let { throw it }
            }
            val caseName = if (setupFailure == null) "late-setup-success" else "late-setup-failure"
            val fixture = CanvasRendererFixture(eglPlatform = egl)
            val interruption = interruptRenderAndClose(fixture, gate, caseName)

            assertEquals(0, fixture.admittedReadTicketCount, "$caseName: admitted read tickets")
            assertEquals(0, fixture.canvasLockAttemptCount, "$caseName: Canvas lock attempts")
            assertEquals(RETIREMENT_OPERATIONS, egl.retirementOperations)
            assertFalse(egl.bindingThread.isAlive)
            if (setupFailure == null) {
                assertContentEquals(emptyArray<Throwable>(), interruption.suppressed, caseName)
            } else {
                assertSame(setupFailure, interruption.suppressed.single())
            }
        }
    }

    // Verification: TST-02
    @Test
    fun interruptedCleanupDrainsDisposalAfterShutdownRequest() {
        val gate = CaptureThreadPause()
        val egl = RecordingEgl()
        val target = object : TargetPlatform by AndroidTargetPlatform {
            private lateinit var handler: Handler

            override fun setFrameListener(
                surfaceTexture: SurfaceTexture,
                listener: SurfaceTexture.OnFrameAvailableListener,
                handler: Handler,
            ) {
                this.handler = handler
                AndroidTargetPlatform.setFrameListener(surfaceTexture, listener, handler)
            }

            override fun clearFrameListener(surfaceTexture: SurfaceTexture) {
                AndroidTargetPlatform.clearFrameListener(surfaceTexture)
                gate.pause()
                // This turn is ahead of the disposal tail, even though shutdown has already been posted.
                check(handler.post { egl.record("queued-lane-marker") })
            }
        }
        val fixture = CanvasRendererFixture(eglPlatform = egl, targetPlatform = target)
        val interruption = interruptRenderAndClose(fixture, gate, "late-disposal")

        assertEquals(1, fixture.admittedReadTicketCount, "late-disposal: admitted read tickets")
        assertEquals(1, fixture.canvasLockAttemptCount, "late-disposal: Canvas lock attempts")
        assertEquals(listOf("queued-lane-marker") + RETIREMENT_OPERATIONS, egl.retirementOperations)
        assertFalse(egl.bindingThread.isAlive)
        assertContentEquals(emptyArray<Throwable>(), interruption.suppressed, "late-disposal")
    }

    private fun interruptRenderAndClose(
        fixture: CanvasRendererFixture,
        gate: CaptureThreadPause,
        caseName: String,
    ): InterruptedException {
        data class RenderOutcome(val renderFailure: Throwable?, val shutdownRequestFailure: Throwable?)

        val renderCase = fullCase(caseName, ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0)), 5, 3)
        val renderResult = FutureTask {
            val shutdownRequestFailure: Throwable?
            val renderFailure = try {
                runCatching {
                    fixture.render(resolvePlan(renderCase), renderCase.oracleCase.targetImage, caseName)
                }.exceptionOrNull()
            } finally {
                // Post behind render teardown even when the coordinator cannot wait for the caller.
                shutdownRequestFailure = runCatching { fixture.requestClose() }.exceptionOrNull()
            }
            RenderOutcome(renderFailure, shutdownRequestFailure)
        }
        val caller = Thread(renderResult, "sce-img01-caller")
        var renderOutcome: RenderOutcome? = null
        var primary: Throwable? = null
        var coordinatorInterrupted = false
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
            val joinReturnedNormally = runCatching {
                caller.join(GATE_TIMEOUT_MILLIS)
            }.onFailure(::recordCoordinatorWaitFailure).isSuccess
            // A timed join can return with the caller still alive. Check exit separately from join return.
            val callerExited = !caller.isAlive
            if (joinReturnedNormally && !callerExited) {
                recordFailure(IllegalStateException("$caseName render caller did not exit"))
            }
            // The retrieved result or caller exit allows the coordinator to close the fixture. Capture-thread
            // exit and retirement are checked separately when the fixture closes.
            if ((renderOutcome != null) || callerExited) {
                if (renderOutcome == null && renderResult.isDone) {
                    val outcome = runCatching { renderResult.get() }.onFailure(::recordCoordinatorWaitFailure).getOrNull()
                    outcome?.renderFailure?.let(::recordFailure)
                    outcome?.shutdownRequestFailure?.let(::recordFailure)
                }
                runCatching { fixture.close() }.onFailure(::recordFailure)
            }
        }
        val renderFailure = renderOutcome?.renderFailure
        if (primary != null && renderFailure is InterruptedException && renderFailure.suppressed.isNotEmpty()) {
            recordFailure(renderFailure)
        }
        if (coordinatorInterrupted) Thread.currentThread().interrupt()
        primary?.let { throw it }
        return assertIs<InterruptedException>(renderFailure, "$caseName: expected the render caller to be interrupted")
    }

    private fun fullCase(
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
    )

    private fun expandedFullCase(
        name: String,
        parameters: ScreenCaptureParameters,
        outputWidthPx: Int,
        outputHeightPx: Int,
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
    )

    private fun verifyCases(cases: List<RenderCase>) {
        val fixture = CanvasRendererFixture()
        var primaryFailure: Throwable? = null
        try {
            for (renderCase in cases) {
                val oracleCase = renderCase.oracleCase
                val expected = RawPixelOracle.expected(oracleCase)
                val plan = resolvePlan(renderCase)
                assertPlan(oracleCase, expected, plan)
                val rendered = fixture.render(plan, oracleCase.targetImage, oracleCase.name)
                assertPixels(renderCase, expected, rendered)
            }
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            try {
                fixture.close()
            } catch (cleanupFailure: Throwable) {
                val primary = primaryFailure
                if (primary != null) {
                    primary.addSuppressed(cleanupFailure)
                } else {
                    throw cleanupFailure
                }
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
        val resolvedPlan = assertIs<SessionPlanResolution.Resolved>(resolved, "${oracleCase.name}: plan was rejected")
        assertEquals(
            renderCase.provisionalRequest != null,
            resolvedPlan.isProvisional,
            "${oracleCase.name}: provisional plan",
        )
        return resolvedPlan.capturePlan
    }

    private fun assertPlan(
        oracleCase: RawPixelOracle.Case,
        expected: RawPixelOracle.ExpectedImage,
        plan: CapturePlan,
    ) {
        val expectedMode = when (oracleCase.expectedTargetMode) {
            RawPixelOracle.TargetMode.Full -> CaptureTargetMode.Full
            RawPixelOracle.TargetMode.Downscaled -> CaptureTargetMode.Downscaled
        }
        assertSame(expectedMode, plan.targetMode, "${oracleCase.name}: target mode")
        assertEquals(oracleCase.expectedTargetWidthPx, plan.minimumTargetWidthPx, "${oracleCase.name}: target width")
        assertEquals(oracleCase.expectedTargetHeightPx, plan.minimumTargetHeightPx, "${oracleCase.name}: target height")
        assertEquals(expected.widthPx, plan.outputWidthPx, "${oracleCase.name}: output width")
        assertEquals(expected.heightPx, plan.outputHeightPx, "${oracleCase.name}: output height")
        assertEquals(expected.sourceLeftPx, plan.appliedSourceRect.leftPx, "${oracleCase.name}: source left")
        assertEquals(expected.sourceTopPx, plan.appliedSourceRect.topPx, "${oracleCase.name}: source top")
        assertEquals(expected.sourceRightPx, plan.appliedSourceRect.rightPx, "${oracleCase.name}: source right")
        assertEquals(expected.sourceBottomPx, plan.appliedSourceRect.bottomPx, "${oracleCase.name}: source bottom")
        assertSame(oracleCase.parameters.rotation, plan.rotation, "${oracleCase.name}: rotation")
        assertSame(oracleCase.parameters.mirror, plan.mirror, "${oracleCase.name}: mirror")
        assertSame(oracleCase.parameters.colorMode, plan.colorMode, "${oracleCase.name}: color mode")
    }

    private fun assertPixels(
        renderCase: RenderCase,
        expected: RawPixelOracle.ExpectedImage,
        rendered: CanvasRendererFixture.Readback,
    ) {
        val oracleCase = renderCase.oracleCase
        val tolerance = when (rendered.precision) {
            EglOwner.FragmentPrecision.High -> HIGH_PRECISION_TOLERANCE
            EglOwner.FragmentPrecision.Medium -> MEDIUM_PRECISION_TOLERANCE
        }
        val carrier = rendered.carrier
        assertTrue(carrier.isDirect, "${oracleCase.name}: carrier must be direct")
        assertFalse(carrier.isReadOnly, "${oracleCase.name}: carrier must be writable")
        assertEquals(0, carrier.position(), "${oracleCase.name}: carrier position")
        assertEquals(expected.widthPx * expected.heightPx * 4, carrier.limit(), "${oracleCase.name}: carrier limit")
        assertEquals(carrier.limit(), carrier.capacity(), "${oracleCase.name}: carrier capacity")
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

    private class CaptureThreadPause {
        private val entered = CountDownLatch(1)
        private val released = CountDownLatch(1)

        fun pause() {
            entered.countDown()
            check(released.await(GATE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) { "Capture gate was not released" }
        }

        fun awaitEntry() {
            assertTrue(entered.await(GATE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS), "Capture gate was not reached")
        }

        fun release() {
            released.countDown()
        }
    }

    private class RecordingEgl(private val afterBind: () -> Unit = {}) : EglPlatform by AndroidEglPlatform {
        val retirementOperations = mutableListOf<String>()
        lateinit var bindingThread: Thread
            private set

        override fun makeCurrent(display: EGLDisplay, surface: EGLSurface, context: EGLContext): Boolean {
            val success = AndroidEglPlatform.makeCurrent(display, surface, context)
            if (success) {
                if (context === EGL14.EGL_NO_CONTEXT) {
                    record("unbind")
                } else {
                    bindingThread = Thread.currentThread()
                    afterBind()
                }
            }
            return success
        }

        override fun destroyContext(display: EGLDisplay, context: EGLContext): Boolean =
            AndroidEglPlatform.destroyContext(display, context).also { if (it) record("destroy-context") }

        override fun destroySurface(display: EGLDisplay, surface: EGLSurface): Boolean =
            AndroidEglPlatform.destroySurface(display, surface).also { if (it) record("destroy-pbuffer") }

        override fun releaseDisplayInitialization(display: EGLDisplay): Boolean =
            AndroidEglPlatform.releaseDisplayInitialization(display).also { if (it) record("release-display-initialization") }

        override fun releaseThread(): Boolean =
            AndroidEglPlatform.releaseThread().also { if (it) record("release-thread") }

        fun record(operation: String) {
            check(Thread.currentThread() === bindingThread) { "$operation did not run on the EGL binding thread" }
            retirementOperations += operation
        }
    }

    private companion object {
        private const val GATE_TIMEOUT_MILLIS = 10_000L
        private const val DENSITY_DPI = 320
        private const val HIGH_PRECISION_TOLERANCE = 2
        private const val MEDIUM_PRECISION_TOLERANCE = 6
        private val REQUIRED_CROP = CropInsetsPx(left = 1, top = 0, right = 1, bottom = 1)
        private val RETIREMENT_OPERATIONS =
            listOf("unbind", "destroy-context", "destroy-pbuffer", "release-display-initialization", "release-thread")
    }
}
