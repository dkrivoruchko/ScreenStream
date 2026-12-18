package io.screenstream.mjpeg.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.ui.settings.SettingInfo

@Preview(widthDp = 280, locale = "ar")
@Composable
private fun DrawablePreview() {
    PreviewPane {
        Row {
            Icon(painterResource(R.drawable.mjpeg_method_24px), null)
            Icon(painterResource(R.drawable.mjpeg_icon_play_arrow), null)
            Icon(painterResource(R.drawable.mjpeg_icon_stop), null)
            Icon(painterResource(R.drawable.mjpeg_icon_arrow_forward), null)
        }
        SettingInfo(stringResource(R.string.mjpeg_pref_connection_http_port_help))
    }
}
