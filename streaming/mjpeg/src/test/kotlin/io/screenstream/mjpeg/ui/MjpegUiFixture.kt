package io.screenstream.mjpeg.ui

import android.content.ClipDescription
import android.content.Context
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
import io.screenstream.core.module.StreamingModule.Ui.ModalHost
import io.screenstream.mjpeg.http.HttpDelivery
import io.screenstream.mjpeg.settings.IsolatedSettingsContext
import io.screenstream.mjpeg.settings.MjpegSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withTimeout
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

internal class RecordingClipboard : Clipboard {
    private val writes = mutableListOf<ClipEntry?>()

    override suspend fun getClipEntry(): ClipEntry? = writes.lastOrNull()

    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        writes += clipEntry
    }

    fun assertSensitiveCopy(label: String, value: String) {
        val clip = checkNotNull(writes.single()).clipData
        assertEquals(1, clip.itemCount)
        assertEquals(value, clip.getItemAt(0).text.toString())
        assertEquals(label, clip.description.label.toString())
        assertTrue(checkNotNull(clip.description.extras).getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
        writes.clear()
    }
}

@Composable
internal fun MjpegTestTheme(content: @Composable () -> Unit) {
    MaterialTheme { ModalHost.Provide(TestMjpegModalHost, content) }
}

private const val DISMISS_MODAL_TAG = "dismiss-mjpeg-test-modal"

internal fun AndroidComposeTestRule<*, *>.closeTestModal() {
    onNodeWithTag(DISMISS_MODAL_TAG).performClick()
}

internal object TestMjpegModalHost : ModalHost {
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
                    TextButton(onClick = onDismissRequest, modifier = Modifier.testTag(DISMISS_MODAL_TAG)) {
                        Text("Dismiss")
                    }
                    Box(Modifier.weight(1f, fill = false)) { content() }
                }
            }
        }
    }
}

/** Join already admitted saves while Compose can still run their continuations. Use with valid, prepared settings only. */
internal fun AndroidComposeTestRule<*, *>.awaitSavedMjpegSettings(settings: MjpegSettings): MjpegSettings.Data {
    val scope = CoroutineScope(Dispatchers.Default)
    try {
        val saved = scope.async {
            settings.updateData { this }
            settings.data.first()
        }
        waitUntil(5_000) { saved.isCompleted }
        return runBlocking { saved.await() }
    } finally {
        scope.cancel()
    }
}

internal fun clientInfo(index: Int, active: Boolean) = HttpDelivery.ClientInfo(
    id = index.toLong(),
    ip = "192.168.1.$index",
    remotePort = 8000 + index,
    serverId = Uuid.parse("00000000-0000-0000-0000-000000000001"),
    format = HttpDelivery.MediaFormat.Mjpeg,
    isSlow = false,
    completedJpegBytes = 0,
    state = if (active) HttpDelivery.ClientInfo.State.Active else HttpDelivery.ClientInfo.State.Disconnected,
)

internal fun MjpegSettings.readSettings(): MjpegSettings.Data = runBlocking { withTimeout(5.seconds) { data.first() } }

internal class QueuedSettingsFixture(context: Context, files: TemporaryFolder) {
    val scheduler = TestCoroutineScheduler()
    val settings = MjpegSettings(IsolatedSettingsContext(context, files.newFolder()), StandardTestDispatcher(scheduler))
}

/** Delay dispatch until the UI changes, then drain admitted writes even if an assertion failed. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun AndroidComposeTestRule<*, *>.withPausedSettingsWrites(
    fixture: QueuedSettingsFixture,
    priorWrite: (MjpegSettings.Data.() -> MjpegSettings.Data)? = null,
    block: () -> Unit,
) {
    val settings = fixture.settings
    val scope = CoroutineScope(Dispatchers.Default)
    try {
        val firstSave = priorWrite?.let { transform ->
            scope.async(start = CoroutineStart.UNDISPATCHED) { settings.updateData(transform) }
        }
        val result = runCatching(block)
        try {
            val saveBarrier = scope.async(start = CoroutineStart.UNDISPATCHED) { settings.updateData { this } }
            waitUntil(5_000) {
                fixture.scheduler.runCurrent()
                (firstSave?.isCompleted != false) && saveBarrier.isCompleted
            }
            firstSave?.getCompleted()
            saveBarrier.getCompleted()
        } catch (failure: Throwable) {
            val primary = result.exceptionOrNull() ?: throw failure
            if (primary !== failure) primary.addSuppressed(failure)
        }
        result.getOrThrow()
    } finally {
        scope.cancel()
    }
}
