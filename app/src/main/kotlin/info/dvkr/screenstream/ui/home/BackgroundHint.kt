package info.dvkr.screenstream.ui.home

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.dropUnlessResumed
import info.dvkr.screenstream.R
import info.dvkr.screenstream.ui.settings.openAppDetailsSettings
import io.screenstream.core.StreamingModuleManager
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.R as CoreR

internal enum class VendorTip(@get:StringRes val messageRes: Int, val showSettings: Boolean) {
    Generic(R.string.app_background_tip, showSettings = true),
    Samsung(R.string.app_background_tip_samsung, showSettings = true),
    Huawei(R.string.app_background_tip_huawei, showSettings = false),
    Boox(R.string.app_background_tip_boox, showSettings = false),
    Unihertz(R.string.app_background_tip_unihertz, showSettings = false),
}

@Composable
internal fun BackgroundHintCard(
    state: StreamingModuleManager.State,
    description: StreamingModule.Description,
    onRestart: () -> Unit,
    onDismissVendorTip: (() -> Unit)?,
) {
    val instanceId = state.instanceId ?: return
    val context = LocalContext.current
    // A new status within Running should not trigger another system query.
    var restrictionConfirmed by remember(context, instanceId, state::class) {
        mutableStateOf(context.hasBackgroundRestriction())
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        restrictionConfirmed = context.hasBackgroundRestriction()
    }

    val failureMessage = when (state) {
        is StreamingModuleManager.State.Failed ->
            description.unavailableMessageRes ?: state.messageResource ?: R.string.app_module_error_title

        is StreamingModuleManager.State.Unresponsive ->
            description.unresponsiveMessageRes ?: R.string.app_module_error_title

        else -> null
    }
    if (restrictionConfirmed || failureMessage != null) {
        BackgroundWarningCard(
            restrictionConfirmed = restrictionConfirmed,
            failureMessage = failureMessage?.let { stringResource(it) },
            onRestart = onRestart.takeIf { failureMessage != null },
        )
    } else if (
        onDismissVendorTip != null && state is StreamingModuleManager.State.Running &&
        state.status.captureAttempt == null && state.status.error == null
    ) {
        vendorTip()?.let { VendorTipCard(onDismissVendorTip, it) }
    }
}

@Composable
internal fun VendorTipCard(onDismiss: () -> Unit, tip: VendorTip = VendorTip.Generic) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Column(Modifier.padding(start = 16.dp, top = 12.dp, end = 8.dp, bottom = 4.dp)) {
            Row(
                modifier = Modifier.padding(end = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(painterResource(R.drawable.app_icon_info), contentDescription = null, modifier = Modifier.size(24.dp))
                Text(stringResource(tip.messageRes), style = MaterialTheme.typography.bodyMedium)
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.app_action_close)) }
                if (tip.showSettings) {
                    TextButton(onClick = openSettingsAction()) { Text(stringResource(CoreR.string.core_permission_open_settings)) }
                }
            }
        }
    }
}

@Composable
internal fun BackgroundWarningCard(
    restrictionConfirmed: Boolean,
    failureMessage: String?,
    onRestart: (() -> Unit)?,
) {
    val title = if (restrictionConfirmed) stringResource(R.string.app_background_restricted_title) else failureMessage ?: return
    val advice = if (restrictionConfirmed) R.string.app_background_restricted else when (Build.MANUFACTURER.lowercase()) {
        "samsung" -> R.string.app_background_advice_samsung
        "huawei", "honor" -> R.string.app_background_advice_huawei
        else -> R.string.app_background_advice
    }
    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        ),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    painter = painterResource(if (failureMessage == null) R.drawable.app_icon_info else R.drawable.app_icon_warning),
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                )
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (restrictionConfirmed && failureMessage != null) {
                    Text(failureMessage, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                }
                Text(
                    text = stringResource(advice),
                    style = MaterialTheme.typography.bodySmall.copy(
                        lineBreak = LineBreak.Simple.copy(strategy = LineBreak.Strategy.Balanced),
                    ),
                )
            }
            BackgroundHintActions(onRestart)
        }
    }
}

private fun Context.hasBackgroundRestriction(): Boolean {
    return Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && try {
        getSystemService(ActivityManager::class.java)?.isBackgroundRestricted == true
    } catch (_: RuntimeException) {
        false
    }
}

private fun vendorTip(): VendorTip? = when (Build.BRAND.lowercase()) {
    "oneplus", "oppo", "vivo", "xiaomi", "redmi", "poco", "realme", "iqoo", "motorola", "tecno", "infinix", "itel",
    "nubia", "redmagic", "zte", "sony", "lenovo", "asus", "meizu", "blackview" -> VendorTip.Generic

    "samsung" -> VendorTip.Samsung
    "huawei", "honor" -> VendorTip.Huawei
    "onyx", "boox" -> VendorTip.Boox
    "unihertz" -> VendorTip.Unihertz
    else -> null
}

@Composable
private fun openSettingsAction(): () -> Unit {
    val context = LocalContext.current
    return dropUnlessResumed {
        if (!context.openAppDetailsSettings()) {
            Toast.makeText(context, R.string.app_module_error_title, Toast.LENGTH_SHORT).show()
        }
    }
}

@Composable
private fun BackgroundHintActions(onRestart: (() -> Unit)?) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val button = Modifier
            .weight(1f)
            .fillMaxHeight()
        val padding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
        Button(onClick = openSettingsAction(), modifier = button, contentPadding = padding) {
            Text(stringResource(CoreR.string.core_permission_open_settings), textAlign = TextAlign.Center)
        }
        if (onRestart != null) {
            Button(onClick = onRestart, modifier = button, contentPadding = padding) {
                Text(stringResource(R.string.app_module_error_restart), textAlign = TextAlign.Center)
            }
        }
    }
}
