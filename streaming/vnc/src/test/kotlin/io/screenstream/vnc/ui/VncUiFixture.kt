package io.screenstream.vnc.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.window.Dialog
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModule.Ui.ModalHost

internal fun newAttempt(): StreamingModule.CaptureAttemptId =
    StreamingModule.CaptureAttemptId(StreamingModule.InstanceId(StreamingModule.Id("VNC")))

internal class RecordingClipboard : Clipboard {
    val writes = mutableListOf<ClipEntry?>()

    override suspend fun getClipEntry(): ClipEntry? = writes.lastOrNull()

    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        writes += clipEntry
    }
}

@Composable
internal fun VncTestTheme(content: @Composable () -> Unit) {
    MaterialTheme { ModalHost.Provide(TestModalHost, content) }
}

internal fun AndroidComposeTestRule<*, *>.dismissEditor() {
    onNodeWithTag("dismiss-editor").performClick()
}

private object TestModalHost : ModalHost {
    @Composable
    override fun ContentDialog(onDismissRequest: () -> Unit, content: @Composable () -> Unit) {
        Dialog(onDismissRequest = onDismissRequest, content = content)
    }

    @Composable
    override fun Modal(title: String, onDismissRequest: () -> Unit, content: @Composable () -> Unit) {
        ContentDialog(onDismissRequest) {
            Surface {
                Column(Modifier.fillMaxWidth()) {
                    Text(title)
                    TextButton(onClick = onDismissRequest, modifier = Modifier.testTag("dismiss-editor")) {
                        Text("Dismiss")
                    }
                    Box(Modifier.weight(1f, fill = false)) { content() }
                }
            }
        }
    }
}
