package io.screenstream.capture

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.os.RemoteException
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith
import kotlin.test.Test

@RunWith(AndroidJUnit4::class)
internal class ProjectionSystemStopTest {
    @Test
    fun castTileStopsProjectionWithoutOwnerRequest() {
        assumeTrue("The legacy SystemUI stop history requires API 29–33", Build.VERSION.SDK_INT in 29..33)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.context
        val device = UiDevice.getInstance(instrumentation)
        ProjectionCaptureFixture.history("system-ui-stop", listOf("before-stop"), ProjectionCaptureFixture.Shutdown.External) {
            start()
            checkpoint("before-stop")
            val applied = requireActiveOutput()
            val projection = device.projectionDump()
            checkCaptureHealth()
            if (!context.hasActiveProjection(projection)) {
                skipUnqualifiedStop("SystemUI stop", "Cannot identify the active test projection", projection)
            }
            if (!openCastQuickSettings()) {
                checkCaptureHealth()
                skipUnqualifiedStop("SystemUI stop", "Quick Settings did not open", projection)
            }
            val tile = device.findCastTile(context)
            checkCaptureHealth()
            if (tile == null) {
                skipUnqualifiedStop("SystemUI stop", "No unique enabled Cast tile in Quick Settings", device.projectionDump())
            }
            check(requireActiveOutput() == applied)
            tile.click()
            awaitSystemStop(device, context, applied, "Cast tap", acceptTerminalDuringDiagnostics = true)
        }
    }

    @Test
    fun screenLockStopsProjectionWithoutOwnerRequest() {
        assumeTrue("The screen-lock stop history requires API 35+", Build.VERSION.SDK_INT >= 35)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.context
        val device = UiDevice.getInstance(instrumentation)
        val keyguard = checkNotNull(context.getSystemService(KeyguardManager::class.java))
        assumeTrue("Screen-lock stop skipped because the keyguard is secure", !keyguard.isKeyguardSecure)
        ProjectionCaptureFixture.history("screen-lock-stop", listOf("before-stop"), ProjectionCaptureFixture.Shutdown.External) {
            start()
            checkpoint("before-stop")
            val applied = requireActiveOutput()
            var failure: Throwable? = null
            checkCaptureHealth()
            try {
                try {
                    // This UiDevice operation sends the device to sleep to exercise keyguard auto-stop.
                    device.sleep()
                } catch (unavailable: RemoteException) {
                    skipUnqualifiedStop("screen lock", "Could not put the display to sleep: $unavailable", device.projectionDump())
                }
                if (device.wait(Condition<UiDevice, Boolean> { keyguard.isKeyguardLocked }, UI_WAIT_MS) != true) {
                    skipUnqualifiedStop("screen lock", "Keyguard did not lock", device.projectionDump())
                }
                awaitSystemStop(device, context, applied, "Screen lock", acceptTerminalDuringDiagnostics = false)
            } catch (thrown: Throwable) {
                failure = thrown
                throw thrown
            } finally {
                try {
                    device.wakeUp()
                    if (keyguard.isKeyguardLocked) device.executeShellCommand("timeout -k 1s 5s wm dismiss-keyguard")
                    check(device.wait(Condition<UiDevice, Boolean> { it.isScreenOn && !keyguard.isKeyguardLocked }, UI_WAIT_MS) == true) {
                        "Screen-lock cleanup did not restore an awake, unlocked device"
                    }
                } catch (cleanup: Throwable) {
                    val primary = failure
                    if (primary == null) throw cleanup
                    if (primary !== cleanup) {
                        if (primary is org.junit.AssumptionViolatedException) {
                            cleanup.addSuppressed(primary)
                            throw cleanup
                        }
                        primary.addSuppressed(cleanup)
                    }
                }
            }
        }
    }

    private fun ProjectionCaptureFixture.requireActiveOutput(): CaptureOutputInfo {
        checkCaptureHealth()
        val current = captureSession.state.value
        check(current is ScreenCaptureState.Active && lastCheckpointExpectation().matches(current.outputInfo)) {
            "Expected the qualified pre-stop output to remain active, got $current"
        }
        return current.outputInfo
    }

    private suspend fun ProjectionCaptureFixture.awaitSystemStop(
        device: UiDevice,
        context: Context,
        applied: CaptureOutputInfo,
        action: String,
        acceptTerminalDuringDiagnostics: Boolean,
    ) {
        val state = captureSession.state
        val terminal = withTimeoutOrNull(STOP_WAIT_MS) {
            state.first { it is ScreenCaptureState.Terminal } as ScreenCaptureState.Terminal
        }
        if (terminal != null) {
            verifySystemStop(terminal, applied)
            return
        }

        // A timeout alone cannot establish that the system action was unavailable.
        val dump = device.projectionDump()
        saveStopEvidence("system-stop-timeout", "$action\n$dump")
        checkHostHealth()
        val afterDiagnostics = state.value as? ScreenCaptureState.Terminal
        if (afterDiagnostics == null && context.hasActiveProjection(dump)) {
            assumeTrue("$action did not stop the active test projection", false)
        }
        // The Cast history also qualifies a terminal state that arrived while the shade was being diagnosed.
        if (afterDiagnostics == null || !acceptTerminalDuringDiagnostics) {
            throw AssertionError("$action timed out waiting for a terminal state, now ${state.value}")
        }
        verifySystemStop(afterDiagnostics, applied)
    }

