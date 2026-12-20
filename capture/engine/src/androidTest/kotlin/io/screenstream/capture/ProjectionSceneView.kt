package io.screenstream.capture

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import android.view.View
import android.view.WindowInsets

internal data class PixelRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

internal data class SceneInsets(val left: Int, val top: Int, val right: Int, val bottom: Int)

internal data class ProjectionDisplay(val width: Int, val height: Int, val density: Int, val rotation: Int)

internal data class ScenePatch(
    val rect: PixelRect,
    val color: Int,
    val row: Int,
    val column: Int,
    val isEpochMarker: Boolean,
) {
    val label: String get() = (if (isEpochMarker) "epoch" else "base") + "-r$row-c$column"
}

/** The resize preflight uses the same tile layout as the View, before any device setting changes. */
internal fun scenePanel(width: Int, height: Int, insets: SceneInsets): PixelRect {
    val marginX = width / 20
    val marginY = height / 20
    return PixelRect(insets.left + marginX, insets.top + marginY, width - insets.right - marginX, height - insets.bottom - marginY)
}

internal inline fun forEachSceneTile(
    panel: PixelRect,
    visit: (row: Int, column: Int, tile: PixelRect, base: PixelRect, marker: PixelRect) -> Unit,
) {
    for (row in 0 until 3) {
        for (column in 0 until 4) {
            val tile = PixelRect(
                panel.left + panel.width * column / 4, panel.top + panel.height * row / 3,
                panel.left + panel.width * (column + 1) / 4, panel.top + panel.height * (row + 1) / 3,
            )
            val left = tile.left + tile.width / 4
            val right = tile.right - tile.width / 4
            val base = PixelRect(left, tile.top + tile.height / 8, right, tile.top + tile.height * 3 / 8)
            val marker = PixelRect(left, tile.top + tile.height * 5 / 8, right, tile.top + tile.height * 7 / 8)
            visit(row, column, tile, base, marker)
        }
    }
}

internal data class ProjectionScene(
    val runId: String,
    val epoch: Int,
    val generation: Long,
    val activityIdentity: Int,
    val display: ProjectionDisplay,
    val view: PixelRect,
    val insets: SceneInsets,
    val patches: List<ScenePatch>,
)

private object ProjectionPattern {
    val colors: List<Int> = listOf(
        0xFFE02020.toInt(), 0xFFB34D26.toInt(), 0xFF20B0C0.toInt(), 0xFF20C040.toInt(),
        0xFFC020C0.toInt(), 0xFF404040.toInt(), 0xFF808080.toInt(), 0xFFD0D0D0.toInt(),
        0xFF2040E0.toInt(), 0xFF7030B0.toInt(), 0xFF26994D.toInt(), 0xFFE0C020.toInt(),
    )
    private val epochColors = listOf(
        0xFFE02020.toInt(), 0xFF20C040.toInt(), 0xFF2040E0.toInt(), 0xFFE0C020.toInt(),
        0xFFC020C0.toInt(), 0xFF20B0C0.toInt(), 0xFFD0D0D0.toInt(), 0xFF404040.toInt(),
    )

    fun epochColor(epoch: Int, tile: Int, runSeed: Long): Int =
        epochColors[((runSeed ushr (tile * 3)).toInt() + epoch - 1) and 7]
}

internal class ProjectionSceneView(
    context: Context,
    private val run: ProjectionTestRun,
    private val taskScene: Boolean = false,
) : View(context) {
    private val paint = Paint().apply { isAntiAlias = false; isDither = false }

    override fun onDraw(canvas: Canvas) {
        try {
            super.onDraw(canvas)
            if (width == 0 || height == 0) return
            val scene = drawScene(canvas)
            if (taskScene) run.lastDrawnTaskScene = scene else run.lastDrawnScene = scene
            run.signal()
        } catch (failure: Exception) {
            // A bad layout during a display change must reach the fixture that owns restoration.
            run.recordHostFailure(failure)
        }
    }

    private fun drawScene(canvas: Canvas): ProjectionScene {
        canvas.drawColor(Color.rgb(24, 24, 24))
        val location = IntArray(2)
        getLocationOnScreen(location)
        val viewRect = PixelRect(location[0], location[1], location[0] + width, location[1] + height)
        val edge = currentInsets()
        val panel = scenePanel(width, height, edge)
        check(panel.width > 0 && panel.height > 0)
        val epoch = run.requestedSceneEpoch
        val markerSeed = if (taskScene) run.markerSeed.inv() else run.markerSeed
        val patches = ArrayList<ScenePatch>()
        fun screen(rect: PixelRect): PixelRect = PixelRect(
            rect.left + location[0], rect.top + location[1], rect.right + location[0], rect.bottom + location[1],
        )
        forEachSceneTile(panel) { row, column, tile, base, marker ->
            val tileIndex = row * 4 + column
            val palette = ProjectionPattern.colors
            val color = palette[if (taskScene) palette.lastIndex - tileIndex else tileIndex]
            val epochColor = ProjectionPattern.epochColor(epoch, tileIndex, markerSeed)
            draw(canvas, tile, color)
            draw(canvas, marker, epochColor)
            patches += ScenePatch(screen(base), color, row, column, isEpochMarker = false)
            patches += ScenePatch(screen(marker), epochColor, row, column, isEpochMarker = true)
        }
        val measured = readProjectionDisplay(context)
        return ProjectionScene(
            run.id, epoch, run.drawGeneration.incrementAndGet(),
            System.identityHashCode(context), measured, viewRect, edge, patches
        )
    }

    internal fun matchesCurrentLayout(scene: ProjectionScene): Boolean {
        val location = IntArray(2)
        getLocationOnScreen(location)
        val currentView = PixelRect(location[0], location[1], location[0] + width, location[1] + height)
        return scene.view == currentView && scene.insets == currentInsets()
    }

    private fun currentInsets(): SceneInsets {
        val rootInsets = rootWindowInsets
        return if (Build.VERSION.SDK_INT >= 30 && rootInsets != null) {
            val inset = rootInsets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            SceneInsets(inset.left, inset.top, inset.right, inset.bottom)
        } else {
            @Suppress("DEPRECATION")
            SceneInsets(
                rootInsets?.systemWindowInsetLeft ?: 0, rootInsets?.systemWindowInsetTop ?: 0,
                rootInsets?.systemWindowInsetRight ?: 0, rootInsets?.systemWindowInsetBottom ?: 0
            )
        }
    }

    private fun draw(canvas: Canvas, rect: PixelRect, color: Int) {
        paint.color = color
        canvas.drawRect(rect.left.toFloat(), rect.top.toFloat(), rect.right.toFloat(), rect.bottom.toFloat(), paint)
    }
}

@Suppress("DEPRECATION")
internal fun readProjectionDisplay(context: Context): ProjectionDisplay {
    val display = checkNotNull(context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY))
    check(display.isValid)
    val point = Point()
    display.getRealSize(point)
    return ProjectionDisplay(point.x, point.y, context.resources.configuration.densityDpi, display.rotation)
}
