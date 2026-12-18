package io.screenstream.mjpeg.ui.settings.webpage

import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.screenstream.mjpeg.DEVICE_MODAL_CLOSE
import io.screenstream.mjpeg.DeviceCaptureDriver
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.MjpegSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

@RunWith(AndroidJUnit4::class)
internal class StreamNameDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @Test
    fun streamNameDraftSurvivesRecreationAndFailedSaveAnnouncesAToast(): Unit = with(DeviceCaptureDriver(compose)) {
        openHost().use { fixture ->
            val host = fixture.host
            val initial = runBlocking { withTimeout(5.seconds) { host.settings.data.first() } }
            val preferences = host.preferencesFile
            val savedBytes = preferences.readBytes()
            val webPageGroup = context.getString(R.string.mjpeg_pref_web_group)
            val title = context.getString(R.string.mjpeg_pref_web_stream_name)
            val nameItem = hasText(title) and hasClickAction()
            val sections = compose.onNode(hasScrollToIndexAction())
            sections.performScrollToNode(hasText(webPageGroup))
            compose.onNodeWithText(webPageGroup).performClick()
            sections.performScrollToNode(nameItem)
            compose.onNode(nameItem).performClick()
            compose.onNode(isDialog()).assertIsDisplayed()

            val field = compose.onNode(hasSetTextAction() and hasAnyAncestor(isDialog()))
            val draft = "Unsaved stream name"
            field.performTextReplacement(draft)
            fixture.scenario.recreate()
            compose.onNode(isDialog()).assertIsDisplayed()
            field.assertTextContains(draft)
            assertEquals(initial, awaitSavedMjpegSettings(host.settings))
            assertContentEquals(savedBytes, preferences.readBytes(), "Recreation must leave the draft unsaved")

            // A non-empty directory at DataStore's temporary path makes the actual commit fail.
            val stagingDirectory = File(preferences.absolutePath + ".tmp")
            check(stagingDirectory.mkdir())
            try {
                File(stagingDirectory, "blocker").writeText("Fixture storage fault")
                dismissAndAwaitSaveFailure()
                compose.onNode(isDialog()).assertDoesNotExist()
                assertEquals(initial, runBlocking { withTimeout(5.seconds) { host.settings.data.first() } })
                assertContentEquals(savedBytes, preferences.readBytes())
            } finally {
                check(stagingDirectory.deleteRecursively()) { "Could not remove the test storage fault" }
            }
        }
    }

    private fun DeviceCaptureDriver.dismissAndAwaitSaveFailure() {
        val close = compose.onNodeWithTag(DEVICE_MODAL_CLOSE).assertIsDisplayed()
        val errorMessage = context.getString(R.string.mjpeg_pref_web_save_error)
        runBlocking {
            val listenerReady = CompletableDeferred<Unit>()
            val toastEvent = async(Dispatchers.IO) {
                @Suppress("DEPRECATION")
                instrumentation.uiAutomation.executeAndWaitForEvent(
                    { listenerReady.complete(Unit) },
                    { event ->
                        event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
                                event.className?.toString() == Toast::class.java.name &&
                                event.packageName?.toString() == context.packageName &&
                                event.text.any { it.toString() == errorMessage }
                    },
                    10_000,
                ).recycle()
            }
            withTimeout(5.seconds) { listenerReady.await() }
            close.performClick()
            // Keep the Compose clock running so the save coroutine can resume and show the Toast.
            compose.waitUntil(12_000) { toastEvent.isCompleted }
            toastEvent.await()
        }
    }
}

/** Join admitted saves on an already valid snapshot while Compose can still run continuations. */
internal fun DeviceCaptureDriver.awaitSavedMjpegSettings(settings: MjpegSettings): MjpegSettings.Data = runBlocking {
    val saveBarrier = async(Dispatchers.IO) {
        settings.updateData { this }
        settings.data.first()
    }
    compose.waitUntil(5_000) { saveBarrier.isCompleted }
    saveBarrier.await()
}
