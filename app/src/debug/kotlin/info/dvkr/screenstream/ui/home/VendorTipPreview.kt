package info.dvkr.screenstream.ui.home

import android.content.res.Configuration.UI_MODE_NIGHT_NO
import android.content.res.Configuration.UI_MODE_NIGHT_YES
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import info.dvkr.screenstream.ui.AppPreviewTheme
import info.dvkr.screenstream.ui.ModuleStatusPanePreview
import io.screenstream.core.StreamingModuleManager.State
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModule.Ui
import io.screenstream.mjpeg.ui.MjpegStatusPreviewContent

private val instance = StreamingModule.InstanceId(StreamingModule.Id("MJPEG"))
private val standby = StreamingModule.Status(isStreaming = false, hasConsumer = false, captureAttempt = null, error = null)

@Preview(name = "MJPEG · Vendor tip · Light", widthDp = 384, heightDp = 880, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "MJPEG · Vendor tip · Dark", widthDp = 384, heightDp = 880, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun VendorTipPreview() {
    val state = State.Running(instance, standby)
    AppPreviewTheme { settingsContext ->
        MjpegStatusPreviewContent(state, settingsContext) { manager, ui ->
            // Render the production card at the start of the pane independently of the preview device's brand.
            val tip = Ui.Section("vendor-tip", Ui.Section.Role.Overview) { VendorTipCard(onDismiss = {}) }
            val readyUi = requireNotNull(ui)
            val previewUi = object : Ui by readyUi {
                override val sections = listOf(tip) + readyUi.sections
            }
            ModuleStatusPanePreview(state, manager, previewUi) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp, bottom = 8.dp)
                        .height(60.dp)
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("Ad placeholder", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Preview(name = "Vendor tips · Light", widthDp = 384, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "Vendor tips · Dark", widthDp = 384, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun VendorTipVariantsPreview() {
    AppPreviewTheme {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((label, tip) in listOf(
                "Samsung" to VendorTip.Samsung,
                "Huawei / HONOR" to VendorTip.Huawei,
                "BOOX" to VendorTip.Boox,
                "Unihertz" to VendorTip.Unihertz,
            )) {
                Text(label, style = MaterialTheme.typography.titleSmall)
                VendorTipCard(onDismiss = {}, tip = tip)
            }
        }
    }
}
