package io.screenstream.capture.device

import android.app.UiAutomation
import android.content.Context
import android.os.ParcelFileDescriptor
import android.provider.Settings
import androidx.test.uiautomator.UiDevice

/** Owns default-display rotation and saved platform policy. The fixture qualifies the resulting host layout and image. */
internal class ProjectionRotationControl(
    private val context: Context,
    private val automation: UiAutomation,
    private val device: UiDevice,
) {
    val originalPolicy: Pair<Int, Int> = readRotationPolicy()
    var rotationChangeAttempted: Boolean = false
        private set
    var baseline: ProjectionDisplay? = null
        private set

    fun readRotationPolicy(): Pair<Int, Int> =
        Settings.System.getInt(context.contentResolver, Settings.System.ACCELEROMETER_ROTATION) to
                Settings.System.getInt(context.contentResolver, Settings.System.USER_ROTATION)

    fun deviceDisplayMatches(width: Int, height: Int, rotation: Int): Boolean =
        (device.displayWidth == width) && (device.displayHeight == height) && (device.displayRotation == rotation)

    fun rememberBaseline(display: ProjectionDisplay) {
        baseline = display
    }

    fun rotateTo(rotation: Int) {
        // Mark before the call so cleanup restores the policy even if a failed call had an effect.
        rotationChangeAttempted = true
        check(automation.setRotation(rotation)) { "Android rejected actual display rotation" }
    }

    fun lockToSavedUserRotation() {
        check(automation.setRotation(originalPolicy.second))
    }

    fun lockedUserRotationMatches(): Boolean {
        val (displayWidth, displayHeight, _, displayRotation) = checkNotNull(baseline)
        val sameAxes = originalPolicy.second % 2 == displayRotation % 2
        val width = if (sameAxes) displayWidth else displayHeight
        val height = if (sameAxes) displayHeight else displayWidth
        return readRotationPolicy() == (0 to originalPolicy.second) && deviceDisplayMatches(width, height, originalPolicy.second)
    }

    fun restoreAutomaticPolicy() {
        check(automation.setRotation(UiAutomation.ROTATION_UNFREEZE))
    }

    fun restoreSavedUserRotationValue() {
        // Freeze and thaw update asynchronously. Restore the saved USER_ROTATION value separately from the lock policy.
        val command = "settings put --user current system ${Settings.System.USER_ROTATION} ${originalPolicy.second}"
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { input ->
            check(input.bufferedReader().readText().isBlank()) { "Saved user rotation restoration returned output" }
        }
    }

    fun originalStateMatches(): Boolean {
        val display = checkNotNull(baseline)
        return readRotationPolicy() == originalPolicy && deviceDisplayMatches(display.width, display.height, display.rotation)
    }

    fun controllerFacts(): String = "controller=${device.displayWidth}x${device.displayHeight} rotation=${device.displayRotation}"
}
