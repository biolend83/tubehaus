package app.tubehaus.ui

import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.heightIn
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetState
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * Every sheet that comes up from the bottom, alike: the same soft round top (28), the same tone, a grip that
 * widens as the sheet settles open, and, given a [title], a heading in the same place with an optional
 * [count] pill beside it. Its contents come in a moment after the sheet, rising a little, so the sheet
 * doesn't arrive as one block.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Sheet(
    onDismissRequest: () -> Unit,
    sheetState: SheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    title: String? = null,
    count: String? = null,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    shape: Shape = Round(topStart = 28.dp, topEnd = 28.dp),
    /** keep clear of the video at the top: the sheet stops under it and the video is not dimmed */
    belowVideo: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val win = androidx.compose.ui.platform.LocalWindowInfo.current.containerSize
    val dens = androidx.compose.ui.platform.LocalDensity.current
    val statusTop = androidx.compose.foundation.layout.WindowInsets.statusBars.getTop(dens)
    val cap = if (belowVideo && win.height > win.width) with(dens) { (win.height - statusTop - win.width * 9 / 16).toDp() - 8.dp } else null
    val open = remember { Animatable(0f) }
    LaunchedEffect(Unit) { open.animateTo(1f, spring(0.8f, 220f)) }
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = sheetState,
        containerColor = containerColor,
        shape = shape,
        scrimColor = if (cap != null) Color.Transparent else androidx.compose.material3.BottomSheetDefaults.ScrimColor,
        dragHandle = {
            val c = MaterialTheme.colorScheme
            Box(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 6.dp), contentAlignment = Alignment.Center) {
                // the grip: narrow as the sheet starts up, its full width once it has settled
                Box(Modifier.graphicsLayer { scaleX = 0.5f + 0.5f * open.value }
                    .size(width = 40.dp, height = 5.dp).clip(CircleShape).background(c.onSurfaceVariant.copy(alpha = 0.35f)))
            }
        },
    ) {
        androidx.compose.foundation.layout.Column(Modifier.then(if (cap != null) Modifier.heightIn(max = cap) else Modifier).graphicsLayer {
            alpha = open.value
            translationY = (1f - open.value) * 24.dp.toPx()
        }) {
            if (title != null) SheetTitle(title, count)
            content()
        }
    }
}

/** a sheet's heading: bold, with what it holds counted in a small pill */
@Composable
fun SheetTitle(title: String, count: String? = null) {
    val c = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 2.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.ExtraBold)
        if (!count.isNullOrEmpty()) Box(Modifier.padding(start = 10.dp).clip(CircleShape).background(c.secondaryContainer)
            .padding(horizontal = 10.dp, vertical = 3.dp)) {
            Text(count, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = c.onSecondaryContainer)
        }
    }
}
