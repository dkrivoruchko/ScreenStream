package io.screenstream.capture

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Process
import androidx.test.uiautomator.ResultsReporter
import androidx.test.uiautomator.UiDevice
import io.screenstream.capture.sink.RecordedProjectionFrame
import java.io.File
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Exports stage receipts and failure artifacts independently of the pixel verdict. */
internal class ProjectionEvidence(private val context: Context, private val device: UiDevice, private val runId: String) {
    val directory: File = File(context.cacheDir, "engine-projection-evidence/$runId").apply { check(mkdirs()) }
    private val reporter = ResultsReporter("Engine projection $runId")

    fun failedFrame(name: String, frame: RecordedProjectionFrame) {
        val size = frame.outputInfo.finalImageSize
        val bitmap = Bitmap.createBitmap(size.widthPx, size.heightPx, Bitmap.Config.ARGB_8888)
        try {
            val row = IntArray(size.widthPx)
            var offset = 0
            for (y in 0 until size.heightPx) {
                for (x in row.indices) {
                    row[x] = ProjectionImageOracle.pixel(frame.rgba, offset)
                    offset += 4
                }
                bitmap.setPixels(row, 0, row.size, 0, y, row.size, 1)
            }
            bitmap("$name-rgba", bitmap)
        } finally {
            bitmap.recycle()
        }
        text(
            "$name-frame",
            "sequence=${frame.sequence}\nreadGrantTimeNs=${frame.readGrantTimeNs}\noutputInfo=${frame.outputInfo}\n",
        )
    }

    fun bitmap(name: String, bitmap: Bitmap) = export(name, "png") { file ->
        file.outputStream().buffered().use { stream -> check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)) }
    }

    fun text(name: String, value: String) = export(name, "txt") { it.writeText(value) }

    fun heap(name: String, history: String) {
        val activityManager = checkNotNull(context.getSystemService(ActivityManager::class.java))
        val runtime = Runtime.getRuntime()
        val request = FutureTask { runtime.gc() }
        Thread(request, "ProjectionHeapReceipt").apply {
            isDaemon = true
            start()
        }
        val gcReturned = try {
            request.get(2, TimeUnit.SECONDS)
            true
        } catch (_: TimeoutException) {
            false
        }
        val usedBytes = runtime.totalMemory() - runtime.freeMemory()
        text(
            name,
            "history=$history\nrun=$runId\npid=${Process.myPid()}\ngcReturned=$gcReturned\n" +
                    "usedHeapBytes=$usedBytes\nmaxHeapBytes=${runtime.maxMemory()}\n" +
                    "memoryClassMiB=${activityManager.memoryClass}\nlargeMemoryClassMiB=${activityManager.largeMemoryClass}\n",
        )
    }

    fun ui(name: String) = export(name, "xml") { device.dumpWindowHierarchy(it) }

    private fun export(name: String, extension: String, write: (File) -> Unit) {
        check(name.matches(Regex("[a-z0-9-]+")))
        val target = File(directory, "$name.$extension")
        write(target)
        val exported = reporter.addNewFile("$runId-$name-$extension.$extension", name)
        val parent = checkNotNull(exported.parentFile)
        check(parent.mkdirs() || parent.isDirectory)
        target.copyTo(exported, overwrite = true)
        reporter.reportToInstrumentation()
    }
}
