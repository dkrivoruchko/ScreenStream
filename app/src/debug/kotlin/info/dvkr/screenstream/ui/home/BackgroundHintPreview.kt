package info.dvkr.screenstream.ui.home

import android.content.res.Configuration.UI_MODE_NIGHT_YES
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import info.dvkr.screenstream.R
import info.dvkr.screenstream.ui.AppPreviewTheme

@Preview(name = "Background restricted", widthDp = 360, locale = "en")
@Preview(name = "Background restricted dark", widthDp = 360, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Composable
private fun BackgroundRestrictedPreview() {
    AppPreviewTheme {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BackgroundWarningCard(restrictionConfirmed = true, failureMessage = null, onRestart = null)
            BackgroundWarningCard(
                restrictionConfirmed = true,
                failureMessage = stringResource(R.string.app_module_error_title),
                onRestart = {},
            )
        }
    }
}
