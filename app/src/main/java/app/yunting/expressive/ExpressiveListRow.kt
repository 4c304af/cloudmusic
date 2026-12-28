package app.yunting.expressive

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun ExpressiveListRow(
    title: String,
    subtitle: String,
    first: Boolean,
    last: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    enabled: Boolean = true,
    leadingContent: @Composable () -> Unit,
) {
    val top = if (first) 28.dp else 8.dp
    val bottom = if (last) 28.dp else 8.dp
    val colors = MaterialTheme.colorScheme
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.98f else 1f, tween(110), label = "row press")
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(topStart = top, topEnd = top, bottomEnd = bottom, bottomStart = bottom),
        color = if (active) colors.secondaryContainer else colors.surfaceContainerLow,
        interactionSource = interactions,
        modifier = modifier.fillMaxWidth().graphicsLayer {
            scaleX = scale
            scaleY = scale
        },
    ) {
        ListItem(
            headlineContent = { Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            supportingContent = subtitle.takeIf(String::isNotBlank)?.let { details ->
                { Text(details, maxLines = 2, overflow = TextOverflow.Ellipsis) }
            },
            leadingContent = leadingContent,
            trailingContent = {
                if (active) Icon(Icons.Rounded.GraphicEq, "当前歌曲")
                else Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null)
            },
            colors = ListItemDefaults.colors(
                containerColor = Color.Transparent,
                headlineColor = if (active) colors.onSecondaryContainer else colors.onSurface,
                supportingColor = if (active) colors.onSecondaryContainer else colors.onSurfaceVariant,
                trailingIconColor = if (active) colors.onSecondaryContainer else colors.onSurfaceVariant,
            ),
            modifier = Modifier.heightIn(min = 72.dp),
        )
    }
}
