package io.screenstream.capture

import android.content.Context
import android.os.Build
import android.text.BidiFormatter
import android.text.TextPaint
import android.text.TextUtils
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assume.assumeTrue
import java.util.concurrent.TimeUnit

/** Drives only the pending host request. Actions target nodes, so a window replacement cannot inherit a tap. */
internal class ProjectionConsentUi(
    private val context: Context,
    private val device: UiDevice,
    private val run: ProjectionTestRun,
    private val evidence: ProjectionEvidence,
) {
    private val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
    private val resources = context.packageManager.getResourcesForApplication(SYSTEM_UI)
    private val hostPrompts: Set<String> = run {
        val label = context.packageManager.getApplicationLabel(context.applicationInfo).toString()
        val paint = TextPaint().apply { textSize = 42f }
        val shortened = TextUtils.ellipsize(label, paint, 500f, TextUtils.TruncateAt.END).toString()
        // The Oplus title omits the app label. Its warning still identifies the requesting host.
        listOf(
            "media_projection_entry_app_permission_dialog_title", "media_projection_dialog_title",
            "media_projection_dialog_warning", "media_projection_dialog_text", "oplus_media_projection_dialog_text",
        ).flatMap { key ->
            listOf(label, shortened).mapNotNull { name ->
                systemText(key, BidiFormatter.getInstance().unicodeWrap(name))?.takeIf { name in it }
            }
        }.toSet()
    }

    private fun systemText(key: String, vararg args: String): String? =
        resources.getIdentifier(key, "string", SYSTEM_UI).takeIf { it != 0 }?.let { resources.getString(it, *args) }

    private fun activeWindow(): AccessibilityNodeInfo? = automation.rootInActiveWindow?.takeIf {
        run.consentPending && it.packageName == SYSTEM_UI
    }

    private fun AccessibilityNodeInfo.byId(id: String): AccessibilityNodeInfo? =
        findAccessibilityNodeInfosByViewId(id).singleOrNull { it.isVisibleToUser && it.packageName == SYSTEM_UI }

    private fun AccessibilityNodeInfo.exactText(value: String): AccessibilityNodeInfo? =
        findAccessibilityNodeInfosByText(value).singleOrNull { it.isVisibleToUser && it.packageName == SYSTEM_UI && it.text?.toString() == value }

    private fun prompt(): AccessibilityNodeInfo? = activeWindow()?.takeIf { root ->
        root.byId("android:id/button1") != null && hostPrompts.any { root.exactText(it) != null }
    }

    private fun AccessibilityNodeInfo.isDisplayOnlyDialog(): Boolean {
        if (byId("$SYSTEM_UI:id/screen_share_mode_spinner") != null || byId("$SYSTEM_UI:id/screen_share_mode_options") != null) return false
        if (byId("android:id/message")?.text?.toString() !in hostPrompts) return false
        val action = systemText("media_projection_action_text") ?: return false
        // Older releases use the negative button, newer display-only dialogs use neutral.
        val cancel = byId("android:id/button2") ?: byId("android:id/button3")
        return byId("android:id/button1")?.text?.toString().equals(action, ignoreCase = true) &&
                cancel?.text?.toString().equals(context.getString(android.R.string.cancel), ignoreCase = true)
    }

    private fun AccessibilityNodeInfo.clickIn(root: AccessibilityNodeInfo): Boolean {
        var node: AccessibilityNodeInfo? = this
        while (node != null && node != root && node.packageName == SYSTEM_UI && node.windowId == root.windowId) {
            if (node.isClickable) {
                return node.isEnabled && activeWindow()?.windowId == root.windowId &&
                        node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            node = node.parent
        }
        return false
    }

    suspend fun approve(appName: String?) {
        val dialog = device.wait(Condition { prompt() }, CONSENT_MS)
            ?: consentUnavailable(appName, "No projection consent prompt for this host")
        val spinner = dialog.byId("$SYSTEM_UI:id/screen_share_mode_spinner")
        val options = dialog.byId("$SYSTEM_UI:id/screen_share_mode_options")
        val control = when {
            spinner != null && options != null -> consentUnavailable(appName, "Ambiguous SystemUI share-mode controls")
            spinner != null -> spinner
            options != null -> options
            appName != null -> consentUnavailable(appName, "SystemUI offers no qualified app-window selector")
            Build.VERSION.SDK_INT > 34 -> consentUnavailable(null, "Unrecognized SystemUI projection consent dialog")
            else -> null
        }
        val mode = if (appName == null) "entire_screen" else "single_app"
        val selected = if (control == null) {
            null
        } else {
            val prefix = if (spinner != null) "screen_share_permission_dialog_option_" else "media_projection_entry_app_permission_dialog_option_text_"
            val option = systemText(prefix + mode) ?: consentUnavailable(appName, "Missing SystemUI consent option $mode")
            if (control.exactText(option) == null) {
                if (!control.clickIn(dialog)) consentUnavailable(appName, "Could not open the share-mode selector")
                val other = systemText(prefix + if (appName == null) "single_app" else "entire_screen")
                    ?: consentUnavailable(appName, "Missing alternate SystemUI consent option")
                val popup = device.wait(Condition {
                    activeWindow()?.takeIf {
                        // A modal popup can hide its anchor from accessibility. Require both localized options.
                        it.windowId != dialog.windowId && it.window?.anchor?.let { anchor -> anchor == control } != false &&
                                it.exactText(option) != null && it.exactText(other) != null
                    }
                }, CONSENT_MS)
                if (popup?.exactText(option)?.clickIn(popup) != true) consentUnavailable(appName, "Cannot select $mode")
            }
            option
        }
        // Revalidate the same host window, mode and button together after the popup closes.
        val current = device.wait(Condition {
            prompt()?.takeIf { root ->
                root.windowId == dialog.windowId && if (control == null) {
                    root.isDisplayOnlyDialog()
                } else {
                    root.byId(control.viewIdResourceName)?.exactText(checkNotNull(selected)) != null
                }
            }
        }, CONSENT_MS)
        if (current?.byId("android:id/button1")?.clickIn(current) != true) {
            consentUnavailable(appName, "Cannot confirm this host's $mode request")
        }
        run.recordReceipt("consent=$mode selector=${control?.viewIdResourceName ?: "display-only-dialog"}")
        if (appName != null) selectAppWindow(appName)
    }

    private suspend fun selectAppWindow(appName: String) {
        val recycler = "$SYSTEM_UI:id/media_projection_recent_tasks_recycler"
        val picker = device.wait(Condition { activeWindow()?.byId(recycler) }, CONSENT_MS)
            ?: consentUnavailable(appName, "SystemUI did not expose the recent-task picker")
        if (!clickPickerCard(appName, recycler, picker.windowId)) consentUnavailable(appName, "No qualified picker card for $appName")
        val consentGranted = withTimeoutOrNull(CONSENT_MS) {
            while (run.consentGranted == null) {
                run.checkHostHealth()
                run.changes.receive()
            }
            run.consentGranted
        }
        if (consentGranted != true) {
            consentUnavailable(appName, "No positive consent result for $appName: ${run.hostFailure.get()}")
        }
        if (!device.wait(Condition { automation.windows.none { it.id == picker.windowId } }, CONSENT_MS)) {
            consentUnavailable(appName, "Picker did not close after selecting $appName")
        }
    }

    private fun clickPickerCard(appName: String, recycler: String, windowId: Int): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CONSENT_MS)
        fun currentList() = activeWindow()?.takeIf { it.windowId == windowId }?.byId(recycler)
        fun cards(list: AccessibilityNodeInfo) = list.findAccessibilityNodeInfosByText(appName).filter {
            it.isVisibleToUser && it.packageName == SYSTEM_UI && it.contentDescription?.toString() == appName
        }
        // The picker can bind a visible card before its content description is ready.
        device.wait(Condition { currentList()?.let { cards(it).isNotEmpty() } == true }, PICKER_LABEL_WAIT_MS)
        for (action in listOf(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) {
            var canScroll = true
            for (page in 0..MAX_PICKER_SCROLLS) {
                if (System.nanoTime() - deadline >= 0) return false
                val list = currentList() ?: return false
                val matches = cards(list)
                if (matches.size > 1) consentUnavailable(appName, "Picker card for $appName is ambiguous")
                matches.singleOrNull()?.let { return it.clickIn(list) }
                if (!canScroll || page == MAX_PICKER_SCROLLS) break
                canScroll = list.performAction(action)
                device.waitForIdle(PICKER_LABEL_WAIT_MS)
            }
        }
        return false
    }

    private fun consentUnavailable(appName: String?, description: String): Nothing {
        run.checkHostHealth()
        evidence.ui("consent-unqualified")
        if (appName != null) assumeTrue(description, false)
        error(description)
    }

    private companion object {
        private const val SYSTEM_UI = "com.android.systemui"
        private const val CONSENT_MS = 10_000L
        private const val PICKER_LABEL_WAIT_MS = 2_000L
        private const val MAX_PICKER_SCROLLS = 6
    }
}
