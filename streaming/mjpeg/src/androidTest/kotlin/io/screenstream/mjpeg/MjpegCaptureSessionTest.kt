package io.screenstream.mjpeg

import android.app.Activity
import android.app.UiAutomation
import android.graphics.BitmapFactory
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.Settings
import android.view.Display
import android.view.WindowManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.OutputSize
import io.screenstream.capture.jpeg.JpegBackendMode
import io.screenstream.mjpeg.DeviceCaptureDriver.Companion.matchesTarget
import io.screenstream.mjpeg.http.media.MjpegMultipartConnection
import io.screenstream.mjpeg.settings.ImageSettings
import io.screenstream.mjpeg.settings.StreamBehaviorSettings.PostStopImage
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/** Real Android result dispatch and projection termination, with production MJPEG owners. */
@RunWith(AndroidJUnit4::class)
internal class MjpegCaptureSessionDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @Test
    fun decliningConsentKeepsTheViewerConnectedForTheNextCapture() = with(DeviceCaptureDriver(compose)) {
        openHost().use { fixture ->
            val host = fixture.host
            val logo = placeholder
            MjpegMultipartConnection(host.port).use { stream ->
                assertContentEquals(logo, stream.nextFrame())
                val declined = submitCapture(host)
                assertTrue(declined.usesSystemConsent, "First attempt must submit real Android consent")
                declineSystemConsent()
                awaitActivityResult(host, declined.attempt, Activity.RESULT_CANCELED)
                awaitHostCondition(host, "declined attempt cleanup") {
                    runningModule(host)?.status?.let { !it.isStreaming && it.captureAttempt == null } == true
                }
                awaitStartButton(host)
                assertTrue(serviceIsRunning())
                assertContentEquals(logo, requestJpeg(host.port))
                assertContentEquals(logo, stream.nextFrame(), "Unexpected live frame during declined consent")

                val accepted = startCapture(host)
                assertNotEquals(declined.attempt, accepted)
                assertEquals(listOf(declined.attempt, accepted), host.systemConsentAttempts.toList())
                assertTrue(host.reusedConsentAttempts.isEmpty())
                awaitJpegTarget(host.port, green = false)
                stream.awaitTarget(green = false)
                compose.runOnUiThread { host.showGreenTarget.value = true }
                awaitJpegTarget(host.port, green = true)
                stream.awaitTarget(green = true)
                exitAndAssertResourcesReleased(host, stream, accepted.instanceId)
            }
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 35)
    fun systemProjectionChipStopRestoresIdleHttpAndRestartRequiresFreshConsent() = with(DeviceCaptureDriver(compose)) {
        qualifySystemChipSelector()
        // This system Stop test uses 100% scale. The viewer restart test keeps the 50% default.
        openHost(imageSettings = ImageSettings(scalePercent = 100.0)).use { fixture ->
            val host = fixture.host
            val logo = placeholder
            val first = startCapture(host)
            awaitJpegTarget(host.port, green = false)
            MjpegMultipartConnection(host.port).use { stream ->
                stream.awaitTarget(green = false)
                // The fixture explicitly disables MJPEG's ACTION_SCREEN_OFF automation and selects Placeholder.
                stopProjectionUsingSystemChip(this)
                awaitHostCondition(host, "OS projection stop propagated through real Engine and MJPEG cleanup") {
                    runningModule(host)?.status?.let { !it.isStreaming && it.captureAttempt == null } == true
                }
                awaitStartButton(host)
                assertTrue(serviceIsRunning(), "System projection stop must preserve the module Service")
                awaitHostCondition(host, "post-system-stop JPEG placeholder") { requestJpeg(host.port).contentEquals(logo) }
                stream.awaitFrame("post-system-stop multipart placeholder") { it.contentEquals(logo) }
                compose.runOnUiThread { host.showGreenTarget.value = true }
                compose.waitForIdle()
                assertContentEquals(logo, stream.nextFrame(), "Unexpected live frame after the stopped placeholder")
                assertContentEquals(logo, requestJpeg(host.port), "Post-stop target changes must not become live images")

                val next = startCapture(host)
                assertNotEquals(first, next)
                assertEquals(listOf(first, next), host.systemConsentAttempts.toList(), "Restart must obtain fresh system consent")
                assertTrue(host.reusedConsentAttempts.isEmpty())
                awaitJpegTarget(host.port, green = true)
                stream.awaitTarget(green = true)
                compose.runOnUiThread { host.showGreenTarget.value = false }
                awaitJpegTarget(host.port, green = false)
                stream.awaitTarget(green = false)
                exitAndAssertResourcesReleased(host, stream, next.instanceId)
            }
        }
    }

    private fun qualifySystemChipSelector() {
        if (Build.VERSION.SDK_INT != 35) return
        val arguments = InstrumentationRegistry.getArguments()
        if (!arguments.getString("mjpeg.systemStopChipResource").isNullOrBlank() ||
            !arguments.getString("mjpeg.systemStopChipDescription").isNullOrBlank()
        ) return
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val resources = context.packageManager.getResourcesForApplication("com.android.systemui")
        assumeTrue(
            "SystemUI chip selector unavailable; this API 35 runtime is unqualified for system-stop coverage",
            resources.getIdentifier("share_to_app_chip_accessibility_label", "string", "com.android.systemui") != 0,
        )
    }

    private fun stopProjectionUsingSystemChip(support: DeviceCaptureDriver) {
        support.saveUiEvidence("projection-active-before-system-chip")
        val arguments = InstrumentationRegistry.getArguments()
        val chipResource = arguments.getString("mjpeg.systemStopChipResource")
        val chipDescription = arguments.getString("mjpeg.systemStopChipDescription")
        val selector = when {
            !chipResource.isNullOrBlank() -> By.res(chipResource).pkg("com.android.systemui")
            !chipDescription.isNullOrBlank() -> By.desc(chipDescription).pkg("com.android.systemui")
            else -> {
                val systemUiResources = support.context.packageManager.getResourcesForApplication("com.android.systemui")
                val id = systemUiResources.getIdentifier("share_to_app_chip_accessibility_label", "string", "com.android.systemui")
                check(id != 0) { "Qualify this SystemUI chip selector and supply mjpeg.systemStopChipResource or mjpeg.systemStopChipDescription" }
                By.desc(systemUiResources.getString(id)).pkg("com.android.systemui")
            }
        }
        checkNotNull(support.device.wait(Until.findObject(selector), 10_000)) {
            "Real projection status chip was not found; runtime/selectors are unqualified"
        }.click()
        checkNotNull(support.device.wait(Until.findObject(By.res("android:id/button1").pkg("com.android.systemui")), 5_000)) {
            "SystemUI projection-stop confirmation did not appear"
        }.click()
    }

    @Test
    fun stoppedViewerSwitchesBetweenLogoAndLastFrameWithoutResumingCapture() = with(DeviceCaptureDriver(compose)) {
        openHost(imageSettings = ImageSettings(jpegBackendMode = JpegBackendMode.FrameworkOnly)).use { fixture ->
            val host = fixture.host
            val logo = placeholder
            val attempt = startCapture(host)
            val submissions = host.systemConsentAttempts.toList()
            val reuses = host.reusedConsentAttempts.toList()
            val launches = host.consentLaunchReceipts.toList()
            val results = host.consentResultReceipts.toList()

            fun isIdle() = runningModule(host)?.status?.let { !it.isStreaming && it.captureAttempt == null } == true

            fun assertStillStopped() {
                assertTrue(isIdle())
                assertEquals(submissions, host.systemConsentAttempts.toList())
                assertEquals(reuses, host.reusedConsentAttempts.toList())
                assertEquals(launches, host.consentLaunchReceipts.toList())
                assertEquals(results, host.consentResultReceipts.toList())
            }

            MjpegMultipartConnection(host.port).use { stream ->
                fun awaitLogo() {
                    awaitHostCondition(host, "stopped JPEG logo") { requestJpeg(host.port).contentEquals(logo) }
                    stream.awaitFrame("stopped multipart logo") { it.contentEquals(logo) }
                    assertStillStopped()
                }

                awaitJpegTarget(host.port, green = false)
                stream.awaitTarget(green = false)
                compose.runOnUiThread { host.showGreenTarget.value = true }
                awaitJpegTarget(host.port, green = true)
                stream.awaitTarget(green = true)

                compose.onNodeWithContentDescription(context.getString(R.string.mjpeg_stream_stop_capture)).assertIsEnabled().performClick()
                awaitHostCondition(host, "capture stop") { isIdle() }
                awaitLogo()
                compose.runOnUiThread { host.showGreenTarget.value = false }
                compose.waitForIdle()
                awaitSavedMjpegSettings(host.settings) {
                    copy(behavior = behavior.copy(postStopImage = PostStopImage.LastAvailableFrame))
                }
                // A later green frame may have arrived between the last live read and Stop.
                val retained = awaitJpegTarget(host.port, green = true)
                stream.awaitFrame("same retained green JPEG") { it.contentEquals(retained) }
                assertContentEquals(retained, stream.nextFrame())
                assertContentEquals(retained, requestJpeg(host.port))
                assertStillStopped()

                awaitSavedMjpegSettings(host.settings) {
                    copy(behavior = behavior.copy(postStopImage = PostStopImage.Placeholder))
                }
                awaitLogo()
                exitAndAssertResourcesReleased(host, stream, attempt.instanceId)
            }
        }
    }

    @Test
    fun invalidCropSuspendsLiveOutputUntilValidGeometryRestoresTheSameViewer() = with(DeviceCaptureDriver(compose)) {
        openHost().use { fixture ->
            val host = fixture.host
            val attempt = startCapture(host)
            awaitJpegTarget(host.port, green = false)
            val submissions = host.systemConsentAttempts.toList()
            val reuses = host.reusedConsentAttempts.toList()
            val logo = placeholder
            MjpegMultipartConnection(host.port).use { stream ->
                stream.awaitTarget(green = false)
                // Nonnegative values are legal settings. This inset exceeds every positive Int-width
                // source and is rejected by the real Engine only once authoritative geometry is applied.
                awaitSavedMjpegSettings(host.settings) {
                    copy(image = image.copy(cropEnabled = true, cropInsets = CropInsetsPx(Int.MAX_VALUE, 0, 0, 0)))
                }
                awaitHostCondition(host, "real invalid-geometry suspension selects the JPEG placeholder") {
                    requestJpeg(host.port).contentEquals(logo)
                }
                stream.awaitFrame("placeholder after the live invalid crop") { it.contentEquals(logo) }
                val suspension = context.getString(R.string.mjpeg_error_suspension_invalid_request)
                val sections = compose.onNode(hasScrollToIndexAction())

                // A LazyColumn can drop off-screen text from semantics while the section still exists.
                fun suspensionIndex() = sections.fetchSemanticsNode().config[SemanticsProperties.IndexForKey]("suspension")
                // HTTP can publish the placeholder before the controller publishes the suspension to Compose.
                awaitHostCondition(host, "suspension section added") { suspensionIndex() >= 0 }
                sections.performScrollToNode(hasText(suspension))
                compose.onNodeWithText(suspension).assertIsDisplayed()
                assertEquals(attempt, runningModule(host)?.status?.captureAttempt)
                assertEquals(true, runningModule(host)?.status?.isStreaming, "Confirmed capture remains streaming while its Engine is suspended")
                assertTrue(serviceIsRunning())

                compose.runOnUiThread { host.showGreenTarget.value = true }
                awaitSavedMjpegSettings(host.settings) {
                    copy(
                        image = image.copy(
                            cropEnabled = false,
                            cropInsets = CropInsetsPx.ZERO,
                            outputSelection = ImageSettings.OutputSelection.TargetSize,
                            targetSize = OutputSize.TargetSize(320, 192, OutputSize.ContentMode.Stretch),
                        )
                    )
                }
                val recoveredJpeg = awaitJpeg(
                    host.port, "crop-recovered-320x192", "decoded 320x192 recovery with a newly changed target",
                ) { jpeg ->
                    dimensions(jpeg) == (320 to 192) && matchesTarget(jpeg, green = true)
                }
                stream.awaitFrame("320x192 recovered multipart target") {
                    dimensions(it) == (320 to 192) && matchesTarget(it, green = true)
                }
                saveJpegEvidence("crop-recovered-320x192", recoveredJpeg)
                awaitHostCondition(host, "suspension section removed") { suspensionIndex() == -1 }
                assertEquals(attempt, runningModule(host)?.status?.captureAttempt)
                assertEquals(true, runningModule(host)?.status?.isStreaming)
                assertEquals(submissions, host.systemConsentAttempts.toList())
                assertEquals(reuses, host.reusedConsentAttempts.toList())
                exitAndAssertResourcesReleased(host, stream, attempt.instanceId)
            }
        }
    }

    @Test
    fun rotatingAndRestoringTheDisplayKeepsTheCaptureAndViewer() = with(DeviceCaptureDriver(compose)) {
        val resolver = context.contentResolver
        val originalAutoRotate = Settings.System.getInt(resolver, Settings.System.ACCELEROMETER_ROTATION, 0)
        val originalUserRotation = Settings.System.getInt(resolver, Settings.System.USER_ROTATION, 0)
        val originalDisplay = displayGeometry(this)
        var rotationAttempted = false
        var primaryFailure: Throwable? = null
        try {
            openHost(imageSettings = ImageSettings(scalePercent = 100.0)).use { fixture ->
                val host = fixture.host
                // At 100%, expected JPEG dimensions are independently read platform pixels, with
                // no rounding/topology calculation borrowed from the Engine's output observations.
                val attempt = startCapture(host)
                val initialDisplay = displayGeometry(this)
                val initialJpeg = awaitJpeg(
                    host.port, "rotation-initial", "initial decoded full-display geometry",
                    details = { "expectedPlatform=$initialDisplay; actualPlatform=${displayGeometry(this)}" },
                ) { jpeg ->
                    dimensions(jpeg) == (initialDisplay.width to initialDisplay.height) && matchesTarget(jpeg, green = false)
                }
                saveJpegEvidence("rotation-initial", initialJpeg)
                lateinit var initialCreation: Any
                fixture.scenario.onActivity { initialCreation = it.creationToken }
                val submissions = host.systemConsentAttempts.toList()
                val reuses = host.reusedConsentAttempts.toList()
                MjpegMultipartConnection(host.port).use { stream ->
                    stream.awaitFrame("initial full-display multipart target") {
                        dimensions(it) == (initialDisplay.width to initialDisplay.height) && matchesTarget(it, green = false)
                    }
                    val nextRotation = (initialDisplay.rotation + 1) % 4
                    rotationAttempted = true
                    assertTrue(instrumentation.uiAutomation.setRotation(nextRotation), "Android rejected the real display rotation")
                    awaitHostCondition(host, "actual platform display geometry change (ignored rotation is not coverage)") {
                        val actual = displayGeometry(this)
                        actual.rotation == nextRotation && actual.width == initialDisplay.height && actual.height == initialDisplay.width &&
                                actual.width != initialDisplay.width
                    }
                    val rotatedDisplay = DisplayGeometry(initialDisplay.height, initialDisplay.width, nextRotation)
                    // A stretched pre-rotation frame would preserve all three proportional color samples.
                    compose.runOnUiThread { host.showGreenTarget.value = true }
                    val rotatedJpeg = awaitJpeg(
                        host.port, "rotation-changed", "rotated decoded JPEG geometry and fresh green target",
                        details = { "expectedPlatform=$rotatedDisplay; actualPlatform=${displayGeometry(this)}" },
                    ) { jpeg ->
                        dimensions(jpeg) == (rotatedDisplay.width to rotatedDisplay.height) && matchesTarget(jpeg, green = true)
                    }
                    stream.awaitFrame("fresh rotated green target on the original multipart connection") {
                        dimensions(it) == (rotatedDisplay.width to rotatedDisplay.height) && matchesTarget(it, green = true)
                    }
                    saveJpegEvidence("rotation-changed", rotatedJpeg)
                    fixture.scenario.onActivity {
                        assertNotSame(initialCreation, it.creationToken, "Actual display rotation must recreate the test Activity")
                    }
                    saveTextEvidence("rotation-activity-recreation", "ActivityScenario observed a new Activity instance after actual display rotation.\n")
                    assertEquals(attempt, runningModule(host)?.status?.captureAttempt)
                    // Observe red again before restoration so green is a new change in the restored orientation.
                    compose.runOnUiThread { host.showGreenTarget.value = false }
                    awaitJpeg(host.port, "rotation-red", "red target while still rotated") {
                        dimensions(it) == (rotatedDisplay.width to rotatedDisplay.height) && matchesTarget(it, green = false)
                    }
                    stream.awaitFrame("red target while still rotated") {
                        dimensions(it) == (rotatedDisplay.width to rotatedDisplay.height) && matchesTarget(it, green = false)
                    }
                    assertTrue(
                        instrumentation.uiAutomation.setRotation(initialDisplay.rotation),
                        "Android rejected restoration to the initial display rotation",
                    )
                    awaitHostCondition(host, "platform geometry restored") {
                        displayGeometry(this).let { it.width == initialDisplay.width && it.height == initialDisplay.height && it.rotation == initialDisplay.rotation }
                    }
                    compose.runOnUiThread { host.showGreenTarget.value = true }
                    val restoredJpeg = awaitJpeg(
                        host.port, "rotation-restored-green", "fresh decoded progress after restoring orientation",
                        details = { "expectedPlatform=$initialDisplay; actualPlatform=${displayGeometry(this)}" },
                    ) { jpeg ->
                        dimensions(jpeg) == (initialDisplay.width to initialDisplay.height) && matchesTarget(jpeg, green = true)
                    }
                    stream.awaitFrame("fresh restored target on the same multipart connection") {
                        dimensions(it) == (initialDisplay.width to initialDisplay.height) && matchesTarget(it, green = true)
                    }
                    saveJpegEvidence("rotation-restored-green", restoredJpeg)
                    assertEquals(attempt, runningModule(host)?.status?.captureAttempt)
                    assertEquals(submissions, host.systemConsentAttempts.toList())
                    assertEquals(reuses, host.reusedConsentAttempts.toList())
                    exitAndAssertResourcesReleased(host, stream, attempt.instanceId)
                }
            }
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            try {
                if (rotationAttempted) restoreRotationPolicy(this, originalAutoRotate, originalUserRotation, originalDisplay)
            } catch (restorationFailure: Throwable) {
                val failure = primaryFailure ?: throw restorationFailure
                failure.addSuppressed(restorationFailure)
            }
        }
    }

    private fun restoreRotationPolicy(
        support: DeviceCaptureDriver,
        originalAutoRotate: Int,
        originalUserRotation: Int,
        originalDisplay: DisplayGeometry,
    ) {
        val failures = mutableListOf<Throwable>()
        fun attempt(description: String, action: () -> Unit) {
            try {
                action()
            } catch (failure: Throwable) {
                failures += AssertionError("Rotation restoration: $description", failure)
            }
        }

        val resolver = support.context.contentResolver
        val automation = support.instrumentation.uiAutomation
        attempt("locked rotation checkpoint") {
            check(automation.setRotation(originalUserRotation))
            support.compose.waitUntil(15_000) {
                Settings.System.getInt(resolver, Settings.System.ACCELEROMETER_ROTATION) == 0 &&
                        Settings.System.getInt(resolver, Settings.System.USER_ROTATION) == originalUserRotation &&
                        displayGeometry(support).rotation == originalUserRotation
            }
        }
        if (originalAutoRotate != 0) {
            attempt("restore automatic rotation") {
                check(automation.setRotation(UiAutomation.ROTATION_UNFREEZE))
            }
        }
        // Freeze/thaw updates are asynchronous in WindowManager. Preserve the saved user value
        // even if thaw used an older cached value; do not mutate the per-posture auto-rotate policy.
        attempt("restore saved user rotation value") {
            val command = "settings put --user current system ${Settings.System.USER_ROTATION} $originalUserRotation"
            ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { input ->
                check(input.bufferedReader().readText().isBlank()) { "User rotation restoration returned output" }
            }
        }
        var finalSnapshot = "Final policy snapshot unavailable"
        attempt("verify saved policy and original display geometry together") {
            support.compose.waitUntil(15_000) {
                val actualAutoRotate = Settings.System.getInt(resolver, Settings.System.ACCELEROMETER_ROTATION)
                val actualUserRotation = Settings.System.getInt(resolver, Settings.System.USER_ROTATION)
                val actualDisplay = displayGeometry(support)
                finalSnapshot = "actualAutoRotate=$actualAutoRotate; actualUserRotation=$actualUserRotation; actualDisplay=$actualDisplay"
                actualAutoRotate == originalAutoRotate && actualUserRotation == originalUserRotation && actualDisplay == originalDisplay
            }
        }
        attempt("save restoration evidence") {
            support.saveTextEvidence(
                "rotation-restoration",
                buildString {
                    appendLine("expectedAutoRotate=$originalAutoRotate; expectedUserRotation=$originalUserRotation; expectedDisplay=$originalDisplay")
                    appendLine(finalSnapshot)
                    appendLine("restorationFailures=${failures.map { it.message }}")
                },
            )
        }
        if (failures.isNotEmpty()) {
            val failure = failures.first()
            failures.drop(1).forEach(failure::addSuppressed)
            throw failure
        }
    }

    private data class DisplayGeometry(val width: Int, val height: Int, val rotation: Int)

    @Suppress("DEPRECATION")
    private fun displayGeometry(support: DeviceCaptureDriver): DisplayGeometry {
        val display = checkNotNull(support.context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY))
        check(display.isValid)
        val size = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val window = support.context.createDisplayContext(display).createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION, null)
            val bounds = checkNotNull(window.getSystemService(WindowManager::class.java)).maximumWindowMetrics.bounds
            Point(bounds.width(), bounds.height())
        } else {
            Point().also(display::getRealSize)
        }
        check(size.x > 0 && size.y > 0)
        return DisplayGeometry(size.x, size.y, display.rotation)
    }

    private fun dimensions(bytes: ByteArray): Pair<Int, Int>? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        return if (bounds.outWidth > 0 && bounds.outHeight > 0) bounds.outWidth to bounds.outHeight else null
    }
}
