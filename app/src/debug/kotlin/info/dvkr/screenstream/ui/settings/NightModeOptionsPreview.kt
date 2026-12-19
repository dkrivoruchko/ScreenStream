package info.dvkr.screenstream.ui.settings

import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview

@Preview(name = "Follow system · DE 130%", widthDp = 360, locale = "de", fontScale = 1.3f)
@Composable
private fun NightModeOptionsFollowSystemPreview() {
    MaterialTheme {
        NightModeOptions(
            nightMode = AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM,
            menuExpanded = false,
            onOpenMenu = {},
            onDismissMenu = {},
            onNightModeSelect = {},
        )
    }
}
