package io.screenstream.core.compose

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ActivityScenario
import io.screenstream.core.module.StreamingModule.Ui.ModalHost
import io.screenstream.core.module.StreamingModule.Ui.Section
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class StreamingModuleModalHostTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<CoreComposeTestActivity>? = null

    @After
    fun tearDown() {
        try {
            scenario?.close()
        } finally {
            CoreComposeTestActivity.content = null
        }
    }

    @Test
    fun readingCurrentOutsideAProviderFails() {
        val host = InlineModalHost("test")
        withTestComposition { composition ->
            composition.setContent {
                ModalHost.Provide(host) { assertSame(host, ModalHost.current) }
            }
        }
        withTestComposition { composition ->
            assertFailsWith<IllegalStateException> { composition.setContent { ModalHost.current } }
        }
    }

    @Test
    fun nestedModalUsesNearestHostAndRestoresOuterProvider() {
        val outer = InlineModalHost("outer")
        val inner = InlineModalHost("inner")
        scenario = launchCoreComposeHost {
            ModalHost.Provide(outer) {
                ModalHost.Provide(inner) {
                    ModalHost.current.Modal("Nested", {}) { Text("inner content") }
                }
                ModalHost.current.Modal("Restored", {}) { Text("outer content") }
            }
        }
        compose.onNodeWithText("inner Nested").assertExists()
        compose.onNodeWithText("outer Restored").assertExists()
        compose.onNodeWithText("inner content").assertExists()
        compose.onNodeWithText("outer content").assertExists()
    }

    @Test
    fun movingASectionRebindsItsContentDialogToTheDestinationHost() {
        val primary = InlineModalHost("primary pane")
        val secondary = InlineModalHost("secondary pane")
        val inSecondaryPane = mutableStateOf(false)
        val section = Section("preview", Section.Role.Overview) {
            val host = ModalHost.current
            assertSame(primary, remember { host })
            host.ContentDialog(onDismissRequest = {}) { Text("preview content") }
        }

        scenario = launchCoreComposeHost {
            val render = remember { movableContentOf { section.content() } }
            Column {
                ModalHost.Provide(primary) { if (!inSecondaryPane.value) render() }
                ModalHost.Provide(secondary) { if (inSecondaryPane.value) render() }
            }
        }

        compose.onNodeWithText(primary.label).assertExists()
        compose.onNodeWithText(secondary.label).assertDoesNotExist()
        compose.onNodeWithText("preview content").assertExists()
        compose.runOnIdle { inSecondaryPane.value = true }

        compose.onNodeWithText(primary.label).assertDoesNotExist()
        compose.onNodeWithText(secondary.label).assertExists()
        compose.onNodeWithText("preview content").assertExists()
    }

    private class InlineModalHost(val label: String) : ModalHost {
        @Composable
        override fun ContentDialog(onDismissRequest: () -> Unit, content: @Composable () -> Unit) {
            Text(label)
            content()
        }

        @Composable
        override fun Modal(title: String, onDismissRequest: () -> Unit, content: @Composable () -> Unit) {
            Text("$label $title")
            content()
        }
    }
}
