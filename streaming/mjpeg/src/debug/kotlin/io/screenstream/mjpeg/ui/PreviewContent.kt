package io.screenstream.mjpeg.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.screenstream.core.module.StreamingModule.Ui.ModalHost

@Composable
internal fun MjpegPreviewTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
        Surface(color = MaterialTheme.colorScheme.background, content = content)
    }
}

@Composable
internal fun PreviewPane(content: @Composable ColumnScope.() -> Unit) {
    MjpegPreviewTheme {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            content = content,
        )
    }
}

// The app owns the heading and window. Each editor preview bounds its own scrolling content with heightDp.
@Composable
internal fun PreviewEditorBody(content: @Composable () -> Unit) {
    MjpegPreviewTheme {
        ModalHost.Provide(PreviewBodyHost, content)
    }
}

private object PreviewBodyHost : ModalHost {
    @Composable
    override fun Modal(title: String, onDismissRequest: () -> Unit, content: @Composable () -> Unit) {
        content()
    }

    @Composable
    override fun ContentDialog(onDismissRequest: () -> Unit, content: @Composable () -> Unit) {
        content()
    }
}
