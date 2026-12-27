package io.screenstream.mjpeg.ui.main

import android.content.ClipData
import android.os.PersistableBundle
import androidx.compose.ui.platform.ClipEntry

internal fun sensitiveClipEntry(label: String, text: String): ClipEntry {
    val clip = ClipData.newPlainText(label, text)
    clip.description.extras = PersistableBundle().apply {
        // ClipDescription.EXTRA_IS_SENSITIVE was added in API 33. Keep the same hint on older devices.
        putBoolean("android.content.extra.IS_SENSITIVE", true)
    }
    return ClipEntry(clip)
}
