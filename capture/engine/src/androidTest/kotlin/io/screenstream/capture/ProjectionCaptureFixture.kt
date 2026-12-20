package io.screenstream.capture

import android.app.ActivityManager
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Intent
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import io.screenstream.capture.sink.RecordedProjectionFrame
import io.screenstream.capture.sink.RecordingProjectionSink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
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
    private val sink = RecordingProjectionSink(run::signal)
    private val observerJob = SupervisorJob()
    private val observerScope = CoroutineScope(observerJob + Dispatchers.Default)
    val evidence = ProjectionEvidence(context, device, run.id)
    private val reached = ArrayList<String>()
    private val stageResults = linkedMapOf<String, String>()
    private val imageFailures = ArrayList<Throwable>()
    private var scenario: ActivityScenario<ProjectionConsentActivity>? = null
    private var originalRequestedOrientation: Int? = null
    private val originalDisplay = readProjectionDisplay(context)
    private val rotationControl = ProjectionRotationControl(context, instrumentation.uiAutomation, device)
    private val originalPolicy: RotationPolicy get() = rotationControl.originalPolicy
    private var sourceResizeControl: ProjectionDisplaySizeControl? = null
    private var captureInitialDisplay: ProjectionDisplay? = null
    private var expectedDisplay: ProjectionDisplay? = null
    private var appWindowCapture = false
    lateinit var coveringSceneReference: ProjectionScene
        private set
    private var epoch = 0
    private var lastCheckpointSequence = 0L
    private var registryInstalled = false
    private var lastExpectation: ProjectionExpectation? = null
    private val session: ScreenCaptureSession? get() = run.session
    private var sinkCloseChecked = false
    private var externalStop: ScreenCaptureState.Stopped? = null
    private var quickSettingsAttempted = false

    val display: ProjectionDisplay get() = checkNotNull(run.lastDrawnScene).display

    /** Provides public session state and stop results for the external-stop and visibility histories. */
    val captureSession: ScreenCaptureSession get() = checkNotNull(session)

    fun latestFrameSequence(afterSequence: Long = 0): Long? = sink.inspectFrameAfter(afterSequence) { it.sequence }

    /** Reads the last applied output from the public state, including terminal states. */
    private val lastOutputInfo: CaptureOutputInfo?
        get() = when (val state = session?.state?.value) {
            is ScreenCaptureState.Active -> state.outputInfo
            is ScreenCaptureState.Reconfiguring -> state.lastOutputInfo
            is ScreenCaptureState.Suspended -> state.lastOutputInfo
            is ScreenCaptureState.Terminal -> state.lastOutputInfo
            else -> null
        }

    fun openCastQuickSettings(): Boolean {
        check(Build.VERSION.SDK_INT in 29..33)
        check(main { run.activity?.hasWindowFocus() == true }) { "Cast history lost host focus before opening Quick Settings" }
        quickSettingsAttempted = true
        return device.openQuickSettings()
    }

    /** A system stop must settle without any assistance from the owner. */
    suspend fun verifySystemStop(observed: ScreenCaptureState.Terminal, applied: CaptureOutputInfo) {
        checkHostHealth()
        check(
            observed is ScreenCaptureState.Stopped && observed.reason == ScreenCaptureStopReason.ProjectionStopped &&
                    observed.requestedParameters == applied.parameters && observed.lastOutputInfo == applied
        ) { "Expected ProjectionStopped with $applied, got $observed" }
        val result = bounded("passive shutdown after the system action") { captureSession.awaitStopped() }
        check(result == observed && result == captureSession.state.value) { "Passive shutdown returned $result after $observed" }
        externalStop = observed
        verifySinkClose()
        checkHostHealth()
        evidence.text("system-stop", "state=$observed\npassiveShutdown=$result\n${sink.describeEvents()}\n")
    }

    /** Waits for physical sink close separately from the logical stop result. */
    private suspend fun verifySinkClose() {
        bounded("sink close") { sink.awaitClose() }
        sinkCloseChecked = true
        sink.verifyClosed()
    }

    fun saveStopEvidence(name: String, receipt: String) {
        val hierarchyError = try {
            evidence.ui("$name-ui")
            ""
        } catch (failure: Exception) {
            "\nUI hierarchy export failed: $failure\n"
        }
        evidence.text(name, receipt + hierarchyError)
    }

    fun lastCheckpointExpectation(): ProjectionExpectation = checkNotNull(lastExpectation)

    /** Inspects every active recording during cover, including frames that a later submission replaces. */
    suspend fun <T> inspectFramesDuringCover(
        inspect: (RecordedProjectionFrame) -> Unit,
        action: suspend () -> T,
    ): T {
        sink.observeFrames(inspect)
        try {
            return action()
        } finally {
            sink.observeFrames(null)
        }
    }

    /** Waits for public state without filtering terminal results. */
    suspend fun awaitSessionState(
        description: String,
        predicate: (ScreenCaptureState) -> Boolean,
    ): ScreenCaptureState = bounded(description) { captureSession.state.first(predicate) }

    private suspend fun open() {
        check(context.applicationInfo.targetSdkVersion == 37) {
            "Test APK must target SDK 37: ${context.applicationInfo.targetSdkVersion}"
        }
        check(device.isScreenOn && !context.getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
            "Projection fixture requires an already awake, unlocked device"
        }
        ProjectionTestRuns.add(run)
        registryInstalled = true
        scenario = ActivityScenario.launch(runIntent(ProjectionConsentActivity::class.java))
        await("initial measured Activity scene") {
            main { run.activity?.hasWindowFocus() == true && run.lastDrawnScene != null }
        }
        originalRequestedOrientation = main { checkNotNull(run.activity).requestedOrientation }
        evidence.text(
            "environment", "history=$history\nrun=${run.id}\nAPI=${Build.VERSION.SDK_INT}\nbuild=${Build.FINGERPRINT}\n" +
                    "ABIs=${Build.SUPPORTED_ABIS.contentToString()}\ntarget=${context.applicationInfo.targetSdkVersion}\n" +
                    "expectedContentSizeSource=${if (Build.VERSION.SDK_INT >= 34) "captured-content" else "display-metrics"}\n" +
                    "precision=unobserved targetIdentity=unobserved\n" +
                    "originalDisplay=$originalDisplay\noriginalPolicy=$originalPolicy\nplanned=$planned\n"
        )
    }

    suspend fun start(parameters: ScreenCaptureParameters? = null) = startWithConsent(parameters, null)

    suspend fun requireSizingCoverage(parameters: ScreenCaptureParameters) {
        check(session == null)
        val scene = bounded<ProjectionScene>("measured scene for sizing qualification") {
            var measured = currentScene()
            while (measured == null) {
                checkHostHealth()
                run.changes.receive()
                measured = currentScene()
            }
            measured
        }
        val expected = ProjectionExpectation(scene, parameters)
        val reason = ProjectionImageOracle.predictedOutputCoverageFailure(expected) ?: return
        evidence.text("sizing-not-executed", "reason=$reason\nexpected=$expected\nscene=$scene\n")
        throw AssumptionViolatedException("Sizing history not executed: $reason for $expected")
    }

    /** The scene task appears under the application label. The consent host is excluded from Recents. */
    suspend fun startAppWindowCapture() {
        check(Build.VERSION.SDK_INT >= 34)
        val appName = context.packageManager.getApplicationLabel(context.applicationInfo).toString()
        check(session == null)
        bringSceneToFront()
        appWindowCapture = true
        coveringSceneReference = coverScene("covering-task-reference")
        startWithConsent(null, appName)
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
            context.startActivity(runIntent(ProjectionConsentActivity::class.java).addFlags(flags))
        }
        await("covering host in foreground") {
            main { run.activity?.hasWindowFocus() == true && run.lastDrawnScene != null }
        }
        return qualifySourceScreenshot(evidenceName, taskScene = false)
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
        requireIdleProjection()
        main { checkNotNull(run.activity).requestConsent() }
        ProjectionConsentUi(context, device, run, evidence).approve(appName)
        await("real foreground service promotion") {
            check(run.consentGranted != false) { "Real projection consent was not granted" }
            run.service != null && !run.serviceStartPending && isProjectionServiceForeground()
        }
        val service = checkNotNull(run.service)
        val (resultCode, consentData) = run.takeConsent()
        val manager = checkNotNull(service.getSystemService(MediaProjectionManager::class.java))
        val projection = checkNotNull(manager.getMediaProjection(resultCode, consentData))
        val created = try {
            ScreenCaptureSession.create(service.applicationContext, projection, sink)
        } catch (failure: Throwable) {
            try {
                projection.stop()
            } catch (cleanup: Throwable) {
                if (cleanup !== failure) failure.addSuppressed(cleanup)
            }
            throw failure
        }
        run.session = created
        observerScope.launch { created.state.collect { run.signal() } }
        if (appName != null) bringSceneToFront()
        val result = bounded("public start") {
            if (parameters == null) created.start() else created.start(parameters)
        }
        check(result == ScreenCaptureStart.Ready) { "Expected ready capture, got $result with ${created.state.value}" }
        checkCaptureHealth()
        run.recordReceipt("capture-ready requested=${parameters ?: expectedDefaults}")
    }

    /** Starting projection can revoke an existing grant or displace a remote display. Never infer idle from silence. */
    private fun requireIdleProjection() {
        val status = try {
            val projection = device.executeShellCommand("dumpsys -t 5 media_projection").lines().map(String::trim).filter(String::isNotEmpty)
            val routes = device.executeShellCommand("dumpsys -t 5 media_router")
            val displays = context.getSystemService(DisplayManager::class.java).getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
            when {
                projection != listOf("MEDIA PROJECTION MANAGER (dumpsys media_projection)", "Media Projection:", "null") ->
                    "Active or unrecognized media projection"

                !hasIdleRemoteRoutes(routes) -> "Selected or unrecognized remote display route"
                displays.isNotEmpty() -> "External presentation display present"
                else -> return
            }
        } catch (failure: java.io.IOException) {
            "Cannot read projection or remote display state: $failure"
        } catch (failure: SecurityException) {
            "Cannot qualify projection or remote display state: $failure"
        }
        evidence.text("projection-not-executed", status)
        throw AssumptionViolatedException("Projection not executed: $status")
    }

    private fun hasIdleRemoteRoutes(dump: String): Boolean {
        val lines = dump.lines().map(String::trim).filter(String::isNotEmpty)
        if (lines.firstOrNull() != "MEDIA ROUTER SERVICE (dumpsys media_router)" || lines.getOrNull(1) != "Global state") return false
        val current = lines.singleOrNull { it.startsWith("mCurrentUserId=") } ?: return false
        val user = current.substringAfter('=').toIntOrNull() ?: return false
        if (user < 0 || lines[2] != current || lines.getOrNull(3) != "User $user") return false
        if (lines.count { it.startsWith("User ") } != 1) return false

        // Each user's handler can time out independently. Require a complete idle handler before its watcher.
        val handler = lines.indices.singleOrNull { lines[it] == "Handler" } ?: return false
        val watcher = lines.indices.singleOrNull { lines[it] == "Watcher" } ?: return false
        if (handler <= 3 || watcher <= handler || lines.getOrNull(watcher + 1) != "mUserId=$user") return false
        val selected = lines.singleOrNull { it.startsWith("mSelectedRouteRecord=") || it.startsWith("mGloballySelectedRouteRecord=") }
            ?: return false
        val state = lines.subList(handler + 1, watcher)
        if (selected !in state || selected.substringAfter('=') != "null") return false
        if ("mRunning=true" !in state || "mConnectionPhase=-1" !in state || "mConnectionTimeoutReason=0" !in state) return false
        if ("mConnectionTimeoutStartTime=<n/a>" !in state) return false

        // A partial service dump can still contain the entire selection row.
        val failures = Regex("""\b(could not dump|timeout|timed out|error|exception|failed|denied)\b""", RegexOption.IGNORE_CASE)
        if (lines.any { failures.containsMatchIn(it) }) return false
        val clients = lines.filter { it.startsWith("mSelectedRouteId=") }
        return clients.all { it == "mSelectedRouteId=null" || it == "mSelectedRouteId=default_audio_route" }
    }

    suspend fun checkpoint(name: String, parameters: ScreenCaptureParameters = expectedDefaults) =
        verifyCheckpoint(name, parameters)

    suspend fun updateAndCheckpoint(name: String, parameters: ScreenCaptureParameters) =
        verifyCheckpoint(name, parameters) {
            // An already installed read can consume the only new marker before being discarded as obsolete.
            val expected = ProjectionExpectation(lastCheckpointExpectation().scene, parameters)
            offer(parameters)
            await("$name applied live update before redraw") {
                (captureSession.state.value as? ScreenCaptureState.Active)?.let { expected.matches(it.outputInfo) } == true
            }
        }

    private fun offer(parameters: ScreenCaptureParameters) {
        check(captureSession.tryUpdate(parameters)) { "Rejected live update $parameters with ${captureSession.state.value}" }
    }

    private suspend fun verifyCheckpoint(
        name: String,
        parameters: ScreenCaptureParameters,
        update: suspend () -> Unit = {},
    ): Unit = stage(name) {
        checkCaptureHealth()
        update()
        drawScene()
        val scene = qualifySourceScreenshot(name)
        if (!appWindowCapture) {
            if (captureInitialDisplay == null) captureInitialDisplay = scene.display
            check(expectedDisplay?.let { it == scene.display } != false) {
                "Unexpected source geometry: expected=$expectedDisplay actual=${scene.display}"
            }
            expectedDisplay = scene.display
        }
        val expected = ProjectionExpectation(if (appWindowCapture) captureTaskScene(scene) else scene, parameters)
        lastExpectation = expected
        evidence.text("$name-input", "expected=$expected\nscene=$scene\n")
        var inspected: RecordedProjectionFrame? = null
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
                    checkCaptureHealth()
                    // Leave the sink free to record new frames while the oracle samples this exact copy.
                    val sample = sink.inspectFrameAfter(sequence) { frame ->
                        sequence = frame.sequence
                        if (!expected.matches(frame)) return@inspectFrameAfter null
                        // Detach the prior verdict before copying into its storage.
                        val reuse = inspected?.rgba
                        inspected = null
                        verdict = null
                        frame.copyPixels(reuse)
                    }
                    if (sample == null) {
                        run.changes.receive()
                    } else {
                        inspected = sample
                        val result = ProjectionImageOracle.inspectRgba(sample, expected)
                        verdict = result
                        checkSamplingDeadline(startedAt, waitForFrame)
                        if (result.passed && currentScene()?.let { sameScene(it, scene) } == true) {
                            checkSamplingDeadline(startedAt, waitForFrame)
                            break
                        }
                    }
                    yield()
                }
            }
        } catch (failure: Throwable) {
            val failedVerdict = verdict
            try {
                val artifact = inspected ?: sink.inspectFrameAfter(0) { it.copyPixels() }
                if (artifact != null) evidence.failedFrame(name, artifact)
                evidence.text(
                    "$name-image-failure",
                    "expected=$expected\ninspectedSequence=${inspected?.sequence}\nartifactSequence=${artifact?.sequence}\n" +
                            "artifactInspected=${inspected != null}\noracleReturned=${failedVerdict != null}\n" +
                            "readGrantTimeNs=${artifact?.readGrantTimeNs}\n" +
                            "verdict=$failedVerdict\nsink=\n${sink.describeEvents()}"
                )
            } catch (diagnosticFailure: Throwable) {
                if (diagnosticFailure !== failure) failure.addSuppressed(diagnosticFailure)
            }
            if (shutdown != Shutdown.Requested || failure !is CheckpointTimeout || failedVerdict?.passed != false) throw failure
            imageFailures += AssertionError("$name RGBA did not match the qualified scene: ${failedVerdict.errors}", failure)
        }
        val current = captureSession.state.value
        check(current is ScreenCaptureState.Active && expected.matches(current.outputInfo)) {
            "$name lost its applied configuration: $current"
        }
        if (Build.VERSION.SDK_INT < 34) {
            check(current.isCapturedContentVisible == null) {
                "$name reported captured-content visibility before API 34: $current"
            }
        }
        lastCheckpointSequence = sequence
        val passed = verdict?.passed == true
        stageResults[name] = if (passed) "exercised-image-pass" else "exercised-image-fail"
        evidence.text(
            "$name-verdict",
            "passed=$passed\nexpected=$expected\nverdict=$verdict\nstate=$current\n" +
                    "inspectedSequence=${inspected?.sequence}\nreadGrantTimeNs=${inspected?.readGrantTimeNs}\noutputInfo=${inspected?.outputInfo}\n",
        )
    }

    suspend fun invalidCropAndRecover(name: String, invalid: ScreenCaptureParameters, valid: ScreenCaptureParameters) {
        stage(name) {
            checkCaptureHealth()
            val before = checkNotNull(lastOutputInfo)
            offer(invalid)
            val suspended = awaitSessionState("$name InvalidRequest suspension") {
                it is ScreenCaptureState.Terminal || (it is ScreenCaptureState.Suspended && it.requestedParameters == invalid)
            }
            check(
                suspended is ScreenCaptureState.Suspended && suspended.problem == ScreenCaptureProblem.InvalidRequest &&
                        suspended.lastOutputInfo == before
            ) {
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
            checkCaptureHealth()
            check(main { checkNotNull(run.activity).resources.configuration.smallestScreenWidthDp < 600 }) {
                "Real rotation is qualified only for phone windows below 600 dp"
            }
            val initial = checkNotNull(captureInitialDisplay) { "A real initial capture checkpoint must precede rotation" }
            check(initial.rotation in 0..3 && originalPolicy.autoRotate in 0..1 && originalPolicy.userRotation in 0..3)
            val naturalPortrait = if (initial.rotation % 2 == 0) initial.width < initial.height else initial.height < initial.width
            check(naturalPortrait) { "This fixture qualifies natural-portrait phones; initial=$initial" }
            if (!rotationControl.rotationChangeAttempted) {
                check(rotationControl.readRotationPolicy() == originalPolicy) { "Device rotation policy changed before test control" }
                check(originalPolicy.autoRotate != 0 || originalPolicy.userRotation == initial.rotation) {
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
            val targetPolicy = RotationPolicy(0, targetRotation)
            val target = "display=${targetWidth}x$targetHeight rotation=$targetRotation lockedPolicy=$targetPolicy generation>$oldGeneration"
            evidence.text("$name-platform-before", "target=$target\n${displayAndHostDiagnostics()}\n")
            var primary: Throwable? = null
            try {
                // Rotate the default display and wait for the Activity to draw in the measured geometry.
                rotationControl.rotateTo(targetRotation)
                awaitDeviceCondition("$name actual platform rotation/layout") {
                    checkCaptureHealth()
                    val scene = run.lastDrawnScene
                    rotationControl.deviceDisplayMatches(
                        targetWidth,
                        targetHeight,
                        targetRotation
                    ) && rotationControl.readRotationPolicy() == targetPolicy &&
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

    suspend fun shrinkAndRestoreDisplay() {
        val owner = ProjectionDisplaySizeControl(context, instrumentation.uiAutomation)
        lateinit var shrunk: DisplaySize
        stage("source-resize-eligibility") {
            val original = try {
                owner.checkShellPermission()
                owner.original
            } catch (unavailable: UnqualifiedDisplaySize) {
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
                checkHostHealth()
                if (!rotationControl.deviceDisplayMatches(expected.width, expected.height, expected.rotation)) {
                    return@Condition null
                }
                matchingSourceLayout(expected, afterGeneration = -1)
            }, CHECKPOINT_MS) ?: sourceResizeNotExecuted(owner, "No full-window scene matching the saved default display $expected")
            val shrunkSize = shrunk.atRotation(expected.rotation)
            val shrunkDisplay = expected.copy(width = shrunkSize.width, height = shrunkSize.height)
            val coverageFailure = ProjectionImageOracle.predictedResizeCoverageFailure(scene, shrunkDisplay, expectedDefaults)
            if (coverageFailure != null) {
                sourceResizeNotExecuted(owner, "$coverageFailure for $shrunkDisplay using measured insets ${scene.insets}")
            }
            sourceResizeControl = owner
            expectedDisplay = expected
            evidence.text(
                "source-resize-original",
                "saved=$original shrunk=$shrunk\n" +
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
            "source-resize-not-executed",
            "reason=$reason\nsceneDisplay=${scene?.display} sceneView=${scene?.view}\n" +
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
            checkCaptureHealth()
            val oldGeneration = run.drawGeneration.get()
            val baseline = checkNotNull(captureInitialDisplay)
            // Consent may have recreated the Activity. Requalify the layout before the first global write.
            if (!owner.sizeChangeAttempted) {
                val matchesBaseline = rotationControl.deviceDisplayMatches(baseline.width, baseline.height, baseline.rotation) &&
                        rotationControl.readRotationPolicy() == originalPolicy && matchingSourceLayout(baseline, afterGeneration = -1) != null
                if (!matchesBaseline) sourceResizeNotExecuted(owner, "Display, rotation policy or layout changed before the first write")
            }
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
                    checkCaptureHealth()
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

    private suspend fun drawScene() {
        val before = run.drawGeneration.get()
        epoch++
        check(epoch in 1..7) { "Keep checkpoint marker colors distinct within one history" }
        main {
            run.requestedSceneEpoch = epoch
            checkNotNull(currentSceneView()).invalidate()
        }
        await("scene $epoch measured draw") { currentScene()?.let { it.generation > before } == true }
    }

    private fun currentSceneView(taskScene: Boolean = appWindowCapture): ProjectionSceneView? =
        if (taskScene) run.sceneActivity?.sceneView else run.activity?.sceneView

    private fun readDrawnScene(taskScene: Boolean = appWindowCapture): ProjectionScene? =
        if (taskScene) run.lastDrawnTaskScene else run.lastDrawnScene

    private fun currentScene(taskScene: Boolean = appWindowCapture): ProjectionScene? = main {
        val view = currentSceneView(taskScene) ?: return@main null
        val scene = readDrawnScene(taskScene)
        if (scene == null || scene.epoch != epoch || scene.activityIdentity != System.identityHashCode(view.context) ||
            !view.hasWindowFocus() || scene.display != readProjectionDisplay(view.context) || !view.matchesCurrentLayout(scene)
        ) {
            view.invalidate()
            return@main null
        }
        scene
    }

    private fun sameScene(left: ProjectionScene, right: ProjectionScene): Boolean =
        left.runId == right.runId && left.epoch == right.epoch && left.activityIdentity == right.activityIdentity &&
                left.display == right.display && left.view == right.view && left.insets == right.insets && left.patches == right.patches

    private fun captureTaskScene(scene: ProjectionScene): ProjectionScene {
        val bounds = sceneTaskBounds()
        fun taskCoordinates(rect: PixelRect): PixelRect =
            PixelRect(rect.left - bounds.left, rect.top - bounds.top, rect.right - bounds.left, rect.bottom - bounds.top)
        check(
            bounds.width > 0 && bounds.height > 0 && scene.view.left >= bounds.left && scene.view.right <= bounds.right &&
                    scene.view.top >= bounds.top && scene.view.bottom <= bounds.bottom
        ) {
            "Unqualified scene view ${scene.view} in task $bounds"
        }
        return scene.copy(
            display = scene.display.copy(width = bounds.width, height = bounds.height),
            view = taskCoordinates(scene.view),
            patches = scene.patches.map { it.copy(rect = taskCoordinates(it.rect)) },
        )
    }

    /** One attempt can end before either the screenshot or its verdict is available. */
    private class ScreenshotAttempt(val scene: ProjectionScene) {
        var bitmap: Bitmap? = null
        var verdict: ProjectionImageVerdict? = null
    }

    private suspend fun qualifySourceScreenshot(name: String, taskScene: Boolean = appWindowCapture): ProjectionScene {
        var latest: ScreenshotAttempt? = null
        try {
            val waitForScreenshot = "$name native screenshot qualification"
            val qualified = bounded(waitForScreenshot) {
                val startedAt = System.nanoTime()
                while (true) {
                    checkSamplingDeadline(startedAt, waitForScreenshot)
                    checkCaptureHealth()
                    val measured = currentScene(taskScene)
                    if (measured == null) {
                        run.changes.receive()
                    } else {
                        checkSamplingDeadline(startedAt, waitForScreenshot)
                        val attempt = ScreenshotAttempt(measured)
                        latest?.bitmap?.recycle()
                        latest = attempt
                        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot()) { "Native input screenshot unavailable" }
                        attempt.bitmap = bitmap
                        checkSamplingDeadline(startedAt, waitForScreenshot)
                        val result = ProjectionImageOracle.qualifySourceScreenshot(bitmap, measured)
                        attempt.verdict = result
                        if (result.passed && currentScene(taskScene)?.let { sameScene(it, measured) } == true) {
                            checkSamplingDeadline(startedAt, waitForScreenshot)
                            break
                        }
                        // onDraw precedes presentation. A pending change signal can trigger a retry before the next animation callback.
                        val nextFrame = CompletableDeferred<Unit>()
                        main { currentSceneView(taskScene)?.postOnAnimation { nextFrame.complete(Unit) } }
                        select {
                            nextFrame.onAwait { }
                            run.changes.onReceive { }
                        }
                    }
                    yield()
                }
                checkNotNull(latest)
            }
            evidence.text("$name-native-oracle", "scene=${qualified.scene}\nverdict=${qualified.verdict}\n")
            return qualified.scene
        } catch (failure: Throwable) {
            try {
                val attempt = latest
                attempt?.bitmap?.let { evidence.bitmap("$name-native", it) }
                evidence.text(
                    "$name-native-failure",
                    "scene=${attempt?.scene}\nscreenshotAcquired=${attempt?.bitmap != null}\n" +
                            "oracleReturned=${attempt?.verdict != null}\nverdict=${attempt?.verdict}\n",
                )
            } catch (diagnosticFailure: Throwable) {
                if (diagnosticFailure !== failure) failure.addSuppressed(diagnosticFailure)
            }
            throw failure
        } finally {
            latest?.bitmap?.recycle()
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
            stageResults[name] = if (failure is AssumptionViolatedException) {
                "skipped: ${failure.message}"
            } else {
                "structural-failure-from-${stageResults[name]}: ${failure.message}"
            }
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

    private suspend fun await(description: String, predicate: () -> Boolean) {
        bounded(description) {
            while (!predicate()) {
                checkCaptureHealth()
                run.changes.receive()
            }
            checkCaptureHealth()
        }
    }

    private suspend fun checkSamplingDeadline(startedAt: Long, description: String) {
        currentCoroutineContext().ensureActive()
        if (System.nanoTime() - startedAt >= TimeUnit.MILLISECONDS.toNanos(CHECKPOINT_MS)) throw waitTimeout(description)
    }

    private class CheckpointTimeout(message: String) : AssertionError(message)

    private fun waitTimeout(description: String): CheckpointTimeout =
        CheckpointTimeout("Timed out: $description; state=${session?.state?.value}; run=${run.id}")

    private suspend fun <T : Any> bounded(description: String, action: suspend () -> T): T =
        withTimeoutOrNull(CHECKPOINT_MS) { action() } ?: throw waitTimeout(description)

    fun checkHostHealth() = run.checkHostHealth()

    fun checkCaptureHealth() {
        checkHostHealth()
        val state = session?.state?.value
        check(state !is ScreenCaptureState.Terminal) {
            "Session ended; dependent stages are unreached: $state"
        }
    }

    @Suppress("DEPRECATION")
    private fun isProjectionServiceForeground(): Boolean = context.getSystemService(ActivityManager::class.java)
        .getRunningServices(Int.MAX_VALUE).any { it.service.className == ProjectionForegroundService::class.java.name && it.foreground }

    private fun <T> main(keepOnTimeout: Boolean = false, action: () -> T): T {
        if (Looper.myLooper() == mainHandler.looper) return action()
        val result = AtomicReference<Result<T>>()
        val done = CountDownLatch(1)
        val task = Runnable {
            result.set(runCatching(action))
            done.countDown()
        }
        check(mainHandler.post(task)) { "Test main looper rejected work" }
        if (!done.await(CHECKPOINT_MS, TimeUnit.MILLISECONDS)) {
            // A timed-out teardown still owns its exact component and must run when the looper resumes.
            if (!keepOnTimeout) mainHandler.removeCallbacks(task)
            throw AssertionError("Timed out waiting for the test main looper; run=${run.id}")
        }
        return result.get().getOrThrow()
    }

    /** Give each cleanup step its own timeout and collect failures without skipping later owners. */
    private inner class Cleanup {
        private val failures = ArrayList<Throwable>()

        suspend fun finish(): List<Throwable> {
            try {
                session?.let { stopCapture(it) }
            } finally {
                sourceResizeControl?.takeIf { it.sizeChangeAttempted }?.let { restoreDisplaySize(it) }
            }
            if (rotationControl.rotationChangeAttempted) restoreRotation()
            closeHost()
            return failures
        }

        private suspend fun attempt(description: String, action: suspend () -> Unit) {
            try {
                bounded(description, action)
            } catch (failure: Throwable) {
                failures += AssertionError(description, failure)
            }
        }

        private suspend fun stopCapture(current: ScreenCaptureSession) {
            val applied = lastOutputInfo
            val beforeStop = current.state.value
            attempt("request session shutdown") { current.requestStop() }
            attempt("await session shutdown and verify terminal output") {
                val result = current.awaitStopped()
                check(result is ScreenCaptureState.Stopped && result == current.state.value) {
                    "Expected successful stop, got $result and ${current.state.value}"
                }
                if (shutdown == Shutdown.Requested) {
                    check(result.reason == ScreenCaptureStopReason.Requested && result.lastOutputInfo == applied) {
                        "Expected requested stop with $applied, got $result"
                    }
                    if (beforeStop is ScreenCaptureState.Active) {
                        check(result.requestedParameters == beforeStop.requestedParameters) {
                            "Requested settings changed at shutdown: $beforeStop to $result"
                        }
                    }
                } else {
                    // Either reason is possible if the external trigger could not be qualified.
                    check(beforeStop !is ScreenCaptureState.Stopped || beforeStop.reason != ScreenCaptureStopReason.Requested) {
                        "Owner stop already published before external history cleanup: $beforeStop"
                    }
                    externalStop?.let { check(result == it) { "Shared shutdown changed from $it to $result" } }
                }
                run.recordReceipt("cleanup-shutdown=$result")
            }
            if (!sinkCloseChecked) attempt("exact sink shutdown") { verifySinkClose() }
        }

        private suspend fun restoreDisplaySize(owner: ProjectionDisplaySizeControl) {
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
                    "source-resize-restoration",
                    "saved=${owner.original}\ncurrent=$restoredEnvironment\n" +
                            "${displayAndHostDiagnostics()}\nrestorationFailures=${failures.map { it.message }}\n" +
                            "${owner.receipts.joinToString("\n")}\n",
                )
            }
        }

        private suspend fun restoreRotation() {
            val baseline = checkNotNull(rotationControl.baseline)
            attempt("restore saved user rotation locked checkpoint") {
                rotationControl.lockToSavedUserRotation()
                awaitDeviceCondition("saved user rotation locked checkpoint") { rotationControl.lockedUserRotationMatches() }
            }
            if (originalPolicy.autoRotate != 0) {
                attempt("restore automatic rotation policy") {
                    rotationControl.restoreAutomaticPolicy()
                    awaitDeviceCondition("restored automatic rotation policy") {
                        rotationControl.readRotationPolicy().autoRotate == originalPolicy.autoRotate
                    }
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

        private suspend fun closeHost() {
            if (quickSettingsAttempted) {
                attempt("dismiss the Cast shade and restore host focus") {
                    // Back may only close the expanded tiles. Collapse the shade without navigating the underlying task.
                    device.executeShellCommand("timeout -k 1s 5s cmd statusbar collapse")
                    while (!main { run.activity?.hasWindowFocus() == true }) run.changes.receive()
                    run.recordReceipt("cast-shade-dismissed hostFocused=true")
                }
            }
            run.closing = true
            attempt("finish the outstanding projection activity for this request") {
                // A timed-out main task may still be entering requestConsent. Check after crossing that looper.
                val pending = main(keepOnTimeout = true) {
                    if (!run.consentPending) return@main false
                    checkNotNull(run.activity).cancelConsent()
                    true
                }
                if (pending) {
                    while (run.consentPending || !main { run.activity?.hasWindowFocus() == true }) run.changes.receive()
                }
            }
            attempt("fence consent and shut down foreground service") {
                // Cross the main looper after closing admission so an in-flight result has recorded its launch.
                main(keepOnTimeout = true) { run.service?.stopFor(run) }
                while (run.serviceStartPending || run.service != null) run.changes.receive()
            }
            attempt("scene task closure") {
                main(keepOnTimeout = true) { run.sceneActivity?.finishAndRemoveTask() }
                while (run.sceneActivity != null) run.changes.receive()
            }
            attempt("Activity closure") { scenario?.close() }
            attempt("remaining host Activity closure") {
                // Launch can throw after creating the Activity but before returning a scenario.
                main(keepOnTimeout = true) { run.activity?.finish() }
                while (run.activity != null) run.changes.receive()
            }
            attempt("saved device policy verification") { check(rotationControl.readRotationPolicy() == originalPolicy) }
            attempt("test notification channel removal") {
                if (Build.VERSION.SDK_INT >= 26 && !ProjectionTestRuns.serviceInUse()) {
                    context.getSystemService(NotificationManager::class.java).deleteNotificationChannel(ProjectionForegroundService.CHANNEL)
                }
            }
            attempt("state observer shutdown") { observerJob.cancelAndJoin() }
            if (registryInstalled) {
                attempt("release projection test run") { main(keepOnTimeout = true) { run.releaseFixture() } }
            }
            attempt("projection host health after cleanup") { checkHostHealth() }
            if (session != null) {
                attempt("sink shutdown after host cleanup") { sink.verifyClosed() }
            }
        }
    }

    private fun reportOutcome(failure: Throwable?, finalState: ScreenCaptureState?) {
        val outcome = when (failure) {
            null -> "passed"
            is AssumptionViolatedException -> "skipped"
            else -> "failed"
        }
        evidence.text(
            "history-outcome", "outcome=$outcome\nhistory=$history\nrun=${run.id}\nplanned=$planned\nreached=$reached\n" +
                    "unreached=${planned.filterNot { it in reached }}\nstageResults=$stageResults\n" +
                    "failure=${failure?.stackTraceToString()}\nstate=$finalState\n" +
                    "${run.receipts.joinToString("\n")}\n${sink.describeEvents()}\n"
        )
    }

    companion object {
        private const val CHECKPOINT_MS = 15_000L

        val expectedDefaults: ScreenCaptureParameters = ScreenCaptureParameters(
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
                    check(fixture.reached == planned) { "Expected stages $planned, reached ${fixture.reached}" }
                    if (shutdown == Shutdown.External) {
                        checkNotNull(fixture.externalStop) { "No passive system stop before cleanup" }
                    }
                } catch (failure: Throwable) {
                    recordFailure(failure)
                }
                fixture.imageFailures.forEach(::recordFailure)
                val cleanupFailures = try {
                    withContext(NonCancellable) { fixture.Cleanup().finish() }
                } catch (failure: Throwable) {
                    listOf(failure)
                }
                cleanupFailures.forEach(::recordFailure)
                startReceiptFailure?.let(::recordFailure)
                val finalState = fixture.session?.state?.value
                fixture.run.session = null
                fixture.scenario = null
                fixture.sink.finishPixelRecording()
                try {
                    fixture.evidence.heap("heap-end", name)
                } catch (failure: Exception) {
                    recordFailure(failure)
                }
                try {
                    fixture.reportOutcome(primary, finalState)
                } catch (failure: Throwable) {
                    recordFailure(failure)
                }
                primary?.let { throw it }
            }
        }
    }
}

internal fun ProjectionCaptureFixture.halfDisplayStretch(): ScreenCaptureParameters = ScreenCaptureParameters(
    outputSize = OutputSize.TargetSize((display.width + 1) / 2, (display.height + 1) / 2, OutputSize.ContentMode.Stretch),
)
