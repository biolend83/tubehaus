package app.tubehaus.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.StateFlow

/*
 * The player tells its position several times a second. A part of the screen that reads the whole state is worked out
 * anew each time, however little of it shows the time: for the ones that only ask whether it plays, that was work for
 * nothing all through a video (and the battery's).
 */

/** the player's state without its clock: positionMs and bufferedMs are 0 here */
@Composable
internal fun StateFlow<PlayerState>.calmState(): State<PlayerState> {
    val all = collectAsState()
    return remember(all) { derivedStateOf { all.value.copy(positionMs = 0, bufferedMs = 0) } }
}

/** what [of] makes of the position (the chapter playing, the line being said): read again only when that changes */
@Composable
internal fun <T> StateFlow<PlayerState>.atPosition(vararg keys: Any?, of: (Long) -> T): State<T> {
    val all = collectAsState()
    return remember(all, *keys) { derivedStateOf { of(all.value.positionMs) } }
}

/** how far the video has played as a line in [modifier]'s box, from the left in every language (#390): only drawn again */
@Composable
internal fun PlayedLine(app: AppState, modifier: Modifier, color: Color, round: Dp = 0.dp) {
    val all = app.player.state.collectAsState()
    Box(modifier.drawBehind {
        val st = all.value
        if (st.durationMs <= 0) return@drawBehind
        // live at the edge: full, as the seek bar shows it
        val edge = app.playback.video?.live == true && st.durationMs - st.positionMs < 30_000
        val part = if (edge) 1f else (st.positionMs.toFloat() / st.durationMs).coerceIn(0f, 1f)
        val r = round.toPx()
        drawRoundRect(color, size = Size(size.width * part, size.height), cornerRadius = CornerRadius(r, r))
    })
}
