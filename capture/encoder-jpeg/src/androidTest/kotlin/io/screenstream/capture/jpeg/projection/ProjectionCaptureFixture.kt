package io.screenstream.capture.jpeg.projection

import android.app.ActivityManager
import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.text.BidiFormatter
import android.text.TextPaint
import android.text.TextUtils
import android.view.accessibility.AccessibilityNodeInfo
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
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureSession
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.SourceRegion
import io.screenstream.capture.jpeg.DeviceJpegFixture
import io.screenstream.capture.jpeg.JpegBackendMode
import io.screenstream.capture.jpeg.JpegEncoder
import io.screenstream.capture.jpeg.JpegFrame
import io.screenstream.capture.jpeg.JpegStats
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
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
    private val observers = SupervisorJob()
    private val observerScope = CoroutineScope(
        observers + Dispatchers.Default + CoroutineExceptionHandler { _, failure -> run.recordHostFailure(failure) }
    )
    private val observations = ArrayDeque<String>()
    private val evidence = ProjectionEvidence(context, device, run.id)
    private val imageFailures = ArrayList<Throwable>()
    private val diagnosticFailures = ArrayList<Throwable>()
    private var geometryDiagnosticsAttempted = false
    private val reached = ArrayList<String>()
    private val stageResults = linkedMapOf<String, String>()
    private var scenario: ActivityScenario<ProjectionTestActivity>? = null
    private var session: ScreenCaptureSession? = null
    private var projectionSettled = true
    private var sessionCreationStartedNanos = 0L
    private var jpegStatsAfterConsumer: JpegStats? = null
    private var jpegEncoder: JpegEncoder? = null
    private var consumer: Deferred<Unit>? = null
    private val originalDisplay = readProjectionDisplay(context)
    private var expectedDisplay: ProjectionDisplay? = null
    private var epoch = 0
    private var lastCheckpointSequence = 0L
    private var registryInstalled = false
    private var consentUiPending = false
    private var consentWindowId: Int? = null
    private var popupWindowId: Int? = null
    private var lastExpected: ProjectionExpectation? = null
    private var requestedQuality = 80
    private var publicStartReturnedNanos: Long? = null
    private var firstCheckpointWait: FirstJpegCheckpointWait? = null
    private var statsAfterStop: ScreenCaptureStats? = null

    val display: ProjectionDisplay get() = checkNotNull(run.lastDrawnScene).display

    private suspend fun open() {
        check(context.applicationInfo.targetSdkVersion == 37) { "Test APK must target SDK37: ${context.applicationInfo.targetSdkVersion}" }
        check(device.isScreenOn && !checkNotNull(context.getSystemService(KeyguardManager::class.java)).isKeyguardLocked) {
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
    }

    suspend fun verifyFrameworkPattern(name: String) = stage(name) {
        val layout = DeviceJpegFixture.layout
        val parameters = ScreenCaptureParameters(
            outputSize = OutputSize.TargetSize(layout.widthPx, layout.heightPx, OutputSize.ContentMode.Stretch),
        )
        start(parameters, backendMode = JpegBackendMode.FrameworkOnly)
        val frame = bounded("framework tile pattern") {
            var received: OwnedProjectionFrame? = null
            while (received == null) {
                checkHostAndSessionHealth()
                received = select {
                    frames.onReceive { it }
                    run.changes.onReceive { null }
                }
            }
            received
        }
        checkHostAndSessionHealth()
        evidence.frame(name, frame)
        check(frame.outputInfo.parameters == parameters)
        check(frame.outputInfo.finalImageSize.widthPx == layout.widthPx && frame.outputInfo.finalImageSize.heightPx == layout.heightPx)
        check(frame.quality == DeviceJpegFixture.JPEG_QUALITY)
        DeviceJpegFixture.assertDecodedJpegMatchesPattern(frame.jpeg)
        stageResults[name] = "exercised-image-pass"
    }

    suspend fun start(parameters: ScreenCaptureParameters, checkJpegBounds: Boolean = false) =
        start(parameters, JpegBackendMode.Auto, checkJpegBounds)

    private suspend fun start(
        parameters: ScreenCaptureParameters,
        backendMode: JpegBackendMode,
        checkJpegBounds: Boolean = false,
    ) {
        check(session == null)
        val jpeg = JpegEncoder(backendMode = backendMode)
        val sink = when (backendMode) {
            JpegBackendMode.Auto -> jpeg
            JpegBackendMode.FrameworkOnly -> frameworkPatternSink(jpeg, run::recordHostFailure)
        }
        evidence.text(
            "environment", "history=$history\nrun=${run.id}\nAPI=${Build.VERSION.SDK_INT}\nbuild=${Build.FINGERPRINT}\n" +
                    "ABIs=${Build.SUPPORTED_ABIS.contentToString()}\ntarget=${context.applicationInfo.targetSdkVersion}\n" +
                    "backendMode=$backendMode\nprocess64Bit=${Process.is64Bit()}\n" +
                    "originalDisplay=$originalDisplay\nplanned=$planned\n"
        )
        check(!device.hasObject(By.res(CONFIRM_ID).pkg(SYSTEM_UI))) { "Unexpected SystemUI prompt before projection consent" }
        consentUiPending = true
        main { checkNotNull(run.activity).requestConsent() }
        approveConsent()
        await("real foreground service promotion") { run.service != null && isProjectionServiceForeground() }
        val service = checkNotNull(run.service)
        val (resultCode, consentData) = run.takeConsent()
        val manager = checkNotNull(service.getSystemService(MediaProjectionManager::class.java))
        val projection = checkNotNull(manager.getMediaProjection(resultCode, consentData))
        projectionSettled = false
        val created = try {
            sessionCreationStartedNanos = SystemClock.elapsedRealtimeNanos()
            ScreenCaptureSession.create(service.applicationContext, projection, sink)
        } catch (failure: Throwable) {
            try {
                projection.stop()
                projectionSettled = true
            } catch (cleanup: Throwable) {
                failure.addSuppressed(cleanup)
            }
            throw failure
        }
        session = created
        jpegEncoder = jpeg
        run.session = created
        observerScope.launch {
            created.state.collect { state ->
                record("state=$state")
                run.signal()
            }
        }
        observerScope.launch {
            created.diagnosticEvents.collect { event -> record("diagnostic=$event") }
        }
        consumer = observerScope.async(start = CoroutineStart.UNDISPATCHED) {
            jpeg.consumeFrames { onFrame(it, checkJpegBounds) }
        }.also { task ->
            task.invokeOnCompletion { failure ->
                if (failure != null) run.recordHostFailure(failure)
            }
        }
        evidence.text("start-input", "parameters=$parameters\n")
        bounded("completed public start") {
            check(created.start(parameters) == ScreenCaptureStart.Ready) { "Capture stopped before readiness" }
        }
        publicStartReturnedNanos = SystemClock.elapsedRealtimeNanos()
        run.recordReceipt("public-start-returned")
    }

    private fun onFrame(frame: JpegFrame, checkJpegBounds: Boolean) {
        val entryNanos = SystemClock.elapsedRealtimeNanos()
        // Callbacks are serial. A re-encode can preserve readGrantTimeNs, so use a local ordinal plus scene markers.
        val previous = frameCallbacks.get()
        val entered = previous.copy(
            callbackCount = previous.callbackCount + 1,
            firstCallbackEntryNanos = previous.firstCallbackEntryNanos ?: entryNanos,
        )
        frameCallbacks.set(entered)
        val bytes = ByteArray(frame.byteCount)
        check(frame.copyTo(bytes) == bytes.size)
        val owned = OwnedProjectionFrame(
            run.id, bytes, entered.callbackCount, frame.readGrantTimeNs, frame.outputInfo, frame.quality,
        )
        // Transitional frames may show an earlier scene, but their own grant and metadata must still be valid.
        if (owned.readGrantTimeNs !in sessionCreationStartedNanos..entryNanos) {
            run.recordHostFailure(
                AssertionError(
                    "Callback ${owned.sequence} readGrantTimeNs=${owned.readGrantTimeNs} outside " +
                            "$sessionCreationStartedNanos..$entryNanos for ${owned.outputInfo}"
                )
            )
            return
        }
        if (checkJpegBounds) {
            val size = owned.outputInfo.finalImageSize
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outMimeType != "image/jpeg" || bounds.outWidth != size.widthPx || bounds.outHeight != size.heightPx) {
                run.recordHostFailure(
                    AssertionError(
                        "Callback ${owned.sequence} expected image/jpeg for ${owned.outputInfo}, " +
                                "decoded ${bounds.outMimeType} ${bounds.outWidth}x${bounds.outHeight}"
                    )
                )
                return
            }
        }
        check(frames.trySend(owned).isSuccess)
        frameCallbacks.set(
            entered.copy(
                successfulSendCount = entered.successfulSendCount + 1,
                firstSuccessfulSendNanos = entered.firstSuccessfulSendNanos ?: SystemClock.elapsedRealtimeNanos(),
            )
        )
        run.signal()
    }

    suspend fun checkpoint(name: String, parameters: ScreenCaptureParameters): Unit =
        verifyJpegCheckpoint(name, parameters, requestedQuality)

    suspend fun updateAndCheckpoint(name: String, parameters: ScreenCaptureParameters): Unit =
        verifyJpegCheckpoint(name, parameters, requestedQuality) { check(checkNotNull(session).tryUpdate(parameters)) }

    suspend fun updateQualityAndCheckpoint(name: String, parameters: ScreenCaptureParameters, quality: Int): Unit =
        verifyJpegCheckpoint(name, parameters, quality) {
            val engine = checkNotNull(session)
            val before = (engine.state.value as ScreenCaptureState.Active).outputInfo
            check(checkNotNull(jpegEncoder).tryUpdateQuality(quality))
            val after = engine.state.value
            check(after is ScreenCaptureState.Active && after.outputInfo == before) {
                "JPEG quality changed the active capture output: before=$before after=$after"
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
        val firstWait = if (firstCheckpointWait == null) FirstJpegCheckpointWait(name).also { firstCheckpointWait = it } else null
        update()
        var scene = awaitQualifiedSourceScreenshot(name, drawScene(), firstWait)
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
                    if (candidate.runId != run.id || candidate.sequence <= lowerSequence) continue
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
        val passed = !waitTimedOut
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
        val jpegStats: JpegStats?,
    )

    private fun readWaitOutcome(timedOut: Boolean?): JpegCheckpointWaitOutcome =
        JpegCheckpointWaitOutcome(
            SystemClock.elapsedRealtimeNanos(), timedOut, frameCallbacks.get(), session?.stats?.value, jpegEncoder?.snapshotStats(),
        )

    suspend fun invalidCropAndRecover(name: String, invalid: ScreenCaptureParameters, valid: ScreenCaptureParameters) {
        stage(name) {
            checkHostAndSessionHealth()
            val before = checkNotNull(lastExpected)
            check(checkNotNull(session).tryUpdate(invalid))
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
        var screenshotCount = 0
        var primary: Throwable? = null
        try {
            // View.onDraw records geometry before presentation. Poll display screenshots until the source scene
            // qualifies for the separate JPEG oracle.
            val qualified = withTimeoutOrNull(CHECKPOINT_MS.milliseconds) {
                while (true) {
                    currentCoroutineContext().ensureActive()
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
                    screenshotCount++
                    val sourceScreenshotVerdict = ProjectionImageOracle.qualifySourceScreenshot(captured, qualifiedScene)
                    verdict = sourceScreenshotVerdict
                    if (sourceScreenshotVerdict.passed && currentScene() == qualifiedScene) break
                    val nextFrame = CompletableDeferred<Unit>()
                    main { run.activity?.sceneView?.postOnAnimation { nextFrame.complete(Unit) } }
                    select {
                        nextFrame.onAwait { }
                        run.changes.onReceive { }
                    }
                }
            } != null
            if (qualified && firstWait != null) firstWait.sourceScreenshotQualifiedNanos = SystemClock.elapsedRealtimeNanos()
            evidence.text("$name-native-oracle", "qualified=$qualified observations=$screenshotCount\nscene=$qualifiedScene\n$verdict\n")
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
        val automation = instrumentation.uiAutomation
        check(device.wait(Until.hasObject(By.res(CONFIRM_ID).pkg(SYSTEM_UI)), CONSENT_MS)) {
            "Real MediaProjection consent unavailable; qualify SystemUI selectors"
        }
        val resources = context.packageManager.getResourcesForApplication(SYSTEM_UI)
        // Oplus can show the full label where AOSP uses an ellipsized one.
        val label = context.applicationInfo.loadLabel(context.packageManager)
        val shortLabel = TextUtils.ellipsize(label, TextPaint().apply { textSize = 42f }, 500f, TextUtils.TruncateAt.END)
        val names = setOf(label.toString(), shortLabel.toString()).map { BidiFormatter.getInstance().unicodeWrap(it) }

        fun stringId(key: String) = resources.getIdentifier(key, "string", SYSTEM_UI)

        val messages = listOf(
            "media_projection_dialog_text", "media_projection_dialog_warning", "media_projection_entry_app_permission_dialog_title",
            "oplus_media_projection_dialog_text",
        ).flatMap { key ->
            val id = stringId(key)
            if (id == 0) return@flatMap emptyList()
            names.mapNotNull { name -> resources.getString(id, name).takeIf { name in it } }
        }.toSet()

        fun prompt(): AccessibilityNodeInfo {
            val root = checkNotNull(automation.rootInActiveWindow) { "No active projection prompt" }
            check(root.packageName == SYSTEM_UI && root.windowId == consentWindowId && root.window?.isFocused == true) {
                "Projection prompt changed"
            }
            check(root.findAccessibilityNodeInfosByViewId(CONFIRM_ID).size == 1) { "Missing or ambiguous confirmation button" }
            check(automation.windows.count { window ->
                window.root?.let { it.packageName == SYSTEM_UI && it.findAccessibilityNodeInfosByViewId(CONFIRM_ID).isNotEmpty() } == true
            } == 1) { "Ambiguous SystemUI confirmation" }
            check(messages.any { expected ->
                root.findAccessibilityNodeInfosByText(expected).singleOrNull {
                    it.packageName == SYSTEM_UI && it.isVisibleToUser && it.text?.toString() == expected
                } != null
            }) { "Unqualified MediaProjection prompt for ${context.packageName}" }
            return root
        }

        fun AccessibilityNodeInfo.clickQualified() {
            check(
                refresh() && window?.isActive == true && packageName == SYSTEM_UI && isVisibleToUser && isEnabled && isClickable &&
                        performAction(AccessibilityNodeInfo.ACTION_CLICK)
            ) { "Projection control unavailable" }
        }

        fun selector(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            val options = root.findAccessibilityNodeInfosByViewId(LEGACY_SELECTOR) +
                    root.findAccessibilityNodeInfosByViewId(MODERN_SELECTOR)
            check(options.size <= 1) { "Ambiguous projection selector" }
            return options.singleOrNull()
        }

        consentWindowId = checkNotNull(automation.rootInActiveWindow).windowId
        evidence.ui("consent-before")
        val spinner = selector(prompt())
        var wholeDisplay: String? = null
        if (spinner != null) {
            val prefix = if (spinner.viewIdResourceName == LEGACY_SELECTOR) "screen_share_permission_dialog_option_"
            else "media_projection_entry_app_permission_dialog_option_text_"
            wholeDisplay = resources.getString(stringId(prefix + "entire_screen"))
            val singleApp = resources.getString(stringId(prefix + "single_app"))
            val spinnerBounds = Rect().also(spinner::getBoundsInScreen)
            spinner.clickQualified()
            check(device.wait(Until.hasObject(By.text(wholeDisplay).pkg(SYSTEM_UI)), CONSENT_MS))
            val popupId = checkNotNull(automation.rootInActiveWindow).windowId
            popupWindowId = popupId
            evidence.ui("consent-options")
            wholeDisplayChoice(popupId, spinner, spinnerBounds, singleApp, wholeDisplay).clickQualified()
            check(device.wait(Until.hasObject(By.res(spinner.viewIdResourceName).hasDescendant(By.text(wholeDisplay))), CONSENT_MS)) {
                "SystemUI did not confirm whole-display consent selection"
            }
        } else {
            check(Build.VERSION.SDK_INT < 34) { "Modern consent has no qualified whole-display selector" }
        }
        evidence.ui("consent-whole-display")
        val current = prompt()
        val selected = selector(current)
        check(
            selected == spinner && (wholeDisplay == null || selected?.findAccessibilityNodeInfosByText(wholeDisplay)
            ?.singleOrNull { it.isVisibleToUser && it.text?.toString() == wholeDisplay } != null)) {
            "Projection selection changed before confirmation"
        }
        current.findAccessibilityNodeInfosByViewId(CONFIRM_ID).single().clickQualified()
    }

    private fun wholeDisplayChoice(
        popupId: Int,
        spinner: AccessibilityNodeInfo,
        spinnerBounds: Rect,
        singleApp: String,
        wholeDisplay: String,
    ): AccessibilityNodeInfo {
        // A modal dropdown can hide its anchor from accessibility. Require the same active popup,
        // both localized choices in one list and the first row exactly over the qualified spinner.
        val popup = checkNotNull(instrumentation.uiAutomation.windows.singleOrNull { it.isActive && it.isFocused && it.id == popupId })
        val root = checkNotNull(popup.root)
        val anchor = popup.anchor
        check(popupId != consentWindowId && root.packageName == SYSTEM_UI && (anchor == null || anchor == spinner)) {
            "Projection dropdown changed or has a different anchor"
        }
        val options = root.findAccessibilityNodeInfosByViewId("android:id/text1")
        check(options.map { it.text?.toString() } == listOf(singleApp, wholeDisplay) && options.all { it.isVisibleToUser }) {
            "Unqualified whole-display options"
        }
        val first = checkNotNull(options[0].parent)
        val choice = checkNotNull(options[1].parent)
        val list = checkNotNull(first.parent)
        check(
            list == choice.parent && list.className == "android.widget.ListView" && list.childCount == 2 &&
                    Rect().also(first::getBoundsInScreen) == spinnerBounds
        ) { "Dropdown does not match the projection selector" }
        return choice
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
    private fun isProjectionServiceForeground(): Boolean = checkNotNull(context.getSystemService(ActivityManager::class.java))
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
                session.requestStop()
                val outcome = session.awaitStopped()
                projectionSettled = true
                statsAfterStop = session.stats.value
                // A projection stop can win a race with our request. A failed capture can also shut down normally.
                check(outcome is ScreenCaptureState.Stopped) { "Capture failed: $outcome" }
            }
        }
        attempt("JPEG consumer completion") {
            consumer?.let { task ->
                try {
                    task.await()
                } finally {
                    if (task.isCompleted) jpegStatsAfterConsumer = checkNotNull(jpegEncoder).snapshotStats()
                }
                val stats = checkNotNull(jpegStatsAfterConsumer)
                val callbacks = frameCallbacks.get()
                check(
                    stats.callbackFailureCount == 0L && stats.deliveredFrameCount == callbacks.callbackCount &&
                            callbacks.callbackCount == callbacks.successfulSendCount
                ) {
                    "JPEG callback accounting mismatch: $callbacks ${stats.counts()}"
                }
            }
        }
        attempt("foreground service shutdown") {
            main {
                run.service?.let { service ->
                    service.stopForeground(Service.STOP_FOREGROUND_REMOVE)
                    service.stopSelf()
                }
            }
            while (run.serviceStartPending || run.service != null) run.changes.receive()
        }
        if (consentUiPending) attempt("finish the outstanding projection request") {
            // Closing the host alone can leave its SystemUI request open.
            main { run.activity?.cancelPendingConsent() }
        }
        attempt("Activity closure") { scenario?.close() }
        if (consentUiPending) attempt("projection consent UI closure") {
            check(device.wait(Condition {
                !device.hasObject(By.res(CONFIRM_ID).pkg(SYSTEM_UI)) &&
                        instrumentation.uiAutomation.windows.none { it.id == consentWindowId || it.id == popupWindowId }
            }, CONSENT_MS)) {
                "Unresolved SystemUI consent UI after Activity closure"
            }
            consentUiPending = false
        }
        attempt("test notification channel removal") {
            if (Build.VERSION.SDK_INT >= 26 && run.createdNotificationChannel && run.service == null) {
                val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
                manager.deleteNotificationChannel(ProjectionTestService.CHANNEL)
            }
        }
        attempt("observer shutdown") { observers.cancelAndJoin() }
        run.hostFailure.get()?.let { failures += it }
        if (registryInstalled) {
            attempt("projection run removal") {
                check(
                    projectionSettled && !consentUiPending && observers.isCompleted &&
                            !run.serviceStartPending && run.service == null && run.activity == null
                ) {
                    "Retaining projection run ${run.id} with projectionSettled=$projectionSettled, " +
                            "consentUiPending=$consentUiPending, observersCompleted=${observers.isCompleted}, " +
                            "serviceStartPending=${run.serviceStartPending}, service=${run.service}, activity=${run.activity}"
                }
                ProjectionTestRuns.remove(run)
            }
        }
        return failures
    }

    private fun reportOutcome(failure: Throwable?) {
        evidence.text(
            "history-outcome", "history=$history\nrun=${run.id}\nplanned=$planned\nreached=$reached\n" +
                    "unreached=${planned.filterNot { it in reached }}\nstageResults=$stageResults\nimageFailures=${imageFailures.map { it.message }}\n" +
                    "failure=${failure?.stackTraceToString()}\nstate=${session?.state?.value}\n" +
                    "${observations()}\n${run.receipts.joinToString("\n")}\n"
        )
    }

    private fun JpegStats.counts(): String =
        "encodedFrameCount=$encodedFrameCount encodingFailureCount=$encodingFailureCount staleFrameCount=$staleFrameCount " +
                "publishedFrameCount=$publishedFrameCount deliveredFrameCount=$deliveredFrameCount callbackFailureCount=$callbackFailureCount"

    private fun reportFirstJpegCheckpointWait() {
        val wait = firstCheckpointWait
        val outcome = wait?.outcome
        val nominalDeadline = wait?.startedNanos?.plus(CHECKPOINT_MS.milliseconds.inWholeNanoseconds)
        evidence.text(
            "first-frame-receipt",
            "history=$history\nrun=${run.id}\ncheckpoint=${wait?.checkpoint}\nclock=elapsedRealtimeNanos\n" +
                    "publicStartReturnedNanos=$publicStartReturnedNanos\nnativeQualifiedNanos=${wait?.sourceScreenshotQualifiedNanos}\n" +
                    "jpegWaitStartedNanos=${wait?.startedNanos}\njpegWaitNominalDeadlineNanos=$nominalDeadline\n" +
                    "jpegWaitEndedNanos=${outcome?.endedNanos}\njpegWaitTimedOut=${outcome?.timedOut}\n" +
                    "callbacksAtWaitOutcome=${outcome?.callbacks}\nstatsAtWaitOutcome=${outcome?.stats}\n" +
                    "jpegStatsAtWaitOutcome=${outcome?.jpegStats?.counts()}\njpegStatsAfterConsumer=${jpegStatsAfterConsumer?.counts()}\n" +
                    "callbacksAtExport=${frameCallbacks.get()}\nstatsAfterStop=$statsAfterStop\n"
        )
    }

    internal companion object {
        private const val CHECKPOINT_MS: Long = 15_000
        private const val CONSENT_MS: Long = 10_000
        private const val SYSTEM_UI = "com.android.systemui"
        private const val CONFIRM_ID = "android:id/button1"
        private const val LEGACY_SELECTOR = "$SYSTEM_UI:id/screen_share_mode_spinner"
        private const val MODERN_SELECTOR = "$SYSTEM_UI:id/screen_share_mode_options"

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
                fun recordFailure(failure: Throwable) {
                    val previous = primary
                    if (previous == null) primary = failure else if (previous !== failure) previous.addSuppressed(failure)
                }

                try {
                    fixture.open()
                    fixture.action()
                    check(fixture.reached == planned && fixture.stageResults.keys.toList() == planned) {
                        "History $name reached ${fixture.reached}. Planned stages were $planned."
                    }
                    check(fixture.stageResults.values.all { it.startsWith("exercised-") }) {
                        "History $name left unfinished stages: ${fixture.stageResults}"
                    }
                } catch (failure: Throwable) {
                    primary = fixture.imageFailures.firstOrNull()
                    recordFailure(failure)
                }
                fixture.imageFailures.forEach(::recordFailure)
                fixture.diagnosticFailures.forEach(::recordFailure)
                withContext(NonCancellable) { fixture.cleanup() }.forEach(::recordFailure)
                try {
                    fixture.reportOutcome(primary)
                } catch (failure: Throwable) {
                    recordFailure(failure)
                }
                try {
                    fixture.reportFirstJpegCheckpointWait()
                } catch (failure: Throwable) {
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
