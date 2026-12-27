package io.screenstream.vnc.ui

import android.content.ClipData
import android.content.ClipDescription
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import io.screenstream.vnc.R
import kotlinx.coroutines.launch

@Composable
internal fun rememberCopyToClipboard(sensitive: Boolean = false): (value: String, label: String) -> Unit {
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    return remember(clipboard, context, scope, sensitive) {
        { value, label ->
            scope.launch {
                val clip = ClipData.newPlainText(label, value)
                if (sensitive) {
                    clip.description.extras = PersistableBundle().apply {
                        putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                    }
                }
                clipboard.setClipEntry(ClipEntry(clip))
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    Toast.makeText(context, R.string.vnc_copied, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
}
