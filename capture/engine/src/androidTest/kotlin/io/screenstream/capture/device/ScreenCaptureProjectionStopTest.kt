package io.screenstream.capture.device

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
import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.ScreenCaptureSession
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStopReason
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith
import java.util.UUID
import kotlin.test.Test

@RunWith(AndroidJUnit4::class)
internal class ScreenCaptureProjectionStopTest {
    // Verification: SES-09
    // Verification: SES-08
    @Test
    fun systemUiStopEndsSessionAsProjectionStopped() {
        assumeTrue("The legacy SystemUI stop history requires API 29–33", Build.VERSION.SDK_INT in 29..33)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.context
        val device = UiDevice.getInstance(instrumentation)
        ProjectionCaptureFixture.history("system-ui-stop", listOf("before-stop"), ProjectionCaptureFixture.Shutdown.External) {
            start()
            checkpoint("before-stop")
            val applied = checkNotNull(lastOutputInfo)
            captureSession.verifyNotTerminalBeforeCastTap()
            val projection = device.projectionDump()
            captureSession.verifyNotTerminalBeforeCastTap()
            if (!context.hasActiveProjection(projection)) {
                device.notExecuted(context, "SystemUI stop", "Cannot identify the active test projection", projection)
            }
            try {
                if (!device.openQuickSettings()) {
                    captureSession.verifyNotTerminalBeforeCastTap()
                    device.notExecuted(context, "SystemUI stop", "Quick Settings did not open", projection)
                }
                val tile = device.findCastTile(context)
                captureSession.verifyNotTerminalBeforeCastTap()
                if (tile == null) {
                    device.notExecuted(context, "SystemUI stop", "No unique enabled Cast tile in Quick Settings", device.projectionDump())
                }
                tile.click()
                var terminal = captureSession.awaitTerminalState()
                if (terminal == null) {
                    val afterTap = device.projectionDump()
                    terminal = captureSession.state.value.takeIf { it.isTerminal() }
                    if (terminal == null && context.hasActiveProjection(afterTap)) {
                        device.notExecuted(context, "SystemUI stop", "Cast tap left the test projection active", afterTap)
                    }
                    device.saveStopEvidence(context, "system-ui-stop-timeout", afterTap)
                    terminal = captureSession.state.value.takeIf { it.isTerminal() }
                }
                verifySystemStop(terminal, applied)
            } finally {
                if (device.currentPackageName == SYSTEM_UI) device.pressBack()
            }
        }
    }

    // Verification: SES-09
    // Verification: SES-08
    @Test
    fun screenLockEndsSessionAsProjectionStopped() {
        assumeTrue("The screen-lock stop history requires API 35+", Build.VERSION.SDK_INT >= 35)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.context
        val device = UiDevice.getInstance(instrumentation)
        val keyguard = checkNotNull(context.getSystemService(KeyguardManager::class.java))
        ProjectionCaptureFixture.history("screen-lock-stop", listOf("before-stop"), ProjectionCaptureFixture.Shutdown.External) {
            start()
            checkpoint("before-stop")
            val applied = checkNotNull(lastOutputInfo)
            var failure: Throwable? = null
            try {
                try {
                    device.sleep()
                } catch (unavailable: RemoteException) {
                    device.notExecuted(context, "screen lock", "Could not put the display to sleep: $unavailable", device.projectionDump())
                }
                if (device.wait(Condition<UiDevice, Boolean> { keyguard.isKeyguardLocked }, UI_WAIT_MS) != true) {
                    device.notExecuted(context, "screen lock", "Keyguard did not lock", device.projectionDump())
                }
                val terminal = captureSession.awaitTerminalState()
                if (terminal == null) {
                    val projection = device.projectionDump()
                    if (context.hasActiveProjection(projection)) {
                        device.notExecuted(context, "screen lock", "The test projection remained active after locking", projection)
                    }
                    evidenceText("screen-lock-timeout", projection)
                }
                verifySystemStop(terminal, applied)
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

    private suspend fun ProjectionCaptureFixture.verifySystemStop(terminal: ScreenCaptureState?, applied: CaptureOutputInfo) {
        check(terminal is ScreenCaptureState.Stopped && terminal.reason == ScreenCaptureStopReason.ProjectionStopped &&
                terminal.lastOutputInfo == applied) {
            "Expected ProjectionStopped with applied output $applied after the system action, got ${terminal ?: captureSession.state.value}"
        }
        check(withTimeoutOrNull(STOP_WAIT_MS) { captureSession.stop(); true } == true) {
            "Shared projection stop result did not complete"
        }
        verifyEncoderClose()
        evidenceText("system-stop", "state=$terminal\nstop() returned normally\n${encoderLog()}\n")
    }

    private fun UiDevice.notExecuted(context: Context, stage: String, reason: String, projection: String): Nothing {
        saveStopEvidence(context, "system-stop-not-executed", "$stage: $reason\n$projection")
        assumeTrue("$stage not executed: $reason", false)
        error("Unreachable after a failed assumption")
    }

    private fun UiDevice.saveStopEvidence(context: Context, name: String, receipt: String) {
        val evidence = ProjectionEvidence(context, this, UUID.randomUUID().toString())
        val hierarchyError = try {
            evidence.ui("$name-ui")
            ""
        } catch (failure: Exception) {
            "\nUI hierarchy export failed: $failure\n"
        }
        evidence.text(name, receipt + hierarchyError)
    }

    private suspend fun ScreenCaptureSession.awaitTerminalState(): ScreenCaptureState? =
        withTimeoutOrNull(STOP_WAIT_MS) { state.first { it.isTerminal() } }

    private fun ScreenCaptureSession.verifyNotTerminalBeforeCastTap() {
        val beforeTap = state.value
        check(!beforeTap.isTerminal()) { "Session ended before the Cast tile was tapped: $beforeTap" }
    }

    private fun ScreenCaptureState.isTerminal(): Boolean = this is ScreenCaptureState.Stopped || this is ScreenCaptureState.Failed

    private fun UiDevice.findCastTile(context: Context): UiObject2? {
        val resources = context.packageManager.getResourcesForApplication(SYSTEM_UI)
        val labelId = resources.getIdentifier("quick_settings_cast_title", "string", SYSTEM_UI)
        if (labelId == 0) return null
        val label = resources.getString(labelId)
        val description = By.pkg(SYSTEM_UI).descStartsWith(label).clickable(true).enabled(true)
        val tileLabel = By.pkg(SYSTEM_UI).hasDescendant(By.text(label)).clickable(true).enabled(true)
        val panel = By.res(SYSTEM_UI, "quick_settings_panel")
        val deadline = SystemClock.uptimeMillis() + CAST_SEARCH_MS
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
