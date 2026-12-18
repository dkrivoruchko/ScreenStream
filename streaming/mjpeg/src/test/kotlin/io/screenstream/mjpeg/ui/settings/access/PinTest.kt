package io.screenstream.mjpeg.ui.settings.access

import android.content.ClipData
import android.view.DragEvent
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.autofill.ContentDataType
import androidx.compose.ui.autofill.FillableData
import androidx.compose.ui.autofill.createFromText
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.AccessSettings
import io.screenstream.mjpeg.settings.SecretValue
import io.screenstream.mjpeg.ui.MjpegTestTheme
import io.screenstream.mjpeg.ui.closeTestModal
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.DragEventBuilder
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import android.view.KeyEvent as AndroidKeyEvent

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class PinTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val state = PinEditorState()

    @Test
    fun invalidPinDoesNotSave() {
        compose.setContent { PinItem() }
        for (invalid in listOf("12345a", "١٢٣٤٥٦")) {
            openEditor()
            pinField().performTextReplacement(invalid)
            assertPinError()
            compose.closeTestModal()
            assertNoEdits()
        }
    }

    @Test
    fun typedPinKeepsLeadingZerosAfterSavedPinChanges() {
        showPinEditor()
        revealEditor()
        pinField().performTextReplacement("000042")
        observePin("222222")
        assertPinSemantics("000042", obfuscated = false)
        compose.closeTestModal()

        compose.runOnIdle {
            val latest = state.access.value.copy(blockMinutes = 7)
            assertEquals(latest.copy(pin = SecretValue("000042")), state.pendingEdits.single().invoke(latest))
        }
    }

    @Test
    fun matchingSavedPinNeedsNoFurtherEdit() {
        showPinEditor()
        pinField().performTextReplacement("000042")
        observePin("000042")
        compose.closeTestModal()
        assertNoEdits()
    }

    @Test
    fun queuedManualPinRespectsLatestPolicy() {
        showPinEditor()
        pinField().performTextReplacement("000007")
        compose.closeTestModal()
        compose.runOnIdle {
            val latest = state.access.value.copy(pinPolicy = AccessSettings.PinPolicy.NewOnModuleStart, pin = SecretValue("765432"))
            assertEquals(latest, state.pendingEdits.single().invoke(latest))
        }
    }

    @Test
    fun generatedPinFollowsLatestAccessSettings() {
        state.access.value = AccessSettings(pinPolicy = AccessSettings.PinPolicy.NewOnModuleStart, pin = null)
        showPinEditor()
        pinField().assert(!hasSetTextAction())
        assertPinSemantics("", obfuscated = true)
        regenerateButton().assertIsEnabled().performClick()
        val generatedPin = compose.runOnIdle {
            val latest = state.access.value.copy(
                pin = SecretValue("654321"),
                pinEnabled = true,
                hidePinOnCaptureStart = false,
                limitWrongPins = false,
                blockMinutes = 7,
            )
            val generated = state.pendingEdits.single().invoke(latest)
            val pin = assertNotNull(generated.pin)
            assertTrue(pin != latest.pin)
            assertEquals(latest.copy(pin = pin), generated)
            state.access.value = generated
            pin.value
        }
        revealEditor()
        assertPinSemantics(generatedPin, obfuscated = false)
        compose.closeTestModal()
        compose.runOnIdle { assertEquals(1, state.pendingEdits.size) }
    }

    @Test
    fun selectionAndSameTextDoNotClaimDraft() {
        showPinEditor()
        revealEditor()
        pinField().performSemanticsAction(SemanticsActions.SetSelection) { select ->
            assertTrue(select(1, 3, false))
        }
        assertSelection(1, 3)
        pinField().performTextReplacement("123456")
        observePin("987654")
        assertPinSemantics("987654", obfuscated = false)
        compose.closeTestModal()
        assertNoEdits()
    }

    @Test
    fun lockingSetupBlocksTypingRegenerationAndSave() {
        showPinEditor()
        revealEditor()
        pinField().performTextReplacement("000999")
        assertPinSemantics("000999", obfuscated = false)
        compose.runOnIdle { state.canEditStreamSetup.value = false }
        pinField().assert(!hasSetTextAction())
        regenerateButton().assertIsNotEnabled()
        compose.closeTestModal()
        assertNoEdits()
    }

    @Test
    fun undoKeepsOwnershipOfManualPin() {
        showPinEditor()
        revealEditor()
        pinField().performTextReplacement("000123")
        sendUndoShortcut()
        assertPinSemantics("123456", obfuscated = false)
        observePin("987654")
        assertPinSemantics("123456", obfuscated = false)
        compose.closeTestModal()
        compose.runOnIdle {
            assertEquals("123456", state.pendingEdits.single().invoke(state.access.value).pin?.value)
        }
    }

    @Test
    fun regenerateClearsDraftBeforeResult() {
        showPinEditor()
        revealEditor()
        pinField().performTextReplacement("000123")
        assertPinSemantics("000123", obfuscated = false)
        regenerateButton().performClick()
        assertPinSemantics("123456", obfuscated = false)
        pinField().assertIsNotFocused().performClick()
        sendUndoShortcut()
        assertPinSemantics("123456", obfuscated = false)
        observePin("987654")
        assertPinSemantics("987654", obfuscated = false)
        compose.closeTestModal()
        compose.runOnIdle { assertEquals(1, state.pendingEdits.size) }
    }

    @Test
    fun captureVisibilityChangeRemasksPin() {
        showPinEditor()
        assertPinSemantics("••••••", obfuscated = true)
        pinField().assert(hasSetTextAction())
        revealEditor()
        assertPinSemantics("123456", obfuscated = false)
        pinField().assert(hasSetTextAction())
        togglePinVisibility(R.string.mjpeg_pin_hide_description)
        assertPinSemantics("••••••", obfuscated = true)
        revealEditor()
        pinField().performTextReplacement("000123")
        compose.runOnIdle { state.hidePinOnCapture.value = true }
        assertPinSemantics("••••••", obfuscated = true)
        revealEditor()
        assertPinSemantics("000123", obfuscated = false)
    }

    @Test
    fun settingsRowRemasksOnCaptureAndSavedPinChange() {
        compose.setContent { PinItem() }
        val show = compose.onNodeWithContentDescription(text(R.string.mjpeg_pin_show_description))
        val mask = compose.onNodeWithText(text(R.string.mjpeg_pin_mask))
        show.performClick()
        compose.onNodeWithText("123456").assertIsDisplayed()
        compose.runOnIdle { state.hidePinOnCapture.value = true }
        mask.assertIsDisplayed()
        show.performClick()
        compose.onNodeWithText("123456").assertIsDisplayed()
        observePin("987654")
        mask.assertIsDisplayed()
        show.performClick()
        compose.onNodeWithText("987654").assertIsDisplayed()
    }

    @Test
    fun maskedSelectionUsesCodePoints() {
        showPinEditor()
        pinField().performTextReplacement("12😀45")
        assertPinSemantics("•••••", obfuscated = true)
        assertSelection(5, 5)
        pinField().performSemanticsAction(SemanticsActions.SetSelection) { select ->
            assertTrue(select(2, 3, false))
        }
        assertSelection(2, 3)
        pinField().performSemanticsAction(SemanticsActions.SetSelection) { select ->
            assertFalse(select(3, 6, false))
        }
        assertSelection(2, 3)
        pinField().performSemanticsAction(SemanticsActions.SetSelection) { select ->
            assertTrue(select(3, 5, true))
        }
        assertSelection(3, 5)
        assertNoCopyOrCut()
        revealEditor()
        assertPinSemantics("12😀45", obfuscated = false)
        assertSelection(4, 6)
        assertNoCopyOrCut()
    }

    private fun assertNoCopyOrCut() {
        pinField().assert(SemanticsMatcher.keyNotDefined(SemanticsActions.CopyText))
            .assert(SemanticsMatcher.keyNotDefined(SemanticsActions.CutText))
    }

    @Test
    fun autofillCannotReadOrReplacePin() {
        showPinEditor()
        assertAutofillDisabled()
        revealEditor()
        assertAutofillDisabled()
        assertPinSemantics("123456", obfuscated = false)
        compose.closeTestModal()
        assertNoEdits()
    }

    @Test
    fun dropRespectsPinEditPolicy() {
        state.access.value = state.access.value.copy(pinPolicy = AccessSettings.PinPolicy.NewOnModuleStart)
        showPinEditor()
        revealEditor()
        dropPinText("9")
        assertPinSemantics("123456", obfuscated = false)

        compose.runOnIdle {
            state.access.value = state.access.value.copy(pinPolicy = AccessSettings.PinPolicy.Permanent)
            state.canEditStreamSetup.value = false
        }
        dropPinText("9")
        assertPinSemantics("123456", obfuscated = false)

        compose.runOnIdle { state.canEditStreamSetup.value = true }
        dropPinText("9")
        pinField().assertTextContains("9", substring = true)
        assertPinError()
        compose.closeTestModal()
        assertNoEdits()
    }

    @Test
    fun doneAndEnterOnlyClearFocus() {
        showPinEditor()
        pinField().performTextReplacement("000123")
        pinField().assertIsFocused().performImeAction()
        pinField().assertIsNotFocused()
        assertNoEdits()
        pinField().performTextReplacement("000999")
        pinField().assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        pinField().assertIsNotFocused()
        assertNoEdits()
        compose.closeTestModal()
        compose.runOnIdle { assertEquals("000999", state.pendingEdits.single().invoke(state.access.value).pin?.value) }
    }

    @Test
    fun localStateRestoreDropsPinDraftAndReveal() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { PinItem() }
        openEditor()
        revealEditor()
        pinField().performTextReplacement("000123")
        restoration.emulateSavedInstanceStateRestore()
        pinField().assertDoesNotExist()
        openEditor()
        assertPinSemantics("••••••", obfuscated = true)
        revealEditor()
        assertPinSemantics("123456", obfuscated = false)
        compose.closeTestModal()
        assertNoEdits()
    }

    private fun showPinEditor() {
        compose.setContent { PinItem() }
        openEditor()
    }

    @Composable
    private fun PinItem() {
        val access = state.access.value
        MjpegTestTheme {
            PinSettingItem(
                pin = access.pin,
                pinPolicy = access.pinPolicy,
                canEditStreamSetup = state.canEditStreamSetup.value,
                hidePinOnCapture = state.hidePinOnCapture.value,
                onAccessChange = state::recordEdit,
            )
        }
    }

    private fun observePin(value: String) {
        compose.runOnIdle { state.access.value = state.access.value.copy(pin = SecretValue(value)) }
    }

    private fun assertPinError() {
        pinField().assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, text(R.string.mjpeg_pref_access_pin_error)))
    }

    private fun assertNoEdits() = compose.runOnIdle { assertTrue(state.pendingEdits.isEmpty()) }

    private fun openEditor() = compose.onNodeWithText(text(R.string.mjpeg_pref_access_pin)).performClick()
    private fun pinField() = compose.onNodeWithText(text(R.string.mjpeg_pref_access_pin_label))
    private fun regenerateButton() = compose.onNodeWithText(text(R.string.mjpeg_pref_access_pin_regenerate))
    private fun text(resource: Int): String = compose.activity.getString(resource)

    private fun assertSelection(start: Int, end: Int) {
        pinField().assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(start, end)))
    }

    private fun assertAutofillDisabled() {
        val field = pinField().assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDataType, ContentDataType.None))
        assertEquals("", field.fetchSemanticsNode().config[SemanticsProperties.FillableData].textValue?.toString())
        field.performSemanticsAction(SemanticsActions.OnFillData) { fill ->
            assertFalse(fill(assertNotNull(FillableData.createFromText("777777"))))
        }
    }

    private fun sendUndoShortcut() {
        val root = checkNotNull(pinField().fetchSemanticsNode().root)
        // Robolectric's virtual key map reports printable z even with Ctrl pressed.
        val shortcut = object : AndroidKeyEvent(0, 0, ACTION_DOWN, KEYCODE_Z, 0, META_CTRL_ON) {
            override fun getUnicodeChar(): Int = 0
        }
        val release = AndroidKeyEvent(0, 0, AndroidKeyEvent.ACTION_UP, AndroidKeyEvent.KEYCODE_Z, 0, AndroidKeyEvent.META_CTRL_ON)
        compose.runOnIdle {
            root.sendKeyEvent(KeyEvent(shortcut))
            root.sendKeyEvent(KeyEvent(release))
        }
    }

    private fun dropPinText(value: String) {
        val field = pinField().fetchSemanticsNode()
        val view = (field.root as ViewRootForTest).view
        val position = field.boundsInRoot.center
        val clip = ClipData.newPlainText("", value)
        fun event(action: Int): DragEvent = DragEventBuilder.newBuilder()
            .setAction(action)
            .setX(position.x)
            .setY(position.y)
            .setClipDescription(clip.description)
            .setClipData(clip)
            .build()

        compose.runOnIdle {
            if (!view.dispatchDragEvent(event(DragEvent.ACTION_DRAG_STARTED))) return@runOnIdle
            try {
                view.dispatchDragEvent(event(DragEvent.ACTION_DRAG_LOCATION))
                view.dispatchDragEvent(event(DragEvent.ACTION_DROP))
            } finally {
                view.dispatchDragEvent(event(DragEvent.ACTION_DRAG_ENDED))
            }
        }
    }

    private fun assertPinSemantics(value: String, obfuscated: Boolean) {
        pinField()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(value)))
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.IsPasswordObfuscated, obfuscated))
    }

    private fun revealEditor() = togglePinVisibility(R.string.mjpeg_pin_show_description)

    private fun togglePinVisibility(description: Int) {
        compose.onNode(
            hasContentDescription(text(description)) and
                    hasAnyAncestor(SemanticsMatcher.keyIsDefined(SemanticsProperties.EditableText)),
            useUnmergedTree = true,
        ).performClick()
    }

    private class PinEditorState {
        val access = mutableStateOf(AccessSettings(pinPolicy = AccessSettings.PinPolicy.Permanent, pin = SecretValue("123456")))
        val canEditStreamSetup = mutableStateOf(true)
        val hidePinOnCapture = mutableStateOf(false)
        val pendingEdits = mutableListOf<AccessSettings.() -> AccessSettings>()

        fun recordEdit(edit: AccessSettings.() -> AccessSettings) {
            pendingEdits += edit
        }
    }
}
