package io.screenstream.capture

import android.Manifest
import android.app.UiAutomation
import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.ParcelFileDescriptor

internal data class DisplaySize(val width: Int, val height: Int) {
    init {
        require((width > 0) && (height > 0))
    }

    fun atRotation(rotation: Int): DisplaySize = if (rotation % 2 == 0) this else DisplaySize(height, width)

    override fun toString(): String = "${width}x$height"
}

/** Holds WindowManager's reported physical size and optional logical override. */
internal data class DisplaySizeState(val physical: DisplaySize, val overrideSize: DisplaySize?) {
    val effective: DisplaySize get() = overrideSize ?: physical

    fun aspectChangingShrink(): DisplaySize? {
        val width = minOf(physical.width, effective.width)
        val height = minOf(physical.height, effective.height)
        // Below 200px WindowManager can clamp the command. The image oracle checks tile coverage separately.
        return sequenceOf((4L * width / 9) to (2L * height / 5), (2L * width / 5) to (4L * height / 9))
            .map { (w, h) -> (w.toInt() and -2) to (h.toInt() and -2) }
            .filter { (w, h) -> w >= 200 && h >= 200 }
            .map { (w, h) -> DisplaySize(w, h) }
            .firstOrNull { candidate ->
                candidate.width.compareTo(candidate.height) == effective.width.compareTo(effective.height) &&
                        candidate.width.toLong() * effective.height != effective.width.toLong() * candidate.height
            }
    }
}

internal data class DisplayDensityState(val physical: Int, val overrideDensity: Int?) {
    val effective: Int get() = overrideDensity ?: physical
}

internal data class DisplaySizeEnvironment(
    val size: DisplaySizeState,
    val density: DisplayDensityState,
    val rotationPolicy: RotationPolicy,
    val configuredNight: Int,
    val appliedNight: Int,
)

/** Only missing shell permission and unqualified wm output are environmental exclusions before mutation. */
internal class UnqualifiedDisplaySize(message: String) : Exception(message)

/** Changes only the default display's forced size and retains the original override for cleanup. */
internal class ProjectionDisplaySizeControl(private val context: Context, private val automation: UiAutomation) {
    val receipts: MutableList<String> = ArrayList()
    val original: DisplaySizeEnvironment by lazy { readEnvironment() }
    var sizeChangeAttempted: Boolean = false
        private set

    fun checkShellPermission() {
        val permission = Manifest.permission.WRITE_SECURE_SETTINGS
        if (context.packageManager.checkPermission(permission, "com.android.shell") != PackageManager.PERMISSION_GRANTED) {
            throw UnqualifiedDisplaySize("The shell package lacks $permission for forced display size")
        }
    }

    fun readEnvironment(): DisplaySizeEnvironment = DisplaySizeEnvironment(
        readSize(),
        readDensity(),
        context.readRotationPolicy(),
        checkNotNull(context.getSystemService(UiModeManager::class.java)).nightMode,
        context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK,
    )

    fun setDisplaySizeOverride(size: DisplaySize) {
        sizeChangeAttempted = true // Mark first: treat a failed or ambiguous command as possibly applied.
        check(shell("wm size $size").isBlank()) { "Display size setter returned unexpected output" }
    }

    /** Restores the saved default-display size override or resets it if the original size had no override. */
    fun restoreExact() {
        if (!sizeChangeAttempted) return
        val command = original.size.overrideSize?.let { "wm size $it" } ?: "wm size reset"
        check(shell(command).isBlank()) { "Display size restoration returned unexpected output" }
    }

    private fun readSize(): DisplaySizeState {
        val lines = qualifiedLines("wm size")
        fun parse(line: String, prefix: String): DisplaySize {
            val match = Regex("$prefix: ([1-9][0-9]*)x([1-9][0-9]*)").matchEntire(line)
                ?: throw UnqualifiedDisplaySize("Unqualified display-size line: $line")
            return DisplaySize(number(match.groupValues[1]), number(match.groupValues[2]))
        }

        val physical = parse(lines[0], "Physical size")
        val overrideSize = lines.getOrNull(1)?.let { parse(it, "Override size") }
        if (overrideSize == physical) throw UnqualifiedDisplaySize("Inconsistent override equal to physical size")
        return DisplaySizeState(physical, overrideSize)
    }

    private fun readDensity(): DisplayDensityState {
        val lines = qualifiedLines("wm density")
        fun parse(line: String, prefix: String): Int {
            val match = Regex("$prefix: ([1-9][0-9]*)").matchEntire(line)
                ?: throw UnqualifiedDisplaySize("Unqualified display-density line: $line")
            return number(match.groupValues[1])
        }

        val physical = parse(lines[0], "Physical density")
        val overrideDensity = lines.getOrNull(1)?.let { parse(it, "Override density") }
        if (overrideDensity == physical) throw UnqualifiedDisplaySize("Inconsistent override equal to physical density")
        return DisplayDensityState(physical, overrideDensity)
    }

    private fun qualifiedLines(command: String): List<String> {
        val lines = shell(command).lineSequence().filter { it.isNotBlank() }.toList()
        if (lines.size !in 1..2) throw UnqualifiedDisplaySize("Unqualified $command response: $lines")
        return lines
    }

    private fun number(value: String): Int =
        value.toIntOrNull() ?: throw UnqualifiedDisplaySize("Out-of-range wm number: $value")

    private fun shell(command: String): String {
        receipts += "$command entered"
        val result = ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("timeout -k 1s 5s $command")).use { input ->
            input.bufferedReader().readText()
        }
        receipts += "$command\n$result"
        return result
    }
}
