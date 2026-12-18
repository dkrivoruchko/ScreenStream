package io.screenstream.mjpeg.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.EaseInOutCubic
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.screenstream.mjpeg.R

@Composable
internal fun ExpandableCard(
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    headerContent: @Composable BoxScope.() -> Unit,
    modifier: Modifier = Modifier,
    contentModifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    ElevatedCard(modifier = modifier) {
        val expansionStateDescription = stringResource(if (expanded) R.string.mjpeg_expanded else R.string.mjpeg_collapsed)
        val dividerAlpha = animateFloatAsState(
            targetValue = if (expanded) 1F else 0F,
            animationSpec = tween(easing = EaseInOutCubic),
            label = "ExpandableCardAlpha",
        )
        val chevronRotation = animateFloatAsState(
            targetValue = when {
                !expanded -> 0F
                LocalLayoutDirection.current == LayoutDirection.Rtl -> -90F
                else -> 90F
            },
            animationSpec = tween(easing = EaseInOutCubic),
            label = "ExpandableCardRotation",
        )

        Box(
            modifier = Modifier
                .clickable(role = Role.Button) { onExpandedChange(!expanded) }
                .semantics { stateDescription = expansionStateDescription }
                .defaultMinSize(minHeight = 48.dp)
                .fillMaxWidth(),
        ) {
            headerContent()

            HorizontalDivider(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .graphicsLayer { alpha = dividerAlpha.value },
            )

            Icon(
                painter = painterResource(R.drawable.mjpeg_icon_chevron),
                contentDescription = null,
                modifier = Modifier
                    .padding(start = 8.dp)
                    .graphicsLayer { rotationZ = chevronRotation.value }
                    .align(Alignment.CenterStart),
            )
        }
        AnimatedVisibility(visible = expanded) {
            Column(modifier = contentModifier, content = content)
        }
    }
}
