package io.screenstream.core.compose

import android.content.ComponentName
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import androidx.test.core.app.ActivityScenario
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import kotlin.coroutines.EmptyCoroutineContext

/** Reinstalls the same composition from onCreate, including real ActivityScenario recreation. */
internal class CoreComposeTestActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { checkNotNull(content).invoke() } }
    }

    internal companion object {
        var content: (@Composable () -> Unit)? = null
    }
}

internal fun launchCoreComposeHost(content: @Composable () -> Unit): ActivityScenario<CoreComposeTestActivity> {
    val application = RuntimeEnvironment.getApplication()
    shadowOf(application.packageManager).addActivityIfNotPresent(ComponentName(application, CoreComposeTestActivity::class.java))
    CoreComposeTestActivity.content = content
    return try {
        ActivityScenario.launch(CoreComposeTestActivity::class.java)
    } catch (failure: Throwable) {
        CoreComposeTestActivity.content = null
        throw failure
    }
}

internal fun withTestComposition(block: (Composition) -> Unit) {
    val recomposer = Recomposer(EmptyCoroutineContext)
    try {
        val composition = Composition(object : AbstractApplier<Unit>(Unit) {
            override fun insertTopDown(index: Int, instance: Unit) = Unit
            override fun insertBottomUp(index: Int, instance: Unit) = Unit
            override fun remove(index: Int, count: Int) = Unit
            override fun move(from: Int, to: Int, count: Int) = Unit
            override fun onClear() = Unit
        }, recomposer)
        try {
            // Establish a working composition before testing a missing provider.
            composition.setContent {}
            block(composition)
        } finally {
            composition.dispose()
        }
    } finally {
        recomposer.cancel()
    }
}
