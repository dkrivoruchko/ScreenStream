package io.screenstream.vnc.settings

import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.FrameRate
import io.screenstream.capture.OutputSize
import io.screenstream.vnc.settings.VncSettings.EditPolicy
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@RunWith(AndroidJUnit4::class)
internal class VncSettingsDeviceTest {
    private val target = InstrumentationRegistry.getInstrumentation().targetContext

    @get:Rule
    val files = TemporaryFolder(target.cacheDir)

    @Test
    fun savedSettingsAreRestoredByANewStore() = runBlocking {
        withTimeout(15.seconds) {
            val original = newContext()
            val expected = VncSettings.Data(
                name = "Desk display",
                image = ImageSettings(
                    cropInsets = CropInsetsPx(7, 3, 1, 11),
                    targetSize = OutputSize.TargetSize(480, 720, OutputSize.ContentMode.Stretch),
                    frameRate = FrameRate.SamplingInterval(1234.milliseconds),
                ),
                access = AccessSettings(
                    profile = AccessProfile.X509Plain,
                    vncAuth = PasswordSettings(password = SecretValue("Alpha123")),
                    x509Plain = PasswordSettings(permanent = true, password = SecretValue("Beta4567Beta4567")),
                ),
            )
            VncSettings(original).updateData({ EditPolicy.All }) { expected }

            // Each path has one process-lifetime owner. Copy only after the transaction returns.
            val restored = newContext()
            original.preferencesDataStoreFile("vnc").copyTo(restored.preferencesDataStoreFile("vnc"))
            val reopened = VncSettings(restored)
            assertEquals(expected, reopened.data.first())

            for (profile in listOf(AccessProfile.VncAuth, AccessProfile.X509Plain)) {
                reopened.updateData({ EditPolicy.All }) { copy(access = access.copy(profile = profile)) }
                val switched = expected.copy(access = expected.access.copy(profile = profile))
                assertEquals(switched, reopened.data.first())
            }
        }
    }

    private fun newContext(): Context {
        val directory = files.newFolder()
        return object : ContextWrapper(target) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = directory
        }
    }
}
