package io.screenstream.mjpeg.settings

import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesFileSerializer
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import org.junit.rules.TemporaryFolder
import org.robolectric.RuntimeEnvironment
import java.io.File

/** Each store owns a unique path for its entire lifetime. */
internal class IsolatedSettingsContext(base: Context, private val directory: File) : ContextWrapper(base) {
    override fun getApplicationContext(): Context = this
    override fun getFilesDir(): File = directory
}

internal fun TemporaryFolder.newSettingsContext(): IsolatedSettingsContext =
    IsolatedSettingsContext(RuntimeEnvironment.getApplication(), newFolder())

internal fun TemporaryFolder.copySettingsFrom(original: Context): IsolatedSettingsContext = newSettingsContext().also { fresh ->
    original.preferencesDataStoreFile("mjpeg").copyTo(fresh.preferencesDataStoreFile("mjpeg"))
}

internal val settingsDataKey = stringPreferencesKey("DATA")

/** Only seed a file before its DataStore is created. */
internal suspend fun seedPreferences(file: File, preferences: Preferences) {
    val directory = checkNotNull(file.parentFile)
    check(directory.mkdirs() || directory.isDirectory)
    file.outputStream().use { PreferencesFileSerializer.writeTo(preferences, it) }
}

internal suspend fun seedSettings(context: Context, json: String, name: String = "mjpeg") =
    seedPreferences(context.preferencesDataStoreFile(name), preferencesOf(settingsDataKey to json))

/** Read the committed bytes after writes settle, without opening a second DataStore. */
internal suspend fun savedPreferences(context: Context): Preferences =
    context.preferencesDataStoreFile("mjpeg").inputStream().use { PreferencesFileSerializer.readFrom(it) }

internal suspend fun readSavedSettingsJson(context: Context): String = checkNotNull(savedPreferences(context)[settingsDataKey])

// DataStore 1.3.0 FileStorage writes through <path>.tmp. A nonempty directory also survives its cleanup.
internal inline fun withBlockedSettingsWrite(context: Context, block: () -> Unit) {
    val scratch = File(context.preferencesDataStoreFile("mjpeg").absolutePath + ".tmp")
    check(scratch.mkdir())
    // Release both paths even on failure and keep the original exception primary.
    AutoCloseable { check(scratch.delete()) { "Could not delete $scratch" } }.use {
        val obstacle = File(scratch, "blocker")
        AutoCloseable { check(obstacle.delete()) { "Could not delete $obstacle" } }.use {
            obstacle.writeText("Prevent temporary file creation")
            block()
        }
    }
}
