package info.dvkr.screenstream.ui.home

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import io.screenstream.mjpeg.R as MjpegR

@Preview(name = "With error detail · EN", widthDp = 388, locale = "en")
@Preview(name = "With error detail · RU 130%", widthDp = 388, locale = "ru", fontScale = 1.3f)
@Preview(name = "With error detail · UR 130%", widthDp = 388, locale = "ur", fontScale = 1.3f)
@Preview(name = "With error detail, narrow · RU 200%", widthDp = 256, locale = "ru", fontScale = 2f)
@Composable
private fun ModuleRecoveryCardWithErrorDetailPreview() {
    MaterialTheme {
        ModuleRecoveryCard(onRestart = {}, errorDetail = stringResource(MjpegR.string.mjpeg_error_start_invalid_request))
    }
}

@Preview(name = "Without error detail, wide · EN", widthDp = 640, locale = "en")
@Composable
private fun ModuleRecoveryCardWithoutErrorDetailPreview() {
    MaterialTheme {
        ModuleRecoveryCard(onRestart = {}, errorDetail = null)
    }
}

@Preview(name = "Default message, short pane · EN 130%", widthDp = 360, heightDp = 220, locale = "en", fontScale = 1.3f)
@Composable
private fun ModuleUnavailableContentWithDefaultMessagePreview() {
    MaterialTheme {
        ModuleUnavailableContent(onRestart = {}, message = null, modifier = Modifier.fillMaxSize())
    }
}
