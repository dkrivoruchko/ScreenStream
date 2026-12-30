package info.dvkr.screenstream

import android.app.UiModeManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import info.dvkr.screenstream.ads.AdMob
import info.dvkr.screenstream.notification.StreamingModuleNotificationsImpl
import info.dvkr.screenstream.settings.AppSettings
import info.dvkr.screenstream.ui.AppTheme
import info.dvkr.screenstream.ui.home.AppScreen
import info.dvkr.screenstream.ui.settings.displayedNightMode
import info.dvkr.screenstream.update.AppUpdate
import io.screenstream.core.StreamingModuleManager
import io.screenstream.core.compose.RuntimePermissionHost
import io.screenstream.core.compose.ScreenCaptureConsentHost
import io.screenstream.shared.logging.Logger
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import org.koin.android.ext.android.get
import org.koin.android.ext.android.inject
import org.koin.core.parameter.parametersOf
import kotlin.coroutines.cancellation.CancellationException

public class SingleActivity : AppCompatActivity() {

    internal companion object {
        internal fun createLaunchIntent(context: Context): Intent =
            Intent.makeMainActivity(ComponentName(context, SingleActivity::class.java))
    }

    private val log: Logger by inject { parametersOf(this) }
    private val appSettings: AppSettings by inject(mode = LazyThreadSafetyMode.NONE)

    override fun onCreate(savedInstanceState: Bundle?) {
        val splashScreen = installSplashScreen()
        super.onCreate(savedInstanceState)

        val streamingModuleManager = get<StreamingModuleManager>()
        if (savedInstanceState == null) streamingModuleManager.enterApp()
        if (streamingModuleManager.state.value.isClosingOrClosed) {
            finish()
            return
        }
        // An exported Activity can be hosted in another app's task, outside our appTasks.
        lifecycleScope.launch {
            streamingModuleManager.state.first { it.isClosingOrClosed }
            finish()
        }

        WindowCompat.enableEdgeToEdge(window)

        if (Build.VERSION.SDK_INT in Build.VERSION_CODES.O until Build.VERSION_CODES.TIRAMISU) {
            get<StreamingModuleNotificationsImpl>().syncNotificationChannels(this)
        }

        val appUpdate = get<AppUpdate> { parametersOf(this) }
        var waitingForSettings = true
        splashScreen.setKeepOnScreenCondition { waitingForSettings }

        lifecycleScope.launch {
            try {
                appSettings.initialize()
                if (isFinishing || streamingModuleManager.state.value.isClosingOrClosed) return@launch
                applyNightMode(appSettings.data.value.nightMode)
            } finally {
                waitingForSettings = false
            }

            val adMob = get<AdMob>()
            if (savedInstanceState == null && isTaskRoot) adMob.beginAppLaunch()
            val initialRationaleHistory = appSettings.data.value.permissionsWithObservedRationale
            setContent {
                AppTheme(appSettings = appSettings) {
                    RuntimePermissionHost(
                        initialRationaleHistory = initialRationaleHistory,
                        onRationaleHistoryUpdate = appSettings::setPermissionRationaleObserved,
                    ) {
                        AppScreen(streamingModuleManager, appUpdate)
                    }

                    ScreenCaptureConsentHost()
                }
            }

            // Let the main thread install the window decor before UMP reads it on a worker thread.
            adMob.attach(this@SingleActivity)

            appSettings.data.map { it.nightMode }
                .distinctUntilChanged()
                .onEach { applyNightMode(it) }
                .launchIn(lifecycleScope)

            // PlayStore attaches app review, then waits for provider readiness and resume before the verifier field test.
            // Keep this last so the wait cannot delay setup. FDroid skips both.
            attachStoreServices(this@SingleActivity)
        }
    }

    private fun applyNightMode(mode: Int) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val systemMode = when (mode) {
                    AppCompatDelegate.MODE_NIGHT_YES -> UiModeManager.MODE_NIGHT_YES
                    AppCompatDelegate.MODE_NIGHT_NO -> UiModeManager.MODE_NIGHT_NO
                    else -> UiModeManager.MODE_NIGHT_AUTO
                }
                getSystemService(UiModeManager::class.java).setApplicationNightMode(systemMode)
            } else {
                val effectiveMode = displayedNightMode(mode)
                if (AppCompatDelegate.getDefaultNightMode() != effectiveMode) {
                    AppCompatDelegate.setDefaultNightMode(effectiveMode)
                }
            }
        } catch (error: RuntimeException) {
            if (error is CancellationException) throw error
            log.e("applyNightMode", "Failed to apply night mode=$mode", error)
        }
    }
}