    private fun ProjectionCaptureFixture.skipUnqualifiedStop(stage: String, reason: String, projection: String): Nothing {
        saveStopEvidence("system-stop-not-executed", "$stage: $reason\n$projection")
        checkHostHealth()
        assumeTrue("$stage not executed: $reason", false)
        error("Unreachable after a failed assumption")
    }

    private fun UiDevice.findCastTile(context: Context): UiObject2? {
        val resources = context.packageManager.getResourcesForApplication(SYSTEM_UI)
        val labelId = resources.getIdentifier("quick_settings_cast_title", "string", SYSTEM_UI)
        if (labelId == 0) return null
        val label = resources.getString(labelId)
        val description = By.pkg(SYSTEM_UI).descStartsWith(label).clickable(true).enabled(true)
        val tileLabel = By.pkg(SYSTEM_UI).hasDescendant(By.text(label)).clickable(true).enabled(true)
        val panel = By.res(SYSTEM_UI, "quick_settings_panel")
        val deadline = SystemClock.uptimeMillis() + CAST_SEARCH_MS
        // Android 12L can accept openQuickSettings() but leave only the compact notification shade.
        // Expand once only when that shade is visible and the Cast tile isn't already available.
        val ready = wait(Condition<UiDevice, Boolean> { device ->
            device.hasObject(panel) || device.findCastPager(panel) != null ||
                    device.castTileOnCurrentPage(panel, description, tileLabel) != null
        }, TILE_WAIT_MS)
        if (ready != true && hasObject(By.res(SYSTEM_UI, "quick_qs_panel")) && !hasObject(panel) && findCastPager(panel) == null) {
            executeShellCommand("timeout -k 1s 5s cmd statusbar expand-settings")
        }
        // Search both ways in case the shade opens on a retained page or uses RTL layout.
        for (forward in listOf(true, false)) {
            for (page in 0 until CAST_PAGES) {
                val remaining = deadline - SystemClock.uptimeMillis()
                if (remaining <= 0) return null
                val tile = wait(Condition<UiDevice, UiObject2> { device ->
                    device.castTileOnCurrentPage(panel, description, tileLabel)
                }, minOf(remaining, TILE_WAIT_MS))
                if (tile != null) return tile
                if (page == CAST_PAGES - 1 || SystemClock.uptimeMillis() >= deadline || !moveCastPage(panel, forward)) break
            }
        }
        return null
    }

    private fun UiDevice.castTileOnCurrentPage(panel: BySelector, description: BySelector, label: BySelector): UiObject2? {
        return try {
            val scope = findCastPager(panel) ?: findObject(panel)
            val described = scope?.findObjects(description) ?: findObjects(description)
            if (described.isNotEmpty()) described.singleOrNull() else scope?.findObjects(label)?.singleOrNull()
        } catch (_: StaleObjectException) {
            // Read the current viewport again after the page settles.
            null
        }
    }

    private fun UiDevice.findCastPager(panel: BySelector): UiObject2? = findObject(By.res(SYSTEM_UI, "qs_pager"))
        ?: findObject(By.clazz("androidx.viewpager.widget.ViewPager").hasAncestor(panel))

    private fun UiDevice.moveCastPage(panel: BySelector, forward: Boolean): Boolean {
        val pager = findCastPager(panel)
        if (pager != null) {
            val action = if (forward) AccessibilityAction.ACTION_SCROLL_FORWARD else AccessibilityAction.ACTION_SCROLL_BACKWARD
            return try {
                pager.accessibilityNodeInfo.performAction(action.id)
            } catch (_: StaleObjectException) {
                true // The next lookup resolves the new viewport.
            }
        }

        // Some legacy shades omit the pager from the accessibility tree.
        val expanded = findObject(panel) ?: return false
        expanded.swipe(if (forward) Direction.LEFT else Direction.RIGHT, 0.75f)
        return true
    }

    private fun Context.hasActiveProjection(dump: String): Boolean {
        val owner = "($packageName, uid=${applicationInfo.uid}): TYPE_SCREEN_CAPTURE"
        return dump.lineSequence().any { it.trim() == owner }
    }

    private fun UiDevice.projectionDump(): String = try {
        executeShellCommand("dumpsys -t 5 media_projection")
    } catch (failure: java.io.IOException) {
        "Could not read media_projection: $failure"
    }

    private companion object {
        const val SYSTEM_UI = "com.android.systemui"
        const val UI_WAIT_MS = 5_000L
        const val STOP_WAIT_MS = 15_000L
        const val TILE_WAIT_MS = 2_000L
        const val CAST_SEARCH_MS = 20_000L
        const val CAST_PAGES = 8
    }
}
