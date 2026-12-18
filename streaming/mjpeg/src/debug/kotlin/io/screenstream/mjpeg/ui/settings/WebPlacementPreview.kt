package io.screenstream.mjpeg.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import io.screenstream.mjpeg.settings.WebPageSettings
import io.screenstream.mjpeg.ui.PreviewEditorBody
import io.screenstream.mjpeg.ui.settings.webpage.StreamNamePlacementSearch
import io.screenstream.mjpeg.ui.settings.webpage.WebPagePlacementEditor

@Preview(widthDp = 320, heightDp = 540, locale = "ar", fontScale = 1.3f)
@Composable
private fun WebTitleBarPreview() {
    PreviewEditorBody {
        val info = StreamNamePlacementSearch.info
        WebPagePlacementEditor(
            title = stringResource(info.titleRes),
            description = stringResource(info.summaryRes),
            layout = WebPageSettings.DEFAULT_TITLE_LAYOUT.copy(
                position = WebPageSettings.Edge.Bottom,
                presentation = WebPageSettings.Presentation.Bar,
            ),
            defaultLayout = WebPageSettings.DEFAULT_TITLE_LAYOUT,
            onLayoutChange = {},
            onDismiss = {},
        )
    }
}
