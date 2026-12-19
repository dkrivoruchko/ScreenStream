package info.dvkr.screenstream.ui.home

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.window.core.layout.WindowSizeClass
import io.screenstream.core.module.StreamingModule
import io.screenstream.mjpeg.R as MjpegR

@Preview(name = "Stacked method selector · EN", widthDp = 360, locale = "en")
@Preview(name = "Inline method selector · UR 130%", widthDp = 600, locale = "ur", fontScale = 1.3f)
@Composable
private fun AppHeaderWithMjpegPreview() {
    val mjpegDescription = StreamingModule.Description(
        iconRes = MjpegR.drawable.mjpeg_method_24px,
        titleRes = MjpegR.string.mjpeg_method_title,
        summaryRes = MjpegR.string.mjpeg_method_summary,
        introRes = MjpegR.string.mjpeg_method_intro,
        conditionsRes = MjpegR.string.mjpeg_method_conditions,
        benefitsRes = MjpegR.array.mjpeg_method_benefits,
        thingsToKnowRes = MjpegR.array.mjpeg_method_things_to_know,
    )

    MaterialTheme {
        Surface {
            BoxWithConstraints {
                AppHeader(
                    streamingModuleDescription = mjpegDescription,
                    methodSelectionEnabled = true,
                    inlineMethodSelector = maxWidth >= WindowSizeClass.WIDTH_DP_MEDIUM_LOWER_BOUND.dp,
                    onChooseMethod = {},
                    onOpenSettings = {},
                    onOpenAbout = {},
                    onRequestExit = {},
                    modifier = Modifier.padding(horizontal = 12.dp),
                )
            }
        }
    }
}
