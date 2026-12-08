package io.screenstream.capture.device

import android.app.ActivityManager
import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.SystemClock
import android.view.WindowManager
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import io.screenstream.capture.ColorMode
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.FrameRate
import io.screenstream.capture.Mirror
import io.screenstream.capture.OutputSize
import io.screenstream.capture.Rotation
import io.screenstream.capture.ScreenCaptureEngine
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureSession
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.SourceRegion
import io.screenstream.capture.jpeg.JpegEncoder
import io.screenstream.capture.jpeg.JpegFrameRegistration
import io.screenstream.capture.jpeg.JpegOptions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds

/**
 * Drives real projection checkpoints through the public engine session. Cooperative timeouts bound the checkpoint
 * and cleanup waits. Physical settlement requires its own completion evidence.
 */
internal class ProjectionCaptureFixture private constructor(
    private val history: String,
    private val planned: List<String>,
) {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)
    private val run = ProjectionTestRun()
    private val frames = Channel<OwnedProjectionFrame>(4, BufferOverflow.DROP_OLDEST)
    private val frameCallbacks = AtomicReference(FrameCallbacks())
    private val observerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val observations = ArrayDeque<String>()
    private val evidence = ProjectionEvidence(context, device, run.id)
    private val imageFailures = ArrayList<Throwable>()
    private val diagnosticFailures = ArrayList<Throwable>()
    private var geometryDiagnosticsAttempted = false
    private val reached = ArrayList<String>()
    private val stageResults = linkedMapOf<String, String>()
    private var scenario: ActivityScenario<ProjectionTestActivity>? = null
    private var session: ScreenCaptureSession? = null
    private var jpegEncoder: JpegEncoder? = null
    private var registration: JpegFrameRegistration? = null
    private var originalRequestedOrientation: Int? = null
    private val originalDisplay = readProjectionDisplay(context)
    private val rotationControl = ProjectionRotationControl(context, instrumentation.uiAutomation, device)
    private val originalPolicy: Pair<Int, Int> get() = rotationControl.originalPolicy
    private var sourceResizeLab: ProjectionSourceResizeLab? = null
    private var captureInitialDisplay: ProjectionDisplay? = null
    private var expectedDisplay: ProjectionDisplay? = null
    private var epoch = 0
    private var lastCheckpointSequence = 0L
    private var registryInstalled = false
    private var lastExpected: ProjectionExpectation? = null
    private var requestedQuality = 80
    private var publicStartReturnedNanos: Long? = null
    private var firstFrameWait: FirstJpegCheckpointWait? = null
    private var statsAfterStop: ScreenCaptureStats? = null

    val display: ProjectionDisplay get() = checkNotNull(run.lastDrawnScene).display

    private suspend fun open() {
        check(context.applicationInfo.targetSdkVersion == 37) { "Test APK must target SDK37: ${context.applicationInfo.targetSdkVersion}" }
        check(device.isScreenOn && !context.getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
            "Projection fixture requires an already awake, unlocked device"
        }
        ProjectionTestRuns.add(run)
        registryInstalled = true
        scenario = ActivityScenario.launch(
            Intent(context, ProjectionTestActivity::class.java)
                .putExtra(ProjectionTestRuns.RUN_ID, run.id),
        )
        await("initial measured Activity scene") {
            main { (run.activity?.hasWindowFocus() == true) && (run.lastDrawnScene != null) }
        }
        originalRequestedOrientation = main { checkNotNull(run.activity).requestedOrientation }
        evidence.text(
            "environment", "history=$history\nrun=${run.id}\nAPI=${Build.VERSION.SDK_INT}\nbuild=${Build.FINGERPRINT}\n" +
                    "ABIs=${Build.SUPPORTED_ABIS.contentToString()}\ntarget=${context.applicationInfo.targetSdkVersion}\n" +
                    "originalDisplay=$originalDisplay\noriginalPolicy=$originalPolicy\nplanned=$planned\n"
        )
    }

    suspend fun start(parameters: ScreenCaptureParameters? = null) {
        check(session == null)
        main { checkNotNull(run.activity).requestConsent() }
        approveConsent()
        await("real foreground service promotion") { run.service != null && isProjectionServiceForeground() }
        val service = checkNotNull(run.service)
        val (resultCode, consentData) = run.takeConsent()
        val manager = checkNotNull(service.getSystemService(MediaProjectionManager::class.java))
        val jpeg = JpegEncoder()
        val projection = checkNotNull(manager.getMediaProjection(resultCode, consentData))
        val created = try {
            ScreenCaptureEngine.createSession(service.applicationContext, projection, encoder = jpeg)
        } catch (failure: Throwable) {
            try {
                projection.stop()
            } catch (cleanup: Throwable) {
                failure.addSuppressed(cleanup)
            }
            throw failure
        }
        session = created
        jpegEncoder = jpeg
        run.session = created
        observerScope.launch {
            created.state.collect { state -> record("state=$state"); run.signal() }
        }
        observerScope.launch {
            created.diagnosticEvents.collect { event -> record("diagnostic=$event") }
        }
        registration = jpeg.registerFrameConsumer { frame ->
            // The registration serializes callbacks. Publish callback entry and successful channel send as separate
            // milestones for the instrumentation thread.
            val previous = frameCallbacks.get()
            val entered = previous.copy(
                callbackCount = previous.callbackCount + 1,
                firstCallbackEntryNanos = previous.firstCallbackEntryNanos ?: SystemClock.elapsedRealtimeNanos(),
            )
            frameCallbacks.set(entered)
            // All borrowed access and the ownership copy occur on the receiving callback thread.
            val owned = try {
                OwnedProjectionFrame(
                    run.id, frame.toByteArray(), frame.sequence,
                    frame.outputTimestampElapsedRealtimeNanos, frame.outputInfo, frame.encoderOptions.quality
                )
            } catch (failure: Exception) {
                run.recordHostFailure(failure)
                throw failure
            }
            if (frames.trySend(owned).isSuccess) {
                frameCallbacks.set(
                    entered.copy(
                        successfulSendCount = entered.successfulSendCount + 1,
                        firstSuccessfulSendNanos = entered.firstSuccessfulSendNanos ?: SystemClock.elapsedRealtimeNanos(),
                    )
                )
            }
            run.signal()
        }
        evidence.text(
            "start-input",
            "parameters=${parameters ?: "omitted"}\n" +
                    "expectedParameters=${parameters ?: EXPECTED_DEFAULT_PARAMETERS}\ncaptureMetricsSource=null\n"
        )
        bounded("completed public start") {
            if (parameters == null) created.start() else created.start(parameters)
        }
        publicStartReturnedNanos = SystemClock.elapsedRealtimeNanos()
        run.recordReceipt("public-start-returned")
    }

    suspend fun checkpoint(name: String, parameters: ScreenCaptureParameters = EXPECTED_DEFAULT_PARAMETERS): Unit =
        verifyJpegCheckpoint(name, parameters, requestedQuality)

    suspend fun updateAndCheckpoint(name: String, parameters: ScreenCaptureParameters): Unit =
        verifyJpegCheckpoint(name, parameters, requestedQuality) { checkNotNull(session).updateParameters(parameters) }

    suspend fun updateQualityAndCheckpoint(name: String, parameters: ScreenCaptureParameters, quality: Int): Unit =
        verifyJpegCheckpoint(name, parameters, quality) {
            val engine = checkNotNull(session)
            val before = (engine.state.value as ScreenCaptureState.Active).outputInfo
            checkNotNull(jpegEncoder).updateOptions(JpegOptions(quality))
            val after = engine.state.value
            check(after is ScreenCaptureState.Active && after.outputInfo == before) {
                "JPEG options changed the active capture output: before=$before after=$after"
            }
            requestedQuality = quality
        }

    /** Qualifies the visible source and applied state before matching a fresh JPEG against the current scene. */
    private suspend fun verifyJpegCheckpoint(
        name: String,
        parameters: ScreenCaptureParameters,
        quality: Int,
        update: () -> Unit = {},
    ): Unit = stage(name) {
        checkHostAndSessionHealth()
        val firstWait = if (firstFrameWait == null) FirstJpegCheckpointWait(name).also { firstFrameWait = it } else null
        update()
        var scene = awaitQualifiedSourceScreenshot(name, drawScene(), firstWait)
        if (captureInitialDisplay == null) captureInitialDisplay = scene.display
        val requiredDisplay = expectedDisplay
        check(requiredDisplay == null || scene.display == requiredDisplay) { "Unrequested source geometry change: expected=$requiredDisplay actual=${scene.display}" }
        expectedDisplay = scene.display
        var expected = ProjectionExpectation(scene, parameters, quality)
        lastExpected = expected
        evidence.text("$name-input", "expected=$expected\nscene=$scene\n")
        stageResults[name] = "input-qualified"
        await("$name applied state") {
            (session?.state?.value as? ScreenCaptureState.Active)?.let { expected.matches(it.outputInfo) } == true
        }
        stageResults[name] = "input-and-applied-state-qualified"
        val lowerSequence = lastCheckpointSequence
        var latest: OwnedProjectionFrame? = null
        var matched: MetadataMatchedFrame? = null
        var firstMatched: OwnedProjectionFrame? = null
        var waitTimedOut: Boolean? = null
        var awaitFailure: Throwable? = null
        try {
            firstWait?.startedNanos = SystemClock.elapsedRealtimeNanos()
            waitTimedOut = withTimeoutOrNull(CHECKPOINT_MS.milliseconds) {
                while (true) {
                    currentCoroutineContext().ensureActive()
                    checkHostAndSessionHealth()
                    val candidate = select {
                        frames.onReceive { it }
                        run.changes.onReceive { null }
                    }
                    if (candidate != null) latest = candidate
                    checkHostAndSessionHealth()
                    if (candidate == null) continue
                    if (candidate.runId != run.id || candidate.sequence <= lowerSequence || candidate.outputTimestampElapsedRealtimeNanos < 0) continue
                    if (currentScene() != scene) {
                        val requalified = awaitQualifiedSourceScreenshot("$name-requalified-${candidate.sequence}", scene)
                        check(requalified.display == scene.display) { "Unrequested source geometry change during image qualification" }
                        if (requalified != scene) matched = null
                        scene = requalified
                        expected = ProjectionExpectation(scene, parameters, quality)
                        lastExpected = expected
                        evidence.text("$name-input-${candidate.sequence}", "expected=$expected\nscene=$scene\n")
                    }
                    if (!expected.matches(candidate)) continue
                    val result = ProjectionImageOracle.inspectJpeg(candidate, expected)
                    if (currentScene() != scene) continue
                    matched = MetadataMatchedFrame(candidate, result)
                    if (firstMatched == null) firstMatched = candidate
                    if (result.passed) return@withTimeoutOrNull
                }
            } == null
            if (firstWait != null) firstWait.outcome = readWaitOutcome(waitTimedOut)
            check(!waitTimedOut || currentScene() == scene) { "$name source scene changed before image qualification completed" }
            val finalMatch = matched
            if (waitTimedOut && finalMatch != null) {
                if (finalMatch.verdict.passed) {
                    throw AssertionError(
                        "$name JPEG checkpoint timed out with a passing oracle pair retained for sequence " +
                                "${finalMatch.frame.sequence}; evidence=${evidence.directory.absolutePath}"
                    )
                }
                imageFailures += AssertionError(
                    "$name image/scene failure: ${finalMatch.verdict.errors}; evidence=${evidence.directory.absolutePath}"
                )
            }
        } catch (failure: Throwable) {
            awaitFailure = failure
            if (firstWait != null && firstWait.outcome == null) firstWait.outcome = readWaitOutcome(waitTimedOut)
            throw failure
        } finally {
            var evidenceFailure: Throwable? = null
            fun preserve(action: () -> Unit) {
                try {
                    action()
                } catch (failure: Throwable) {
                    val previous = evidenceFailure
                    if (previous == null) evidenceFailure = failure else previous.addSuppressed(failure)
                }
            }
            // Preserve the latest and matched snapshots even if the wait fails before a passing verdict.
            preserve { firstMatched?.let { evidence.frame("$name-first-matched", it) } }
            preserve { latest?.let { evidence.frame("$name-latest", it) } }
            preserve { matched?.let { evidence.frame("$name-matched", it.frame) } }
            preserve {
                evidence.text(
                    "$name-frame-await",
                    "passed=${waitTimedOut == false}\nwaitTimedOut=$waitTimedOut\n" +
                            "verdict=${matched?.verdict}\nfailure=${awaitFailure?.stackTraceToString()}\n"
                )
            }
            evidenceFailure?.let { failure ->
                if (awaitFailure != null) awaitFailure.addSuppressed(failure) else throw failure
            }
        }
        checkHostAndSessionHealth()
        val current = session?.state?.value
        check(current is ScreenCaptureState.Active && expected.matches(current.outputInfo)) {
            "$name lost its healthy applied configuration: $current"
        }
        val passed = waitTimedOut == false
        evidence.text(
            "$name-verdict", "passed=$passed\nexpected=$expected\nlastVerdict=${matched?.verdict}\n" +
                    "reached=$reached\nstate=$current\n${observations()}\n${run.receipts.joinToString("\n")}\n"
        )
        val finalMatch = checkNotNull(matched) {
            "$name received no fresh frame with independent expected metadata; dependent stages are unreached"
        }
        stageResults[name] = if (passed) "exercised-image-pass" else "exercised-image-fail"
        lastCheckpointSequence = maxOf(lastCheckpointSequence, finalMatch.frame.sequence)
        if (!finalMatch.verdict.passed && !geometryDiagnosticsAttempted &&
            InstrumentationRegistry.getArguments().getString("engine.captureGeometryDiagnostics") == "true"
        ) {
            // When opted in, capture diagnostics once, after a source-qualified checkpoint failed its image oracle.
            geometryDiagnosticsAttempted = true
            try {
                diagnosticFailures += evidence.captureGeometryDiagnostics(instrumentation.uiAutomation, history, name, finalMatch.frame)
            } catch (failure: Throwable) {
                diagnosticFailures += failure
            }
        }
        // A recorded image failure allows later independent checkpoints while the source and session remain qualified.
    }

    private class MetadataMatchedFrame(val frame: OwnedProjectionFrame, val verdict: ProjectionImageVerdict)

    private data class FrameCallbacks(
        val callbackCount: Long = 0,
        val firstCallbackEntryNanos: Long? = null,
        val successfulSendCount: Long = 0,
        val firstSuccessfulSendNanos: Long? = null,
    )

    /** Elapsed-realtime samples for the first checkpoint. Frame callbacks can already be active before this wait. */
    private class FirstJpegCheckpointWait(val checkpoint: String) {
        var sourceScreenshotQualifiedNanos: Long? = null
        var startedNanos: Long? = null
        var outcome: JpegCheckpointWaitOutcome? = null
    }

    private class JpegCheckpointWaitOutcome(
        val endedNanos: Long,
        val timedOut: Boolean?,
        val callbacks: FrameCallbacks,
        val stats: ScreenCaptureStats?,
    )

    private fun readWaitOutcome(timedOut: Boolean?): JpegCheckpointWaitOutcome =
        JpegCheckpointWaitOutcome(SystemClock.elapsedRealtimeNanos(), timedOut, frameCallbacks.get(), session?.stats?.value)

    suspend fun invalidCropAndRecover(name: String, invalid: ScreenCaptureParameters, valid: ScreenCaptureParameters) {
        stage(name) {
            checkHostAndSessionHealth()
            val before = checkNotNull(lastExpected)
            checkNotNull(session).updateParameters(invalid)
            val suspended = bounded("$name InvalidRequest suspension") {
                checkNotNull(session).state.first { state ->
                    checkHostAndSessionHealth()
                    state is ScreenCaptureState.Suspended && state.requestedParameters == invalid
                } as ScreenCaptureState.Suspended
            }
            check(suspended.problem == ScreenCaptureProblem.InvalidRequest) { "Unexpected suspended problem: $suspended" }
            check(before.matches(suspended.lastOutputInfo)) { "Suspension lost historical applied metadata: $suspended" }
            evidence.text("$name-suspended", "request=$invalid\nstate=$suspended\n${observations()}\n")
            stageResults[name] = "exercised-expected-suspension-pass"
        }
        updateAndCheckpoint("recovered", valid)
    }

    suspend fun rotateDisplayAndCheckpoint(name: String, parameters: ScreenCaptureParameters): Unit =
        changeDisplayRotation(name, parameters, returnToOriginal = false)

    suspend fun restoreDisplayRotationAndCheckpoint(name: String, parameters: ScreenCaptureParameters): Unit =
        changeDisplayRotation(name, parameters, returnToOriginal = true)

    private suspend fun changeDisplayRotation(name: String, parameters: ScreenCaptureParameters, returnToOriginal: Boolean) {
        stage("$name-platform") {
            checkHostAndSessionHealth()
            check(main { checkNotNull(run.activity).resources.configuration.smallestScreenWidthDp < 600 }) {
                "Real rotation is qualified only for phone windows below600dp"
            }
            val initial = checkNotNull(captureInitialDisplay) { "A real initial capture checkpoint must precede rotation" }
            check(initial.rotation in 0..3 && originalPolicy.first in 0..1 && originalPolicy.second in 0..3)
            val naturalPortrait = if (initial.rotation % 2 == 0) initial.width < initial.height else initial.height < initial.width
            check(naturalPortrait) { "This fixture qualifies natural-portrait phones; initial=$initial" }
            if (!rotationControl.rotationChangeAttempted) {
                check(rotationControl.readRotationPolicy() == originalPolicy) { "Device rotation policy changed before test control" }
                check(originalPolicy.first != 0 || originalPolicy.second == initial.rotation) {
                    "Locked initial policy does not describe the measured initial rotation"
                }
                check(rotationControl.deviceDisplayMatches(initial.width, initial.height, initial.rotation)) {
                    "Initial source differs from the actual controller display: ${displayAndHostDiagnostics()}"
                }
                rotationControl.rememberBaseline(initial)
            }
            val targetWidth = if (returnToOriginal) initial.width else initial.height
            val targetHeight = if (returnToOriginal) initial.height else initial.width
            val targetRotation = if (returnToOriginal) initial.rotation else (initial.rotation + 1) % 4
            val oldGeneration = run.drawGeneration.get()
            val target = "display=${targetWidth}x$targetHeight rotation=$targetRotation lockedPolicy=${0 to targetRotation} generation>$oldGeneration"
            evidence.text("$name-platform-before", "target=$target\n${displayAndHostDiagnostics()}\n")
            var primary: Throwable? = null
            try {
                // Rotate the default display and wait for the Activity to draw in the measured geometry.
                rotationControl.rotateTo(targetRotation)
                awaitDeviceCondition("$name actual platform rotation/layout") {
                    checkHostAndSessionHealth()
                    val scene = run.lastDrawnScene
                    rotationControl.deviceDisplayMatches(
                        targetWidth,
                        targetHeight,
                        targetRotation
                    ) && rotationControl.readRotationPolicy() == (0 to targetRotation) &&
                            scene != null && scene.generation > oldGeneration && scene.display.width == targetWidth &&
                            scene.display.height == targetHeight && scene.display.rotation == targetRotation &&
                            scene.activityIdentity == System.identityHashCode(run.activity)
                }
                expectedDisplay = checkNotNull(run.lastDrawnScene).display
                check(main { run.activity?.requestedOrientation == originalRequestedOrientation }) {
                    "Test Activity orientation request changed during display control"
                }
                stageResults["$name-platform"] = "qualified-actual-display-change"
            } catch (failure: Throwable) {
                primary = failure
                throw failure
            } finally {
                try {
                    evidence.text("$name-platform-observed", "target=$target\n${displayAndHostDiagnostics()}\n")
                } catch (evidenceFailure: Throwable) {
                    if (primary != null) primary.addSuppressed(evidenceFailure) else throw evidenceFailure
                }
            }
        }
        checkpoint(name, parameters)
    }

    suspend fun sourceAspectResizeLab() {
        stage("lab-eligibility") {
            check(InstrumentationRegistry.getArguments().getString("engine.sourceResizeLab") == "true") {
                "The source-resize lab requires explicit engine.sourceResizeLab=true"
            }
            check(
                Build.VERSION.SDK_INT == 37 && Build.PRODUCT.startsWith("sdk_gphone") &&
                        Build.DEVICE.startsWith("emu") && Build.HARDWARE in setOf("ranchu", "goldfish")
            ) {
                "This source-resize lab is qualified only for the API37 Android emulator"
            }
            check(display == ProjectionDisplay(1080, 2400, 420, 0) && rotationControl.deviceDisplayMatches(1080, 2400, 0)) {
                "The lab requires an initial logical1080x2400/420 portrait source: ${displayAndHostDiagnostics()}"
            }
            val owner = ProjectionSourceResizeLab(context, instrumentation.uiAutomation)
            check(
                owner.original.size.effective == LabSize(1080, 2400) && owner.original.density.effective == 420 &&
                        owner.original.rotationPolicy == originalPolicy
            ) { "Inconsistent initial lab environment: ${owner.original}" }
            check(sourceLayoutMatches(1080, 2400, 420, -1)) { "Initial full-window source is unqualified: ${displayAndHostDiagnostics()}" }
            sourceResizeLab = owner
            evidence.text("source-resize-original", "saved=${owner.original}\n${displayAndHostDiagnostics()}\n${owner.receipts.joinToString("\n")}\n")
            stageResults["lab-eligibility"] = "qualified-emulator-and-saved-environment"
        }
        start()
        checkpoint("initial")
        changeSourceSizeAndCheckpoint("shrunk", LabSize(480, 960), restore = false)
        changeSourceSizeAndCheckpoint("restored", LabSize(1080, 2400), restore = true)
    }

    private suspend fun changeSourceSizeAndCheckpoint(name: String, target: LabSize, restore: Boolean) {
        val owner = checkNotNull(sourceResizeLab)
        stage("$name-platform") {
            checkHostAndSessionHealth()
            val oldGeneration = run.drawGeneration.get()
            val shrunk = LabSize(480, 960)
            val shrunkState = LabSizeState(owner.original.size.physical, shrunk.takeUnless { it == owner.original.size.physical })
            val expectedSize = if (restore) owner.original.size else shrunkState
            evidence.text(
                "$name-size-before", "targetLogical=$target expectedWm=$expectedSize\n" +
                        "current=${owner.readEnvironment()}\n${displayAndHostDiagnostics()}\n"
            )
            var primary: Throwable? = null
            try {
                check(owner.readEnvironment() == if (restore) owner.original.copy(size = shrunkState) else owner.original) {
                    "Lab environment changed outside the expected size history"
                }
                if (restore) owner.restoreExact() else owner.setDisplaySizeOverride(target)
                check(owner.readEnvironment() == owner.original.copy(size = expectedSize)) {
                    "wm did not establish the exact logical override while preserving physical/density/policy/night state"
                }
                awaitDeviceCondition("$name actual source display/window/layout") {
                    checkHostAndSessionHealth()
                    rotationControl.deviceDisplayMatches(target.width, target.height, 0) && rotationControl.readRotationPolicy() == originalPolicy &&
                            sourceLayoutMatches(target.width, target.height, owner.original.density.effective, oldGeneration)
                }
                expectedDisplay = ProjectionDisplay(target.width, target.height, owner.original.density.effective, 0)
                stageResults["$name-platform"] = "qualified-actual-logical-source-change"
            } catch (failure: Throwable) {
                primary = failure
                throw failure
            } finally {
                try {
                    evidence.text(
                        "$name-size-observed", "targetLogical=$target expectedWm=$expectedSize\n" +
                                "current=${owner.readEnvironment()}\n${displayAndHostDiagnostics()}\n${owner.receipts.joinToString("\n")}\n"
                    )
                } catch (evidenceFailure: Throwable) {
                    if (primary != null) primary.addSuppressed(evidenceFailure) else throw evidenceFailure
                }
            }
        }
        // Corroborate the platform resize with an independent applied-geometry and JPEG checkpoint.
        checkpoint(name)
    }

    private fun sourceLayoutMatches(width: Int, height: Int, density: Int, afterGeneration: Long): Boolean = main {
        val activity = run.activity ?: return@main false
        val scene = run.lastDrawnScene ?: return@main false
        if (Build.VERSION.SDK_INT < 30) return@main false
        val bounds = activity.getSystemService(WindowManager::class.java).currentWindowMetrics.bounds
        scene.generation > afterGeneration && scene.activityIdentity == System.identityHashCode(activity) &&
                scene.display == ProjectionDisplay(width, height, density, 0) && scene.view == PixelRect(0, 0, width, height) &&
                bounds.left == 0 && bounds.top == 0 && bounds.width() == width && bounds.height() == height &&
                activity.sceneView.width == width && activity.sceneView.height == height
    }

    private fun awaitDeviceCondition(description: String, predicate: () -> Boolean) {
        // UiDevice.wait re-evaluates the predicate, so it sees asynchronous Settings changes without a View redraw.
        check(device.wait(Condition { predicate() }, CHECKPOINT_MS)) {
            "Timed out: $description; ${displayAndHostDiagnostics()}"
        }
    }

    private fun displayAndHostDiagnostics(): String {
        val controller = rotationControl.controllerFacts()
        val host = main {
            val activity = run.activity
            if (activity == null) {
                "activity=absent"
            } else {
                val configuration = activity.resources.configuration
                val manager = activity.getSystemService(WindowManager::class.java)
                val metrics = if (Build.VERSION.SDK_INT >= 30) {
                    "currentWindow=${manager.currentWindowMetrics.bounds} maximumWindow=${manager.maximumWindowMetrics.bounds}"
                } else {
                    "windowMetrics=unavailable-below30"
                }
                val view = activity.sceneView
                val position = IntArray(2)
                view.getLocationOnScreen(position)
                "activity=${System.identityHashCode(activity)} requestedOrientation=${activity.requestedOrientation} " +
                        "configurationOrientation=${configuration.orientation} screenDp=${configuration.screenWidthDp}x${configuration.screenHeightDp} " +
                        "smallestDp=${configuration.smallestScreenWidthDp} density=${configuration.densityDpi} $metrics " +
                        "view=${position.contentToString()} ${view.width}x${view.height} viewDisplayRotation=${view.display?.rotation} " +
                        "contextDisplay=${readProjectionDisplay(activity)}"
            }
        }
        return "$controller\npolicy=${rotationControl.readRotationPolicy()} originalPolicy=$originalPolicy\n$host\n" +
                "drawGeneration=${run.drawGeneration.get()} lastMeasuredScene=${run.lastDrawnScene}"
    }

    private suspend fun drawScene(): ProjectionScene {
        val before = run.drawGeneration.get()
        epoch++
        check(epoch in 1..7) { "Checkpoint marker colors must be distinct from the initial scene and earlier checkpoints" }
        main {
            run.requestedSceneEpoch = epoch
            checkNotNull(run.activity).sceneView.invalidate()
        }
        await("scene$epoch measured draw") {
            run.lastDrawnScene?.let {
                it.epoch == epoch && it.generation > before &&
                        it.activityIdentity == System.identityHashCode(run.activity)
            } == true
        }
        return checkNotNull(run.lastDrawnScene).also { check(it.runId == run.id && it.epoch == epoch) }
    }

    private fun currentScene(): ProjectionScene? = main {
        val activity = run.activity ?: return@main null
        val scene = run.lastDrawnScene ?: return@main null
        if (scene.runId != run.id || scene.epoch != epoch ||
            scene.activityIdentity != System.identityHashCode(activity) ||
            scene.display != readProjectionDisplay(activity) || !activity.sceneView.matchesCurrentLayout(scene)
        ) {
            activity.sceneView.invalidate()
            return@main null
        }
        scene
    }

    private suspend fun awaitQualifiedSourceScreenshot(name: String, scene: ProjectionScene, firstWait: FirstJpegCheckpointWait? = null): ProjectionScene {
        var qualifiedScene = scene
        var latest: Bitmap? = null
        var verdict: ProjectionImageVerdict? = null
        var observations = 0
        var primary: Throwable? = null
        try {
            // View.onDraw records geometry before presentation. Poll display screenshots until the source scene
            // qualifies for the separate JPEG oracle.
            val qualified = withTimeoutOrNull(CHECKPOINT_MS.milliseconds) {
                while (true) {
                    checkHostAndSessionHealth()
                    val measured = currentScene()
                    if (measured == null) {
                        run.changes.receive()
                        continue
                    }
                    qualifiedScene = measured
                    val captured = checkNotNull(instrumentation.uiAutomation.takeScreenshot()) { "Native input screenshot unavailable" }
                    latest?.recycle()
                    latest = captured
                    observations++
                    val sourceScreenshotVerdict = ProjectionImageOracle.qualifySourceScreenshot(captured, qualifiedScene)
                    verdict = sourceScreenshotVerdict
                    if (sourceScreenshotVerdict.passed && currentScene() == qualifiedScene) return@withTimeoutOrNull true
                    val nextFrame = CompletableDeferred<Unit>()
                    main { run.activity?.sceneView?.postOnAnimation { nextFrame.complete(Unit) } }
                    select {
                        nextFrame.onAwait { }
                        run.changes.onReceive { }
                    }
                }
                @Suppress("UNREACHABLE_CODE")
                false
            } == true
            if (qualified && firstWait != null) firstWait.sourceScreenshotQualifiedNanos = SystemClock.elapsedRealtimeNanos()
            evidence.text("$name-native-oracle", "qualified=$qualified observations=$observations\nscene=$qualifiedScene\n$verdict\n")
            check(qualified) { "Native scene is unqualified: ${verdict?.errors}" }
            return qualifiedScene
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            latest?.let { screenshot ->
                try {
                    evidence.writeAndExport("$name-native", "png") { target ->
                        target.outputStream().buffered().use { stream -> check(screenshot.compress(Bitmap.CompressFormat.PNG, 100, stream)) }
                    }
                } catch (evidenceFailure: Throwable) {
                    if (primary != null) primary.addSuppressed(evidenceFailure) else throw evidenceFailure
                } finally {
                    screenshot.recycle()
                }
            }
        }
    }

    private suspend fun stage(name: String, action: suspend () -> Unit) {
        reached += name
        stageResults[name] = "attempted"
        var primary: Throwable? = null
        try {
            action()
        } catch (failure: Throwable) {
            primary = failure
            stageResults[name] = "structural-failure-from-${stageResults[name]}: ${failure.message}"
            throw failure
        } finally {
            try {
                evidence.text(
                    "$name-stage", "stage=$name\nstatus=${stageResults[name]}\nstate=${session?.state?.value}\n" +
                            "failure=${primary?.stackTraceToString()}\n${observations()}\n"
                )
            } catch (evidenceFailure: Throwable) {
                if (primary != null) primary.addSuppressed(evidenceFailure) else throw evidenceFailure
            }
        }
    }

    private fun approveConsent() {
        checkNotNull(device.wait(Until.findObject(By.res("android:id/button1").pkg("com.android.systemui")), CONSENT_MS)) {
            "Real MediaProjection consent unavailable; qualify SystemUI selectors"
        }
        evidence.ui("consent-before")
        val legacy = device.findObject(By.res("com.android.systemui:id/screen_share_mode_spinner"))
        val modern = device.findObject(By.res("com.android.systemui:id/screen_share_mode_options"))
        val spinner = legacy ?: modern
        if (spinner != null) {
            val resources = context.packageManager.getResourcesForApplication("com.android.systemui")
            val resourceName = if (legacy != null) "screen_share_permission_dialog_option_entire_screen"
            else "media_projection_entry_app_permission_dialog_option_text_entire_screen"
            val stringId = resources.getIdentifier(resourceName, "string", "com.android.systemui")
            check(stringId != 0) { "SystemUI whole-display consent option is unqualified" }
            val wholeDisplay = resources.getString(stringId)
            spinner.click()
            evidence.ui("consent-options")
            checkNotNull(device.wait(Until.findObject(By.text(wholeDisplay).pkg("com.android.systemui")), CONSENT_MS)).click()
            val spinnerId = if (legacy != null) "com.android.systemui:id/screen_share_mode_spinner"
            else "com.android.systemui:id/screen_share_mode_options"
            check(device.wait(Until.hasObject(By.res(spinnerId).hasDescendant(By.text(wholeDisplay))), CONSENT_MS)) {
                "SystemUI did not confirm whole-display consent selection"
            }
        } else {
            check(Build.VERSION.SDK_INT < 34) { "Modern consent has no qualified whole-display selector" }
        }
        evidence.ui("consent-whole-display")
        checkNotNull(device.findObject(By.res("android:id/button1").pkg("com.android.systemui"))).click()
    }

    private suspend fun await(description: String, predicate: () -> Boolean) {
        bounded(description) {
            while (!predicate()) {
                checkHostAndSessionHealth(); run.changes.receive()
            }
            checkHostAndSessionHealth()
        }
    }

    private suspend fun <T> bounded(description: String, action: suspend () -> T): T = try {
        withTimeout(CHECKPOINT_MS.milliseconds) { action() }
    } catch (failure: TimeoutCancellationException) {
        throw AssertionError("Timed out: $description; state=${session?.state?.value}; run=${run.id}", failure)
    }

    private fun checkHostAndSessionHealth() {
        run.hostFailure.get()?.let { throw AssertionError("Projection host failed", it) }
        val state = session?.state?.value
        check(state !is ScreenCaptureState.Failed && state !is ScreenCaptureState.Stopped) {
            "Session ended; dependent stages are unreached: $state"
        }
    }

    @Suppress("DEPRECATION")
    private fun isProjectionServiceForeground(): Boolean = context.getSystemService(ActivityManager::class.java)
        .getRunningServices(Int.MAX_VALUE).any { it.service.className == ProjectionTestService::class.java.name && it.foreground }

    private fun record(value: String) {
        synchronized(observations) {
            if (observations.size == 64) observations.removeFirst()
            observations.addLast(value)
        }
    }

    private fun observations(): String = synchronized(observations) { observations.joinToString("\n") }

    private fun <T> main(action: () -> T): T {
        val result = AtomicReference<Result<T>>()
        instrumentation.runOnMainSync { result.set(runCatching(action)) }
        return result.get().getOrThrow()
    }

    private suspend fun cleanup(): List<Throwable> {
        val failures = ArrayList<Throwable>()
        suspend fun attempt(description: String, action: suspend () -> Unit) {
            try {
                bounded(description, action)
            } catch (failure: Throwable) {
                failures += AssertionError(description, failure)
            }
        }
        run.closing = true
        attempt("session stop containment") {
            session?.let { session ->
                session.stop()
                statsAfterStop = session.stats.value
            }
        }
        var consumerUnregistered = registration == null
        attempt("registration completion") { registration?.unregister(); consumerUnregistered = true }
        if (rotationControl.rotationChangeAttempted) {
            val baseline = checkNotNull(rotationControl.baseline)
            attempt("restore saved user rotation locked checkpoint") {
                rotationControl.lockToSavedUserRotation()
                awaitDeviceCondition("saved user rotation locked checkpoint") { rotationControl.lockedUserRotationMatches() }
            }
            if (originalPolicy.first != 0) {
                attempt("restore automatic rotation policy") {
                    rotationControl.restoreAutomaticPolicy()
                    awaitDeviceCondition("restored automatic rotation policy") { rotationControl.readRotationPolicy().first == originalPolicy.first }
                }
            }
            attempt("restore exact saved user rotation value") { rotationControl.restoreSavedUserRotationValue() }
            attempt("verify original rotation policy and actual geometry together") {
                awaitDeviceCondition("original rotation policy and actual geometry") {
                    rotationControl.originalStateMatches() &&
                            run.lastDrawnScene?.display == baseline && main { run.activity?.requestedOrientation == originalRequestedOrientation }
                }
            }
            attempt("save rotation restoration receipt") {
                evidence.text(
                    "rotation-restoration", "baseline=$baseline originalActivityRequest=$originalRequestedOrientation\n" +
                            "${displayAndHostDiagnostics()}\nrestorationFailures=${failures.map { it.message }}\n"
                )
            }
        }
        sourceResizeLab?.let { owner ->
            attempt("restore exact original display-size override") { owner.restoreExact() }
            attempt("verify original logical controller/window/source geometry") {
                val originalSize = owner.original.size.effective
                awaitDeviceCondition("original logical source geometry after size restoration") {
                    rotationControl.deviceDisplayMatches(originalSize.width, originalSize.height, 0) &&
                            sourceLayoutMatches(originalSize.width, originalSize.height, owner.original.density.effective, -1)
                }
            }
            attempt("verify original physical/override/density/rotation/night state") {
                check(owner.readEnvironment() == owner.original) { "Original lab environment was not restored exactly" }
            }
            attempt("save display-size restoration receipt") {
                evidence.text(
                    "source-resize-restoration", "saved=${owner.original}\ncurrent=${owner.readEnvironment()}\n" +
                            "${displayAndHostDiagnostics()}\nrestorationFailures=${failures.map { it.message }}\n${owner.receipts.joinToString("\n")}\n"
                )
            }
        }
        attempt("foreground service shutdown") {
            main {
                run.service?.let { service -> service.stopForeground(Service.STOP_FOREGROUND_REMOVE); service.stopSelf() }
            }
            if (run.service != null) while (!run.serviceDestroyed) run.changes.receive()
        }
        attempt("Activity closure") { scenario?.close() }
        attempt("saved device policy verification") { check(rotationControl.readRotationPolicy() == originalPolicy) }
        attempt("test notification channel removal") {
            if (Build.VERSION.SDK_INT >= 26 && run.service == null) {
                context.getSystemService(NotificationManager::class.java).deleteNotificationChannel(ProjectionTestService.CHANNEL)
            }
        }
        observerScope.cancel()
        // Keep the registry entry until consumer cleanup is complete and the Service and Activity references are clear.
        if (registryInstalled && consumerUnregistered && run.service == null && run.activity == null) ProjectionTestRuns.remove(run)
        return failures
    }

    private fun reportOutcome(failure: Throwable?) {
        evidence.text(
            "history-outcome", "history=$history\nrun=${run.id}\nplanned=$planned\nreached=$reached\n" +
                    "unreached=${planned.filterNot { it in reached }}\nstageResults=$stageResults\nimageFailures=${imageFailures.map { it.message }}\n" +
                    "failure=${failure?.stackTraceToString()}\nstate=${session?.state?.value}\n" +
                    "policy=${rotationControl.readRotationPolicy()} original=$originalPolicy\n${observations()}\n${run.receipts.joinToString("\n")}\n"
        )
    }

    private fun reportFirstJpegCheckpointWait() {
        val wait = firstFrameWait
        val outcome = wait?.outcome
        val nominalDeadline = wait?.startedNanos?.plus(CHECKPOINT_MS.milliseconds.inWholeNanoseconds)
        evidence.text(
            "first-frame-receipt",
            "history=$history\nrun=${run.id}\ncheckpoint=${wait?.checkpoint}\nclock=elapsedRealtimeNanos\n" +
                    "publicStartReturnedNanos=$publicStartReturnedNanos\nnativeQualifiedNanos=${wait?.sourceScreenshotQualifiedNanos}\n" +
                    "jpegWaitStartedNanos=${wait?.startedNanos}\njpegWaitNominalDeadlineNanos=$nominalDeadline\n" +
                    "jpegWaitEndedNanos=${outcome?.endedNanos}\njpegWaitTimedOut=${outcome?.timedOut}\n" +
                    "callbacksAtWaitOutcome=${outcome?.callbacks}\nstatsAtWaitOutcome=${outcome?.stats}\n" +
                    "callbacksAtExport=${frameCallbacks.get()}\nstatsAfterStop=$statsAfterStop\n"
        )
    }

    internal companion object {
        private const val CHECKPOINT_MS: Long = 15_000
        private const val CONSENT_MS: Long = 10_000

        val EXPECTED_DEFAULT_PARAMETERS: ScreenCaptureParameters = ScreenCaptureParameters(
            sourceRegion = SourceRegion.Full,
            crop = CropInsetsPx(0, 0, 0, 0),
            outputSize = OutputSize.ScaleFactor(0.5),
            rotation = Rotation.Degrees0,
            mirror = Mirror.None,
            colorMode = ColorMode.Color,
            frameRate = FrameRate.Auto,
        )

        fun history(name: String, planned: List<String>, action: suspend ProjectionCaptureFixture.() -> Unit) {
            runBlocking {
                val fixture = ProjectionCaptureFixture(name, planned)
                var primary: Throwable? = null
                try {
                    fixture.open()
                    fixture.action()
                    check(fixture.reached == planned && fixture.stageResults.keys.toList() == planned) {
                        "History $name reached ${fixture.reached}. Planned stages were $planned."
                    }
                    check(fixture.stageResults.values.all { it.startsWith("exercised-") || it.startsWith("qualified-") }) {
                        "History $name left unfinished stages: ${fixture.stageResults}"
                    }
                } catch (failure: Throwable) {
                    primary = fixture.imageFailures.firstOrNull() ?: failure
                    if (primary !== failure) primary.addSuppressed(failure)
                }
                for (failure in fixture.imageFailures) {
                    val previous = primary
                    if (previous == null) primary = failure else if (previous !== failure) previous.addSuppressed(failure)
                }
                for (failure in fixture.diagnosticFailures) {
                    val previous = primary
                    if (previous == null) primary = failure else previous.addSuppressed(failure)
                }
                for (failure in fixture.cleanup()) {
                    val previous = primary
                    if (previous == null) primary = failure else previous.addSuppressed(failure)
                }
                try {
                    fixture.reportOutcome(primary)
                } catch (failure: Throwable) {
                    val previous = primary
                    if (previous == null) primary = failure else previous.addSuppressed(failure)
                }
                try {
                    fixture.reportFirstJpegCheckpointWait()
                } catch (failure: Throwable) {
                    val previous = primary
                    if (previous == null) primary = failure else previous.addSuppressed(failure)
                }
                primary?.let { throw it }
            }
        }
    }
}

internal fun ProjectionCaptureFixture.explicitHalfSizeStretchParameters(): ScreenCaptureParameters = ScreenCaptureParameters(
    outputSize = OutputSize.TargetSize((display.width + 1) / 2, (display.height + 1) / 2, OutputSize.ContentMode.Stretch),
)
