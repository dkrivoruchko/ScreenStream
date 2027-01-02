package info.dvkr.screenstream.settings

import android.content.Context
import android.content.ContextWrapper
import androidx.appcompat.app.AppCompatDelegate
import androidx.datastore.preferences.core.PreferencesFileSerializer
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import info.dvkr.screenstream.ScreenStreamTestApplication
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(application = ScreenStreamTestApplication::class, sdk = [35])
internal class AppSettingsTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun cancellingOneInitializeCallerPreservesTheStoredThemeForTheNext(): Unit = runBlocking {
        val context = newSettingsContext()
        val nightMode = AppCompatDelegate.MODE_NIGHT_YES
        seedAppSettings(context, """{"nightMode":$nightMode,"dynamicTheme":true}""")

        // Hold the only dispatcher slot until both callers have entered initialize().
        val settingsDispatcher = Dispatchers.IO.limitedParallelism(1)
        withContext(settingsDispatcher) {
            withTimeout(5.seconds) {
                val settings = AppSettings(context, settingsDispatcher)
                val cancelledCaller = launch(start = CoroutineStart.UNDISPATCHED) { settings.initialize() }
                assertFalse(cancelledCaller.isCompleted)
                cancelledCaller.cancel()

                settings.initialize()

                val stored = AppSettings.Data(nightMode = nightMode, dynamicTheme = true, vendorTipDismissed = false)
                assertEquals(stored, settings.data.value)
                settings.updateData { copy(vendorTipDismissed = true) }
                assertEquals(stored.copy(vendorTipDismissed = true), settings.data.first { it.vendorTipDismissed })
            }
        }
    }

    private fun newSettingsContext(): Context {
        val filesDirectory = temporaryFolder.newFolder()
        return object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesDirectory
        }
    }

    private suspend fun seedAppSettings(context: Context, json: String) {
        val settingsFile = context.preferencesDataStoreFile("app_settings")
        val directory = checkNotNull(settingsFile.parentFile)
        check(directory.mkdirs() || directory.isDirectory)
        val storedPreferences = preferencesOf(stringPreferencesKey("DATA") to json)
        settingsFile.outputStream().use { PreferencesFileSerializer.writeTo(storedPreferences, it) }
    }
}
