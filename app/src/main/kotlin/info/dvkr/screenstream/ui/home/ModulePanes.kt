package info.dvkr.screenstream.ui.home

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.nonInteractiveScrollbar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import info.dvkr.screenstream.R
import info.dvkr.screenstream.ui.AdaptiveAppModal
import info.dvkr.screenstream.ui.AppDialog
import io.screenstream.core.StreamingModuleManager
import io.screenstream.core.module.StreamingModule

@Composable
internal fun PrimaryModulePane(
    streamingModuleManager: StreamingModuleManager,
    streamingModuleManagerState: StreamingModuleManager.State,
    streamingModuleUi: StreamingModule.Ui?,
    streamingModuleUiSections: List<StreamingModule.Ui.Section>,
    scrollState: ScrollState,
    dialogBounds: DpRect?,
    showSettings: Boolean,
    shortHeader: (@Composable () -> Unit)?,
    modifier: Modifier,
    fixedHeaderModifier: Modifier,
) {
    val state = streamingModuleManagerState
    val instanceId = state.instanceId
    val moduleUi = streamingModuleUi.takeUnless { state is StreamingModuleManager.State.Failed }
    Column(modifier.clipToBounds()) {
        if (moduleUi == null && shortHeader != null) {
            Box(fixedHeaderModifier) {
                shortHeader()
            }
        }

        if (instanceId == null) {
            if (state == StreamingModuleManager.State.Opening) {
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(stringResource(R.string.app_stream_switching_modes))
                }
            }
            return@Column
        }

        val restart = { streamingModuleManager.restartModule(instanceId) }
        val description = when (state) {
            is StreamingModuleManager.State.Unresponsive, is StreamingModuleManager.State.Failed ->
                streamingModuleManager.modules.firstOrNull { it.id == instanceId.moduleId }?.description

            else -> null
        }
        if (moduleUi == null) {
            val messageRes = if (state is StreamingModuleManager.State.Failed) {
                description?.unavailableMessageRes ?: state.messageResource
            } else {
                null
            }
            ModuleUnavailableContent(
                onRestart = restart,
                message = messageRes?.let { stringResource(it) },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            )
            return@Column
        }

        val runningError = if (state is StreamingModuleManager.State.Running) state.status.error else null
        key(instanceId) {
            val scrollbar = scrollState.scrollIndicatorState?.let { indicator ->
                Modifier.nonInteractiveScrollbar(
                    state = indicator,
                    orientation = Orientation.Vertical,
                    thumbMaxLengthFraction = 1f,
                    crossAxisTrackInset = 4.dp,
                )
            } ?: Modifier

            val background = MaterialTheme.colorScheme.background
            StreamingModule.Ui.ModalHost.Provide(PaneModalHost(dialogBounds)) {
                Scaffold(
                    modifier = Modifier
                        .fillMaxSize()
                        .then(scrollbar),
                    containerColor = Color.Transparent,
                    contentColor = LocalContentColor.current,
                    contentWindowInsets = WindowInsets(0, 0, 0, 0),
                    bottomBar = {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .background(Brush.verticalGradient(listOf(background.copy(alpha = 0f), background.copy(alpha = 0.9f))))
                                // Block taps on settings behind the entire fade, including the button margins.
                                .pointerInput(Unit) {}
                                .padding(vertical = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            moduleUi.CaptureActionButton(
                                allowStart = state !is StreamingModuleManager.State.Unresponsive,
                                modifier = Modifier.padding(horizontal = 12.dp),
                            )
                        }
                    },
                ) { padding ->
                    PrimaryScrollColumn(scrollState, padding) {
                        shortHeader?.invoke()
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .padding(
                                    start = 12.dp,
                                    top = if (shortHeader != null) 12.dp else 4.dp,
                                    end = 12.dp,
                                    bottom = 4.dp,
                                ),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            when {
                                state is StreamingModuleManager.State.Unresponsive -> ModuleRecoveryCard(
                                    onRestart = restart,
                                    errorDetail = description?.unresponsiveMessageRes?.let { stringResource(it) },
                                )

                                runningError is StreamingModule.Status.Error.Visible -> ModuleRecoveryCard(
                                    onRestart = restart.takeIf { runningError.offersRestart },
                                    errorDetail = runningError.messageRes?.let { stringResource(it) },
                                )
                            }
                            streamingModuleUiSections.forEach {
                                if (showSettings || it.role == StreamingModule.Ui.Section.Role.Overview) it.content()
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PrimaryScrollColumn(
    scrollState: ScrollState,
    padding: PaddingValues,
    content: @Composable () -> Unit,
) {
    val inherited = LocalBringIntoViewSpec.current
    val density = LocalDensity.current
    val scrollSpec = remember(inherited, padding, density) {
        object : BringIntoViewSpec by inherited {
            override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
                val actionHeight = with(density) { padding.calculateBottomPadding().roundToPx() }
                return inherited.calculateScrollDistance(offset, size, (containerSize - actionHeight).coerceAtLeast(0f))
            }
        }
    }
    // Only the outer scroll area needs to keep focus above the capture action.
    CompositionLocalProvider(LocalBringIntoViewSpec provides scrollSpec) {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .padding(padding),
        ) {
            CompositionLocalProvider(LocalBringIntoViewSpec provides inherited, content = content)
        }
    }
}

@Composable
internal fun ModuleSettingsPane(
    streamingModuleUiSections: List<StreamingModule.Ui.Section>,
    scrollState: ScrollState,
    dialogBounds: DpRect?,
    modifier: Modifier,
) {
    val scrollbar = scrollState.scrollIndicatorState?.let { indicator ->
        Modifier.nonInteractiveScrollbar(
            state = indicator,
            orientation = Orientation.Vertical,
            thumbMaxLengthFraction = 1f,
            crossAxisTrackInset = 4.dp,
        )
    } ?: Modifier

    StreamingModule.Ui.ModalHost.Provide(PaneModalHost(dialogBounds)) {
        Column(
            modifier.padding(start = 12.dp, top = 4.dp, end = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            streamingModuleUiSections.forEach { if (it.role == StreamingModule.Ui.Section.Role.SettingsSearch) it.content() }
            Column(
                Modifier
                    .fillMaxSize()
                    .then(scrollbar)
                    .verticalScroll(scrollState)
                    .padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                streamingModuleUiSections.forEach { if (it.role == StreamingModule.Ui.Section.Role.Settings) it.content() }
            }
        }
    }
}

private data class PaneModalHost(val dialogBounds: DpRect?) : StreamingModule.Ui.ModalHost {
    @Composable
    override fun Modal(title: String, onDismissRequest: () -> Unit, content: @Composable () -> Unit) {
        AdaptiveAppModal(title = title, onDismissRequest = onDismissRequest, dialogBounds = dialogBounds, content = content)
    }

    @Composable
    override fun ContentDialog(onDismissRequest: () -> Unit, content: @Composable () -> Unit) {
        AppDialog(title = null, onDismissRequest = onDismissRequest, dialogBounds = dialogBounds, content = content)
    }
}
