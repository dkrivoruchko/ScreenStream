package info.dvkr.screenstream.ui

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import info.dvkr.screenstream.settings.AppSettings
import info.dvkr.screenstream.ui.home.AppHeader
import info.dvkr.screenstream.ui.home.PrimaryModulePane
import io.screenstream.core.StreamingModuleManager
import io.screenstream.core.StreamingModuleManager.State
import io.screenstream.core.module.StreamingModule
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.uuid.Uuid

@Composable
internal fun AppPreviewTheme(content: @Composable (settingsContext: Context) -> Unit) {
    val context = LocalContext.current
    val settingsContext = remember(context) {
        // Layoutlib may not allow directory creation. A fresh path lets DataStore read defaults.
        object : ContextWrapper(context) {
            private val directory = File(context.filesDir, "app-preview-${Uuid.random()}")
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = directory
        }
    }
    val appSettings = remember(settingsContext) {
        AppSettings(settingsContext).also { settings -> runBlocking { settings.initialize() } }
    }
    AppTheme(appSettings) {
        val colors = MaterialTheme.colorScheme
        Surface(color = colors.background, contentColor = colors.onBackground) {
            content(settingsContext)
        }
    }
}

@Composable
internal fun ModuleStatusPanePreview(
    state: State,
    manager: StreamingModuleManager,
    ui: StreamingModule.Ui?,
    banner: @Composable () -> Unit = {},
) {
    Column(Modifier.fillMaxSize()) {
        // Keep the method visible in the header while its restart is in progress.
        AppHeader(
            streamingModuleDescription = manager.modules.single().description,
            methodSelectionEnabled = state != State.Opening,
            inlineMethodSelector = false,
            onChooseMethod = {},
            onOpenSettings = {},
            onOpenAbout = {},
            onRequestExit = {},
            modifier = Modifier.padding(horizontal = 12.dp),
        )
        banner()
        PrimaryModulePane(
            streamingModuleManager = manager,
            streamingModuleManagerState = state,
            streamingModuleUi = ui,
            streamingModuleUiSections = ui?.sections.orEmpty(),
            scrollState = rememberScrollState(),
            dialogBounds = null,
            showSettings = true,
            shortHeader = null,
            onDismissVendorTip = null,
            modifier = Modifier.fillMaxSize(),
            fixedHeaderModifier = Modifier,
        )
    }
}
