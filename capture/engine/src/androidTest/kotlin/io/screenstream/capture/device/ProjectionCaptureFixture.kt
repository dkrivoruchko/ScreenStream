package io.screenstream.capture.device

import android.app.Activity
import android.app.ActivityManager
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Intent
import android.graphics.Bitmap
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import io.screenstream.capture.CaptureOutputInfo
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
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.SourceRegion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.junit.Assume.assumeTrue
import org.junit.AssumptionViolatedException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Uses real projection consent and independently measured scene geometry and pixels at each checkpoint. */
internal class ProjectionCaptureFixture private constructor(
    private val history: String,
    private val planned: List<String>,
    private val shutdown: Shutdown,
    edgeToEdgeScene: Boolean,
) {
    enum class Shutdown { Requested, External }

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.context
    private val mainHandler = Handler(Looper.getMainLooper())
    private val device = UiDevice.getInstance(instrumentation)
    private val run = ProjectionTestRun(edgeToEdgeScene)
    private val encoder = RecordingProjectionEncoder(run::signal)
    private val observerJob = SupervisorJob()
    private val observerScope = CoroutineScope(observerJob + Dispatchers.Default)
    private val evidence = ProjectionEvidence(context, device, run.id)
    private val reached = ArrayList<String>()
    private val stageResults = linkedMapOf<String, String>()
    private val imageFailures = ArrayList<Throwable>()
    private var scenario: ActivityScenario<ProjectionTestActivity>? = null
    private var originalRequestedOrientation: Int? = null
    private val originalDisplay = readProjectionDisplay(context)
    private val rotationControl = ProjectionRotationControl(context, instrumentation.uiAutomation, device)
    private val originalPolicy: Pair<Int, Int> get() = rotationControl.originalPolicy
    private var sourceResizeControl: ProjectionDisplaySizeControl? = null
    private var captureInitialDisplay: ProjectionDisplay? = null
    private var expectedDisplay: ProjectionDisplay? = null
    private var singleApp = false
    lateinit var coveringSceneReference: ProjectionScene
        private set
    private var epoch = 0
    private var lastCheckpointSequence = 0L
    private var registryInstalled = false
    private var lastExpected: ProjectionExpectation? = null
    private var session: ScreenCaptureSession? = null
    private var encoderCloseChecked = false

    val display: ProjectionDisplay get() = checkNotNull(run.lastDrawnScene).display

    /** Provides public session state and stop results for the external-stop and visibility histories. */
    val captureSession: ScreenCaptureSession get() = checkNotNull(session)

    /** Names the scene task in the picker. Its consent host is excluded from Recents. */
    val pickerAppName: String get() = context.packageManager.getApplicationLabel(context.applicationInfo).toString()

    /** Returns a stable pixel and metadata snapshot only if a submission newer than [afterSequence] exists. */
    fun lastFrame(afterSequence: Long = 0): OwnedProjectionFrame? = encoder.frameAfter(afterSequence)

    /** Reads the last applied output from the public state, including terminal states. */
    val lastOutputInfo: CaptureOutputInfo?
        get() = when (val state = session?.state?.value) {
            is ScreenCaptureState.Active -> state.outputInfo
            is ScreenCaptureState.Reconfiguring -> state.lastOutputInfo
            is ScreenCaptureState.Suspended -> state.lastOutputInfo
            is ScreenCaptureState.Stopped -> state.lastOutputInfo
            is ScreenCaptureState.Failed -> state.lastOutputInfo
            else -> null
        }

    /** Waits for physical encoder close separately from the logical stop result. */
    suspend fun verifyEncoderClose() {
        bounded("encoder close") { encoder.awaitClose() }
        encoderCloseChecked = true
        encoder.verifyClosed()
    }

    /** Supplies the bounded encoder event log for diagnostic receipts. */
    fun encoderLog(): String = encoder.describeEvents()

    /** Exports an observation without imposing a test verdict. */
    fun evidenceText(name: String, value: String) = evidence.text(name, value)

    fun evidenceFailedFrame(name: String, frame: OwnedProjectionFrame) = evidence.failedFrame(name, frame)

    fun selectedTaskReference(): ProjectionExpectation = checkNotNull(lastExpected)

    /** Inspects all submissions in a cover history, including frames that a later submission replaces. */
    suspend fun inspectFramesDuringCover(
        inspect: (OwnedProjectionFrame) -> Unit,
        action: suspend () -> Unit,
    ) {
        encoder.observeFrames(inspect)
        try {
            action()
        } finally {
            encoder.observeFrames(null)
        }
    }

    /** Waits for public state without filtering terminal results. */
    suspend fun awaitSessionState(
        description: String,
        predicate: (ScreenCaptureState) -> Boolean,
    ): ScreenCaptureState = bounded(description) { captureSession.state.first(predicate) }

    private suspend fun open() {
        check(context.applicationInfo.targetSdkVersion == 37) {
            "Test APK must target SDK37: ${context.applicationInfo.targetSdkVersion}"
        }
        check(device.isScreenOn && !context.getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
            "Projection fixture requires an already awake, unlocked device"
        }
        ProjectionTestRuns.add(run)
        registryInstalled = true
        scenario = ActivityScenario.launch(runIntent(ProjectionTestActivity::class.java))
        await("initial measured Activity scene") {
            main { run.activity?.hasWindowFocus() == true && run.lastDrawnScene != null }
        }
        originalRequestedOrientation = main { checkNotNull(run.activity).requestedOrientation }
        evidence.text(
            "environment", "history=$history\nrun=${run.id}\nAPI=${Build.VERSION.SDK_INT}\nbuild=${Build.FINGERPRINT}\n" +
                    "ABIs=${Build.SUPPORTED_ABIS.contentToString()}\ntarget=${context.applicationInfo.targetSdkVersion}\n" +
                    "originalDisplay=$originalDisplay\noriginalPolicy=$originalPolicy\nplanned=$planned\n"
        )
    }

    suspend fun start(parameters: ScreenCaptureParameters? = null) = startWithConsent(parameters, null)

    /** Starts with a fresh app-window grant. The picker must expose a stable, unique entry for [appName]. */
    suspend fun startSingleApp(
        parameters: ScreenCaptureParameters? = null,
        appName: String = pickerAppName,
    ) {
        assumeTrue("App-window consent requires API 34+", Build.VERSION.SDK_INT >= 34)
        check(session == null)
        bringSceneToFront()
        singleApp = true
        coveringSceneReference = coverScene("covering-task-reference")
        startWithConsent(parameters, appName)
    }

    /** Brings the selected scene task to the foreground without changing the capture request. */
    suspend fun bringSceneToFront() {
        main { context.startActivity(runIntent(ProjectionSceneActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        await("scene task in foreground") {
            main { run.sceneActivity?.hasWindowFocus() == true && run.lastDrawnTaskScene != null }
        }
    }

    /** Covers the scene with the distinct host task. The returned scene uses display coordinates. */
    suspend fun coverScene(evidenceName: String = "covering-task"): ProjectionScene {
        main {
            val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            context.startActivity(runIntent(ProjectionTestActivity::class.java).addFlags(flags))
        }
        await("covering host in foreground") {
            main { run.activity?.hasWindowFocus() == true && run.lastDrawnScene != null }
        }
        return qualifySourceScreenshot(evidenceName, checkNotNull(run.lastDrawnScene), taskScene = false)
    }

    /** Measures the scene task through its Activity window metrics, independently of Engine output. */
    fun sceneTaskBounds(): PixelRect = main {
        check(Build.VERSION.SDK_INT >= 34)
        val bounds = checkNotNull(run.sceneActivity).getSystemService(WindowManager::class.java).currentWindowMetrics.bounds
        PixelRect(bounds.left, bounds.top, bounds.right, bounds.bottom)
    }

    private fun runIntent(activity: Class<*>): Intent =
        Intent(context, activity).putExtra(ProjectionTestRuns.RUN_ID, run.id)

    private suspend fun startWithConsent(parameters: ScreenCaptureParameters?, appName: String?) {
        check(session == null)
        main { checkNotNull(run.activity).requestConsent() }
        approveConsent(appName)
        await("real foreground service promotion") { run.service != null && isProjectionServiceForeground() }
        val service = checkNotNull(run.service)
        val (resultCode, consentData) = run.takeConsent()
        val manager = checkNotNull(service.getSystemService(MediaProjectionManager::class.java))
        val projection = checkNotNull(manager.getMediaProjection(resultCode, consentData))
        val created = try {
            ScreenCaptureEngine.createSession(service.applicationContext, projection, encoder)
        } catch (failure: Throwable) {
            try {
                projection.stop()
            } catch (cleanup: Throwable) {
                if (cleanup !== failure) failure.addSuppressed(cleanup)
            }
            throw failure
        }
        session = created
        run.session = created
        observerScope.launch { created.state.collect { run.signal() } }
        if (appName != null) bringSceneToFront()
        bounded("public start") {
            if (parameters == null) created.start() else created.start(parameters)
        }
    }

    suspend fun checkpoint(name: String, parameters: ScreenCaptureParameters = EXPECTED_DEFAULT_PARAMETERS) =
        verifyCheckpoint(name, parameters)

    suspend fun updateAndCheckpoint(name: String, parameters: ScreenCaptureParameters) =
        verifyCheckpoint(name, parameters) { captureSession.updateParameters(parameters) }

    private suspend fun verifyCheckpoint(
        name: String,
        parameters: ScreenCaptureParameters,
        update: () -> Unit = {},
    ): Unit = stage(name) {
        checkHostAndSessionHealth()
        update()
        val scene = qualifySourceScreenshot(name, drawScene())
        if (!singleApp) {
            if (captureInitialDisplay == null) captureInitialDisplay = scene.display
            check(expectedDisplay?.let { it == scene.display } != false) {
                "Unexpected source geometry: expected=$expectedDisplay actual=${scene.display}"
            }
            expectedDisplay = scene.display
        }
        val expected = ProjectionExpectation(if (singleApp) captureTaskScene(scene) else scene, parameters)
        lastExpected = expected
        evidence.text("$name-input", "expected=$expected\nscene=$scene\n")
        var inspectedSequence: Long? = null
        var verdict: ProjectionImageVerdict? = null
        var sequence = lastCheckpointSequence
        try {
            await("$name applied state") {
                (captureSession.state.value as? ScreenCaptureState.Active)?.let { expected.matches(it.outputInfo) } == true
            }
            val waitForFrame = "$name fresh RGBA frame matching the current scene"
            bounded(waitForFrame) {
                val startedAt = System.nanoTime()
                while (true) {
                    checkSamplingDeadline(startedAt, waitForFrame)
                    checkHostAndSessionHealth()
                    val inspected = encoder.inspectFrameAfter(sequence) { frame ->
                        sequence = frame.sequence
                        if (expected.matches(frame)) {
                            checkSamplingTime(startedAt, waitForFrame)
                            val result = ProjectionImageOracle.inspectRgba(frame, expected)
                            inspectedSequence = sequence
                            verdict = result
                            result.passed
                        } else {
                            false
                        }
                    }
                    if (inspected == null) {
                        run.changes.receive()
                    } else if (inspected && currentScene()?.let { sameScene(it, scene) } == true) {
                        checkSamplingDeadline(startedAt, waitForFrame)
                        break
                    }
                    yield()
                }
            }
        } catch (failure: Throwable) {
            val failedVerdict = verdict
            try {
                val artifactSequence = encoder.inspectFrameAfter(0) { frame ->
                    evidence.failedFrame(name, frame)
                    frame.sequence
                }
                evidence.text(
                    "$name-image-failure",
                    "expected=$expected\ninspectedSequence=$inspectedSequence\nartifactSequence=$artifactSequence\n" +
                            "verdict=$failedVerdict\nencoder=\n${encoderLog()}"
                )
            } catch (diagnosticFailure: Throwable) {
                if (diagnosticFailure !== failure) failure.addSuppressed(diagnosticFailure)
            }
            if (shutdown != Shutdown.Requested || failure !is AssertionError || failedVerdict?.passed != false) throw failure
            imageFailures += AssertionError("$name RGBA did not match the qualified scene: ${failedVerdict.errors}", failure)
        }
        val current = captureSession.state.value
        check(current is ScreenCaptureState.Active && expected.matches(current.outputInfo)) {
            "$name lost its applied configuration: $current"
        }
        lastCheckpointSequence = sequence
        val passed = verdict?.passed == true
        stageResults[name] = if (passed) "exercised-image-pass" else "exercised-image-fail"
        evidence.text("$name-verdict", "passed=$passed\nexpected=$expected\nverdict=$verdict\nstate=$current\n")
    }

    suspend fun invalidCropAndRecover(name: String, invalid: ScreenCaptureParameters, valid: ScreenCaptureParameters) {
        stage(name) {
            checkHostAndSessionHealth()
            val before = checkNotNull(lastOutputInfo)
            captureSession.updateParameters(invalid)
            val suspended = awaitSessionState("$name InvalidRequest suspension") {
                it is ScreenCaptureState.Suspended && it.requestedParameters == invalid
            } as ScreenCaptureState.Suspended
            check(suspended.problem == ScreenCaptureProblem.InvalidRequest && suspended.lastOutputInfo == before) {
                "Expected InvalidRequest with retained output $before, got $suspended"
            }
            evidence.text("$name-suspended", "request=$invalid\nstate=$suspended\n")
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

    suspend fun sourceAspectResize() {
        val owner = ProjectionDisplaySizeControl(context, instrumentation.uiAutomation)
        lateinit var shrunk: DisplaySize
        stage("source-resize-eligibility") {
            val original = try {
                owner.checkShellPermission()
                owner.original
            } catch (unavailable: Exception) {
                if (unavailable is CancellationException) throw unavailable
                sourceResizeNotExecuted(owner, "Cannot qualify the default-display override: $unavailable")
            }
            shrunk = original.size.aspectChangingShrink()
                ?: sourceResizeNotExecuted(owner, "No even, aspect-changing shrink within the display-size limits for ${original.size}")
            val baseline = display
            val originalSize = original.size.effective.atRotation(baseline.rotation)
            val expected = ProjectionDisplay(originalSize.width, originalSize.height, original.density.effective, baseline.rotation)
            if (baseline != expected || original.rotationPolicy != originalPolicy) {
                sourceResizeNotExecuted(owner, "Measured display or rotation policy disagrees with the saved environment: $original, $baseline")
            }
            val scene = device.wait(Condition {
                if (!rotationControl.deviceDisplayMatches(expected.width, expected.height, expected.rotation)) {
                    return@Condition null
                }
                matchingSourceLayout(expected, afterGeneration = -1)
            }, CHECKPOINT_MS) ?: sourceResizeNotExecuted(owner, "No full-window scene matching the saved default display $expected")
            val shrunkSize = shrunk.atRotation(expected.rotation)
            val shrunkDisplay = expected.copy(width = shrunkSize.width, height = shrunkSize.height)
            val coverageFailure = ProjectionImageOracle.predictedResizeCoverageFailure(scene, shrunkDisplay, EXPECTED_DEFAULT_PARAMETERS)
            if (coverageFailure != null) {
                sourceResizeNotExecuted(owner, "$coverageFailure for $shrunkDisplay using measured insets ${scene.insets}")
            }
            sourceResizeControl = owner
            expectedDisplay = expected
            evidence.text(
                "source-resize-original", "saved=$original shrunk=$shrunk\n" +
                        "${displayAndHostDiagnostics()}\n${owner.receipts.joinToString("\n")}\n",
            )
            stageResults["source-resize-eligibility"] = "qualified-default-display-and-saved-environment"
        }
        start()
        checkpoint("initial")
        val original = owner.original
        val shrunkState = original.size.copy(overrideSize = shrunk)
        changeSourceSizeAndCheckpoint("shrunk", owner, original.size, shrunkState) { owner.setDisplaySizeOverride(shrunk) }
        changeSourceSizeAndCheckpoint("restored", owner, shrunkState, original.size) { owner.restoreExact() }
    }

    private fun sourceResizeNotExecuted(owner: ProjectionDisplaySizeControl, reason: String): Nothing {
        val scene = run.lastDrawnScene
        evidence.text(
            "source-resize-not-executed", "reason=$reason\nsceneDisplay=${scene?.display} sceneView=${scene?.view}\n" +
                    "originalPolicy=$originalPolicy\n${owner.receipts.joinToString("\n")}\n",
        )
        throw AssumptionViolatedException("Source resize not executed: $reason")
    }

    private suspend fun changeSourceSizeAndCheckpoint(
        name: String,
        owner: ProjectionDisplaySizeControl,
        previousSize: DisplaySizeState,
        expectedSize: DisplaySizeState,
        changeSize: () -> Unit,
    ) {
        stage("$name-platform") {
            checkHostAndSessionHealth()
            val oldGeneration = run.drawGeneration.get()
            val baseline = checkNotNull(captureInitialDisplay)
            val target = expectedSize.effective.atRotation(baseline.rotation)
            val expected = baseline.copy(width = target.width, height = target.height)
            evidence.text(
                "$name-size-before", "targetLogical=$target expectedWm=$expectedSize\n" +
                        "current=${owner.readEnvironment()}\n${displayAndHostDiagnostics()}\n"
            )
            var primary: Throwable? = null
            try {
                check(owner.readEnvironment() == owner.original.copy(size = previousSize)) {
                    "Default-display environment changed outside the expected size history"
                }
                changeSize()
                check(owner.readEnvironment() == owner.original.copy(size = expectedSize)) {
                    "wm did not establish the exact logical override while preserving physical/density/policy/night state"
                }
                awaitDeviceCondition("$name actual source display/window/layout") {
                    checkHostAndSessionHealth()
                    rotationControl.deviceDisplayMatches(expected.width, expected.height, expected.rotation) &&
                            rotationControl.readRotationPolicy() == originalPolicy &&
                            matchingSourceLayout(expected, oldGeneration) != null
                }
                expectedDisplay = expected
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
        // Corroborate the platform resize with an independent applied-geometry and RGBA checkpoint.
        checkpoint(name)
    }

    private fun matchingSourceLayout(expected: ProjectionDisplay, afterGeneration: Long): ProjectionScene? = main {
        val activity = run.activity ?: return@main null
        val scene = run.lastDrawnScene ?: return@main null
        val bounds = if (Build.VERSION.SDK_INT >= 30) {
            val window = activity.getSystemService(WindowManager::class.java).currentWindowMetrics.bounds
            PixelRect(window.left, window.top, window.right, window.bottom)
        } else {
            val decor = activity.window.decorView
            val origin = IntArray(2)
            decor.getLocationOnScreen(origin)
            PixelRect(origin[0], origin[1], origin[0] + decor.width, origin[1] + decor.height)
        }
        val fullDisplay = PixelRect(0, 0, expected.width, expected.height)
        scene.takeIf {
            it.generation > afterGeneration && it.activityIdentity == System.identityHashCode(activity) &&
                    it.display == expected && it.view == fullDisplay && bounds == fullDisplay &&
                    activity.sceneView.width == expected.width && activity.sceneView.height == expected.height
        }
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
        check(epoch in 1..7) { "Keep checkpoint marker colors distinct within one history" }
        main {
            run.requestedSceneEpoch = epoch
            checkNotNull(currentSceneView()).invalidate()
        }
        await("scene $epoch measured draw") { currentScene()?.let { it.generation > before } == true }
        return main { checkNotNull(readDrawnScene()) }
    }

    private fun currentSceneView(taskScene: Boolean = singleApp): ProjectionSceneView? =
        if (taskScene) run.sceneActivity?.sceneView else run.activity?.sceneView

    private fun readDrawnScene(taskScene: Boolean = singleApp): ProjectionScene? =
        if (taskScene) run.lastDrawnTaskScene else run.lastDrawnScene

    private fun currentScene(taskScene: Boolean = singleApp): ProjectionScene? = main {
        val view = currentSceneView(taskScene) ?: return@main null
        val scene = readDrawnScene(taskScene)
        if (scene == null || scene.epoch != epoch || scene.activityIdentity != System.identityHashCode(view.context) ||
            !view.hasWindowFocus() || scene.display != readProjectionDisplay(view.context) || !view.matchesCurrentLayout(scene)) {
            view.invalidate()
            return@main null
        }
        scene
    }

    private fun sameScene(left: ProjectionScene, right: ProjectionScene): Boolean =
        left.epoch == right.epoch && left.activityIdentity == right.activityIdentity && left.display == right.display &&
                left.view == right.view && left.patches == right.patches

    private fun captureTaskScene(scene: ProjectionScene): ProjectionScene {
        val bounds = sceneTaskBounds()
        fun taskCoordinates(rect: PixelRect): PixelRect =
            PixelRect(rect.left - bounds.left, rect.top - bounds.top, rect.right - bounds.left, rect.bottom - bounds.top)
        check(bounds.width > 0 && bounds.height > 0 && scene.view.left >= bounds.left && scene.view.right <= bounds.right &&
                scene.view.top >= bounds.top && scene.view.bottom <= bounds.bottom) {
            "Unqualified scene view ${scene.view} in task $bounds"
        }
        return scene.copy(
            display = scene.display.copy(width = bounds.width, height = bounds.height),
            view = taskCoordinates(scene.view),
            patches = scene.patches.map { it.copy(rect = taskCoordinates(it.rect)) },
        )
    }

    private suspend fun qualifySourceScreenshot(
        name: String,
        initial: ProjectionScene,
        taskScene: Boolean = singleApp,
    ): ProjectionScene {
        var latest: Bitmap? = null
        var verdict: ProjectionImageVerdict? = null
        try {
            val waitForScreenshot = "$name native screenshot qualification"
            val qualified = bounded(waitForScreenshot) {
                val startedAt = System.nanoTime()
                var scene = initial
                while (true) {
                    checkSamplingDeadline(startedAt, waitForScreenshot)
                    checkHostAndSessionHealth()
                    val measured = currentScene(taskScene)
                    if (measured == null) {
                        run.changes.receive()
                    } else {
                        scene = measured
                        checkSamplingDeadline(startedAt, waitForScreenshot)
                        latest?.recycle()
                        latest = null
                        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot()) { "Native input screenshot unavailable" }
                        latest = bitmap
                        checkSamplingDeadline(startedAt, waitForScreenshot)
                        val result = ProjectionImageOracle.qualifySourceScreenshot(bitmap, scene)
                        verdict = result
                        if (result.passed && currentScene(taskScene)?.let { sameScene(it, scene) } == true) {
                            checkSamplingDeadline(startedAt, waitForScreenshot)
                            break
                        }
                        // onDraw reports before presentation. Wait for another display interval before sampling again.
                        val nextFrame = CompletableDeferred<Unit>()
                        main { currentSceneView(taskScene)?.postOnAnimation { nextFrame.complete(Unit) } }
                        select {
                            nextFrame.onAwait { }
                            run.changes.onReceive { }
                        }
                    }
                    yield()
                }
                scene
            }
            evidence.text("$name-native-oracle", "scene=$qualified\nverdict=$verdict\n")
            return qualified
        } catch (failure: Throwable) {
            try {
                latest?.let { evidence.bitmap("$name-native", it) }
                evidence.text("$name-native-failure", "verdict=$verdict\n")
            } catch (diagnosticFailure: Throwable) {
                if (diagnosticFailure !== failure) failure.addSuppressed(diagnosticFailure)
            }
            throw failure
        } finally {
            latest?.recycle()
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
                            "failure=${primary?.stackTraceToString()}\n"
                )
            } catch (evidenceFailure: Throwable) {
                if (primary != null) primary.addSuppressed(evidenceFailure) else throw evidenceFailure
            }
        }
    }

    private suspend fun approveConsent(appName: String?) {
        val confirm = By.res("android:id/button1").pkg(SYSTEM_UI)
        if (device.wait(Until.findObject(confirm), CONSENT_MS) == null) {
            consentUnavailable(appName, "Real projection consent dialog unavailable")
        }
        val legacy = device.findObject(By.res(SYSTEM_UI, "screen_share_mode_spinner"))
        val modern = device.findObject(By.res(SYSTEM_UI, "screen_share_mode_options"))
        val spinner = legacy ?: modern
        if (spinner != null) {
            val resources = context.packageManager.getResourcesForApplication(SYSTEM_UI)
            val suffix = if (appName == null) "entire_screen" else "single_app"
            val resourceName = if (legacy != null) "screen_share_permission_dialog_option_$suffix"
            else "media_projection_entry_app_permission_dialog_option_text_$suffix"
            val stringId = resources.getIdentifier(resourceName, "string", SYSTEM_UI)
            if (stringId == 0) consentUnavailable(appName, "SystemUI consent option is unqualified: $resourceName")
            val option = By.text(resources.getString(stringId)).pkg(SYSTEM_UI)
            val spinnerId = if (legacy != null) "screen_share_mode_spinner" else "screen_share_mode_options"
            val selected = By.res(SYSTEM_UI, spinnerId).hasDescendant(option)
            if (!device.hasObject(selected)) {
                spinner.click()
                val optionNode = device.wait(Until.findObject(option), CONSENT_MS)
                    ?: consentUnavailable(appName, "SystemUI did not expose consent option $resourceName")
                optionNode.click()
                if (!device.wait(Until.hasObject(selected), CONSENT_MS)) {
                    consentUnavailable(appName, "SystemUI did not confirm selection: $resourceName")
                }
            }
        } else if (Build.VERSION.SDK_INT >= 34 || appName != null) {
            consentUnavailable(appName, "Modern consent has no qualified share-mode selector")
        }
        (device.findObject(confirm) ?: consentUnavailable(appName, "SystemUI consent button disappeared")).click()
        if (appName != null) {
            selectAppWindow(appName)
        }
    }

    private suspend fun selectAppWindow(appName: String) {
        val recycler = By.res(SYSTEM_UI, "media_projection_recent_tasks_recycler")
        if (device.wait(Until.findObject(recycler), CONSENT_MS) == null) {
            consentUnavailable(appName, "SystemUI did not expose the recent-task picker")
        }
        // The scene task uses the application label. The consent host is excluded from Recents.
        val app = By.desc(appName).pkg(SYSTEM_UI).hasAncestor(recycler)
        val clicked = try {
            clickPickerCard(appName, recycler, app)
        } catch (stale: StaleObjectException) {
            consentUnavailable(appName, "Recent-task picker changed while selecting $appName: $stale")
        }
        if (!clicked) consentUnavailable(appName, "No qualified picker card for $appName")
        if (device.wait(Until.gone(recycler), CONSENT_MS) != true) {
            consentUnavailable(appName, "Picker did not close after selecting $appName")
        }
        val consentGranted = withTimeoutOrNull(CONSENT_MS) {
            while (run.receipts.none { it.endsWith(" consent-result=${Activity.RESULT_OK}") }) {
                if (run.hostFailure.get() != null) return@withTimeoutOrNull false
                run.changes.receive()
            }
            true
        }
        if (consentGranted != true) {
            consentUnavailable(appName, "No positive consent result for $appName: ${run.hostFailure.get()}")
        }
    }

    private fun clickPickerCard(appName: String, recycler: BySelector, app: BySelector): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CONSENT_MS)
        // The picker can bind a visible card before its content description is ready.
        device.wait(Until.hasObject(app), PICKER_LABEL_WAIT_MS)
        for (direction in listOf(Direction.RIGHT, Direction.LEFT)) {
            var canScroll = true
            for (page in 0..MAX_PICKER_SCROLLS) {
                if (System.nanoTime() - deadline >= 0) return false
                val cards = device.findObjects(app)
                if (cards.size > 1) consentUnavailable(appName, "Picker card for $appName is ambiguous")
                val card = cards.singleOrNull()
                if (card != null) {
                    card.click()
                    return true
                }
                if (!canScroll || page == MAX_PICKER_SCROLLS) break
                val list = device.findObject(recycler) ?: return false
                // Check the next viewport even when the scroll reaches the edge.
                canScroll = list.scroll(direction, 0.75f)
            }
        }
        return false
    }

    private fun consentUnavailable(appName: String?, description: String): Nothing {
        evidence.ui("consent-unqualified")
        if (device.currentPackageName == SYSTEM_UI) device.pressBack()
        if (appName != null) assumeTrue(description, false)
        error(description)
    }

    private suspend fun await(description: String, predicate: () -> Boolean) {
        bounded(description) {
            while (!predicate()) {
                checkHostAndSessionHealth()
                run.changes.receive()
            }
            checkHostAndSessionHealth()
        }
    }

    private suspend fun checkSamplingDeadline(startedAt: Long, description: String) {
        currentCoroutineContext().ensureActive()
        checkSamplingTime(startedAt, description)
    }

    private fun checkSamplingTime(startedAt: Long, description: String) {
        if (System.nanoTime() - startedAt >= TimeUnit.MILLISECONDS.toNanos(CHECKPOINT_MS)) {
            throw waitTimeout(description)
        }
    }

    private fun waitTimeout(description: String, cause: Throwable? = null): AssertionError =
        AssertionError("Timed out: $description; state=${session?.state?.value}; run=${run.id}", cause)

    private suspend fun <T> bounded(description: String, action: suspend () -> T): T = try {
        withTimeout(CHECKPOINT_MS) { action() }
    } catch (failure: TimeoutCancellationException) {
        throw waitTimeout(description, failure)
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

    private fun <T> main(action: () -> T): T {
        if (Looper.myLooper() == mainHandler.looper) return action()
        val result = AtomicReference<Result<T>>()
        val done = CountDownLatch(1)
        val task = Runnable {
            result.set(runCatching(action))
            done.countDown()
        }
        check(mainHandler.post(task)) { "Test main looper rejected work" }
        if (!done.await(CHECKPOINT_MS, TimeUnit.MILLISECONDS)) {
            mainHandler.removeCallbacks(task)
            throw AssertionError("Timed out waiting for the test main looper; run=${run.id}")
        }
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
        try {
            val applied = lastOutputInfo
            session?.let { current ->
                if (shutdown == Shutdown.Requested) {
                    attempt("host stop and terminal output") {
                        current.stop()
                        val state = current.state.value
                        check(state is ScreenCaptureState.Stopped && state.reason == ScreenCaptureStopReason.Requested &&
                                state.lastOutputInfo == applied) { "Expected requested stop with $applied; got $state" }
                    }
                    attempt("exact encoder shutdown") { verifyEncoderClose() }
                } else if (shutdown == Shutdown.External) {
                    // Also release the grant if the external trigger could not be qualified.
                    attempt("external history session cleanup") { current.stop() }
                }
            }
        } finally {
            sourceResizeControl?.takeIf { it.sizeChangeAttempted }?.let { owner ->
                // Restore even on cancellation, after stop has had a chance to settle the last applied output.
                withContext(NonCancellable) {
                    attempt("restore exact original display-size override") { owner.restoreExact() }
                    attempt("verify original logical controller/window/source geometry") {
                        val baseline = checkNotNull(captureInitialDisplay)
                        awaitDeviceCondition("original logical source geometry after size restoration") {
                            rotationControl.deviceDisplayMatches(baseline.width, baseline.height, baseline.rotation) &&
                                    matchingSourceLayout(baseline, afterGeneration = -1) != null
                        }
                    }
                    var restoredEnvironment: DisplaySizeEnvironment? = null
                    attempt("verify original physical/override/density/rotation/night state") {
                        val current = owner.readEnvironment()
                        restoredEnvironment = current
                        check(current == owner.original) { "Expected original display environment ${owner.original}, got $current" }
                    }
                    attempt("save display-size restoration receipt") {
                        evidence.text(
                            "source-resize-restoration", "saved=${owner.original}\ncurrent=$restoredEnvironment\n" +
                                    "${displayAndHostDiagnostics()}\nrestorationFailures=${failures.map { it.message }}\n" +
                                    "${owner.receipts.joinToString("\n")}\n",
                        )
                    }
                }
            }
        }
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
        attempt("foreground service shutdown") {
            main {
                context.stopService(runIntent(ProjectionTestService::class.java))
            }
            while (run.service != null) run.changes.receive()
        }
        attempt("scene task closure") {
            main { run.sceneActivity?.finishAndRemoveTask() }
            while (run.sceneActivity != null) run.changes.receive()
        }
        attempt("Activity closure") { scenario?.close() }
        attempt("saved device policy verification") { check(rotationControl.readRotationPolicy() == originalPolicy) }
        attempt("test notification channel removal") {
            if (Build.VERSION.SDK_INT >= 26 && run.service == null) {
                context.getSystemService(NotificationManager::class.java).deleteNotificationChannel(ProjectionTestService.CHANNEL)
            }
        }
        attempt("state observer shutdown") { observerJob.cancelAndJoin() }
        if (registryInstalled && run.service == null && run.activity == null && run.sceneActivity == null) {
            ProjectionTestRuns.remove(run)
        }
        if (encoderCloseChecked) {
            attempt("encoder shutdown after host cleanup") { encoder.verifyClosed() }
        }
        return failures
    }

    private fun reportOutcome(failure: Throwable?) {
        evidence.text(
            "history-outcome", "history=$history\nrun=${run.id}\nplanned=$planned\nreached=$reached\n" +
                    "unreached=${planned.filterNot { it in reached }}\nstageResults=$stageResults\n" +
                    "failure=${failure?.stackTraceToString()}\nstate=${session?.state?.value}\n" +
                    "${run.receipts.joinToString("\n")}\n${encoderLog()}\n"
        )
    }

    companion object {
        private const val SYSTEM_UI = "com.android.systemui"
        private const val CHECKPOINT_MS = 15_000L
        private const val CONSENT_MS = 10_000L
        private const val PICKER_LABEL_WAIT_MS = 2_000L
        private const val MAX_PICKER_SCROLLS = 6

        val EXPECTED_DEFAULT_PARAMETERS: ScreenCaptureParameters = ScreenCaptureParameters(
            sourceRegion = SourceRegion.Full,
            crop = CropInsetsPx(0, 0, 0, 0),
            outputSize = OutputSize.ScaleFactor(0.5),
            rotation = Rotation.Degrees0,
            mirror = Mirror.None,
            colorMode = ColorMode.Color,
            frameRate = FrameRate.Auto,
        )

        /** Select [Shutdown.External] when the history verifies a system-initiated stop before cleanup. */
        fun history(
            name: String,
            planned: List<String>,
            shutdown: Shutdown = Shutdown.Requested,
            edgeToEdgeScene: Boolean = false,
            action: suspend ProjectionCaptureFixture.() -> Unit,
        ) {
            runBlocking {
                val fixture = ProjectionCaptureFixture(name, planned, shutdown, edgeToEdgeScene)
                var primary: Throwable? = null
                fun recordFailure(failure: Throwable) {
                    val previous = primary
                    if (previous is AssumptionViolatedException && failure !is AssumptionViolatedException) {
                        failure.addSuppressed(previous)
                        primary = failure
                    } else if (previous == null) {
                        primary = failure
                    } else if (previous !== failure) {
                        previous.addSuppressed(failure)
                    }
                }
                val startReceiptFailure = try {
                    fixture.evidence.heap("heap-start", name)
                    null
                } catch (failure: Exception) {
                    failure
                }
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
                    recordFailure(failure)
                }
                fixture.imageFailures.forEach(::recordFailure)
                val cleanupFailures = try {
                    fixture.cleanup()
                } catch (failure: Throwable) {
                    listOf(failure)
                }
                cleanupFailures.forEach(::recordFailure)
                startReceiptFailure?.let(::recordFailure)
                try {
                    fixture.reportOutcome(primary)
                } catch (failure: Throwable) {
                    recordFailure(failure)
                } finally {
                    fixture.session = null
                    fixture.run.session = null
                    fixture.scenario = null
                    fixture.encoder.finishPixelRecording()
                }
                try {
                    fixture.evidence.heap("heap-end", name)
                } catch (failure: Exception) {
                    recordFailure(failure)
                }
                primary?.let { throw it }
            }
        }
    }
}

internal fun ProjectionCaptureFixture.explicitHalfSizeStretchParameters(): ScreenCaptureParameters = ScreenCaptureParameters(
    outputSize = OutputSize.TargetSize((display.width + 1) / 2, (display.height + 1) / 2, OutputSize.ContentMode.Stretch),
)
