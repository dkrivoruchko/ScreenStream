package info.dvkr.screenstream.ui.home

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import io.screenstream.mjpeg.R as MjpegR

@Preview(name = "RU 130%", widthDp = 388, locale = "ru", fontScale = 1.3f)
@Preview(name = "RU narrow 200%", widthDp = 256, locale = "ru", fontScale = 2f)
@Preview(name = "UR 130%", widthDp = 388, locale = "ur", fontScale = 1.3f)
@Preview(name = "EN", widthDp = 388, locale = "en")
@Composable
private fun ModuleRecoveryCardPreview() {
    MaterialTheme {
        ModuleRecoveryCard(onRestart = {}, errorDetail = stringResource(MjpegR.string.mjpeg_error_start_invalid_request))
    }
}

@Preview(name = "Wide without details", widthDp = 640, locale = "en")
@Composable
private fun ModuleRecoveryCardWithoutDetailsPreview() {
    MaterialTheme {
        ModuleRecoveryCard(onRestart = {}, errorDetail = null)
    }
}
