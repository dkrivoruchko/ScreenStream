package io.screenstream.capture

import android.app.UiAutomation
import android.content.Context
import android.os.ParcelFileDescriptor
import android.provider.Settings
import androidx.test.uiautomator.UiDevice

internal data class RotationPolicy(val autoRotate: Int, val userRotation: Int)

internal fun Context.readRotationPolicy(): RotationPolicy = RotationPolicy(
    Settings.System.getInt(contentResolver, Settings.System.ACCELEROMETER_ROTATION),
    Settings.System.getInt(contentResolver, Settings.System.USER_ROTATION),
)

/** Owns default-display rotation and saved platform policy. The fixture qualifies the resulting host layout and image. */
internal class ProjectionRotationControl(
    private val context: Context,
    private val automation: UiAutomation,
    private val device: UiDevice,
) {
    val originalPolicy: RotationPolicy = readRotationPolicy()
    var rotationChangeAttempted: Boolean = false
        private set
    var baseline: ProjectionDisplay? = null
        private set

    fun readRotationPolicy(): RotationPolicy = context.readRotationPolicy()

    fun deviceDisplayMatches(width: Int, height: Int, rotation: Int): Boolean =
        (device.displayWidth == width) && (device.displayHeight == height) && (device.displayRotation == rotation)

    fun rememberBaseline(display: ProjectionDisplay) {
        check(timedCommand("echo ready").trim() == "ready") { "Rotation restoration requires shell timeout support" }
        baseline = display
    }

    fun rotateTo(rotation: Int) {
        // Mark before the call so cleanup restores the policy even if a failed call had an effect.
        rotationChangeAttempted = true
        check(automation.setRotation(rotation)) { "Android rejected actual display rotation" }
    }

    fun lockToSavedUserRotation() {
        check(automation.setRotation(originalPolicy.userRotation))
    }

    fun lockedUserRotationMatches(): Boolean {
        val (displayWidth, displayHeight, _, displayRotation) = checkNotNull(baseline)
        val sameAxes = originalPolicy.userRotation % 2 == displayRotation % 2
        val width = if (sameAxes) displayWidth else displayHeight
        val height = if (sameAxes) displayHeight else displayWidth
        return readRotationPolicy() == RotationPolicy(0, originalPolicy.userRotation) && deviceDisplayMatches(width, height, originalPolicy.userRotation)
    }

    fun restoreAutomaticPolicy() {
        check(automation.setRotation(UiAutomation.ROTATION_UNFREEZE))
    }

    fun restoreSavedUserRotationValue() {
        // Freeze and thaw update asynchronously. Restore the saved USER_ROTATION value separately from the lock policy.
        val command = "settings put --user current system ${Settings.System.USER_ROTATION} ${originalPolicy.userRotation}"
        check(timedCommand(command).isBlank()) { "Saved user rotation restoration returned output" }
    }

    private fun timedCommand(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("timeout -k 1s 5s $command")).use { input ->
            input.bufferedReader().readText()
        }

    fun originalStateMatches(): Boolean {
        val display = checkNotNull(baseline)
        return readRotationPolicy() == originalPolicy && deviceDisplayMatches(display.width, display.height, display.rotation)
    }

    fun controllerFacts(): String = "controller=${device.displayWidth}x${device.displayHeight} rotation=${device.displayRotation}"
}
