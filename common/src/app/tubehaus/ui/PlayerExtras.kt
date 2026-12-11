package app.tubehaus.ui

import app.tubehaus.engine.Sys
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tubehaus.data.PictureFx
import kotlinx.coroutines.launch

/** each window's Volume boost (1 = off): not kept, so TubeHaus never starts louder than its slider */
private val boosts = mutableStateMapOf<AppState, Float>()
private val BOOSTS = listOf(1f, 1.25f, 1.5f, 2f)

/** the picture's ready-made looks (the Picture button's menu) */
private val LOOKS = listOf(
    "Normal" to PictureFx(),
    "Vivid" to PictureFx(contrast = 15, saturation = 40, sharpness = 20),
    "Cinema" to PictureFx(contrast = 20, saturation = -15, gamma = -10),
    "Brighter" to PictureFx(brightness = 15, gamma = 25),
    "Black and white" to PictureFx(saturation = -100, contrast = 10),
)

/**
 * The computer's extra buttons on the video's bar, left of Cast: speed, screenshot, picture and volume boost,
 * each one shown only when switched on in Settings → Player & playback → Buttons on the video.
 */
@Composable
fun PlayerExtras(app: AppState, st: PlayerState, iconSize: Int = 26) {
    playerExtraButtons(app, st, iconSize).forEach { androidx.compose.runtime.key(it.key) { it.content() } }
}

/** the same buttons one by one, so a narrow bar can move them into its ⋮ menu one at a time */
@Composable
fun playerExtraButtons(app: AppState, st: PlayerState, iconSize: Int = 26): List<BarItem> {
    if (app.platform.tv || app.casting.link != null) return emptyList()
    val set by app.store.settings.state.collectAsState()
    val accent = MaterialTheme.colorScheme.primary
    val p = app.player
    return buildList {
        // speed: phones have it in the settings sheet and under a held finger already
        if (set.btnSpeed && !app.platform.touch) add(BarItem("speed") { SpeedButton(app, st) })
        if (set.btnShot && p.canScreenshot) add(BarItem("shot") { ShotButton(app, iconSize) })
        if (set.btnPicture && p.canPicture) add(BarItem("picture") { PictureButton(app, set.picture, iconSize, accent) })
        if (set.btnBoost && p.canBoost) add(BarItem("boost") { BoostButton(app, iconSize, accent) })
    }
}

/** the Picture filter and the boost follow Settings: a button switched off takes its effect away too (App.kt) */
@Composable
fun PlayerExtrasEffects(app: AppState) {
    val set by app.store.settings.state.collectAsState()
    val fx = if (set.btnPicture) set.picture else PictureFx()
    if (app.player.canPicture) LaunchedEffect(fx) { app.player.setPicture(fx) }
    if (app.player.canBoost) LaunchedEffect(set.btnBoost) { if (!set.btnBoost) { boosts.remove(app); app.player.setBoost(1f) } }
}

/** the speed: the wheel over it turns it 0.1x a notch (0.1x to 4x), a click puts it back to 1x */
@Composable
private fun SpeedButton(app: AppState, st: PlayerState) {
    val wheel = Modifier.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val e = awaitPointerEvent()
                if (e.type != PointerEventType.Scroll) continue
                val dy = e.changes.firstOrNull()?.scrollDelta?.y ?: 0f
                if (dy == 0f) continue
                // a step a scroll, as before; quick ones go on from the last one (askSpeed)
                askSpeed(app) { wheelSpeedStep(it, if (dy > 0) -1 else 1) }
                e.changes.forEach { it.consume() }
            }
        }
    }
    val label = ((kotlin.math.round(st.speed * 100) / 100f).toString().removeSuffix(".0")) + "x"
    Text(
        label, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(horizontal = 4.dp).then(wheel).clip(CircleShape).background(Color(0x33FFFFFF))
            // always, and as a step: right after quick steps the speed shown may not be the player's yet, and a key
            // pressed at once goes on from 1x while the player still reports the speed from before the click
            .clickable { askSpeed(app) { 1f } }.padding(horizontal = 10.dp, vertical = 4.dp),
    )
}

/** the speed button's wheel: a notch up ([dir] 1) or down from [from], in tenths (so 1.1 stays 1.1 and not 1.0999) */
internal fun wheelSpeedStep(from: Float, dir: Int): Float = (kotlin.math.round(from * 10) + dir).coerceIn(1f, 40f) / 10f

/** the video's picture saved with the pictures and copied (the Screenshot button, the video's right-click menu) */
internal suspend fun takeScreenshot(app: AppState) {
    val title = (app.playback.video?.title ?: "TubeHaus").replace(Regex("""[\\/:*?"<>|]"""), "").trim().take(60).ifEmpty { "TubeHaus" }
    // the local date and time; common code has no date formatter (Kotlin/Native)
    val sec = Sys.nowMs() / 1000
    val at = Sys.today() + " " + listOf(Sys.hour().toLong(), sec % 3600 / 60, sec % 60).joinToString(".") { it.toString().padStart(2, '0') }
    // the player writes it in the cache; the platform keeps it with the pictures and copies it
    val tmp = (app.platform.cacheDir / "screenshot.png").toString()
    val kept = if (app.player.screenshot(tmp)) app.platform.saveScreenshot(tmp, "$title $at") else null
    if (kept != null) app.toast(tr("Screenshot saved and copied"), tr(app.platform.screenshotOpen)) { app.platform.openScreenshot(kept) }
    else app.toast(tr("Couldn't take a screenshot"))
}

@Composable
private fun ShotButton(app: AppState, iconSize: Int) {
    val scope = rememberCoroutineScope { Quiet }
    var busy by remember { mutableStateOf(false) }
    IconButton(onClick = {
        if (busy) return@IconButton
        busy = true
        scope.launch { takeScreenshot(app); busy = false }
    }) { Icon(Sym.PhotoCamera.outline, tr("Screenshot"), tint = Color.White, modifier = Modifier.size(iconSize.dp)) }
}

@Composable
private fun PictureButton(app: AppState, fx: PictureFx, iconSize: Int, accent: Color) {
    var open by remember { mutableStateOf(false) }
    fun put(f: PictureFx) = app.store.settings.update { it.copy(picture = f) }
    Box {
        IconButton(onClick = { open = true }) {
            Icon(if (fx.plain) Sym.BrightnessMedium.outline else Sym.BrightnessMedium.fill, tr("Picture"),
                tint = if (fx.plain) Color.White else accent, modifier = Modifier.size(iconSize.dp))
        }
        // the button sits on the video's left-to-right bar; its menu reads in the app's direction (#390)
        AppDirection { DropdownMenu(open, { open = false }) {
            Column(Modifier.width(280.dp).padding(horizontal = 16.dp, vertical = 4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(tr("Picture"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    TextButton(onClick = { put(PictureFx()) }, enabled = !fx.plain) { Text(tr("Reset")) }
                }
                Row(Modifier.padding(bottom = 4.dp)) {
                    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(6.dp),
                        verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(6.dp)) {
                        for ((name, look) in LOOKS) {
                            val on = fx == look
                            Text(tr(name), fontSize = 13.sp,
                                color = if (on) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.clip(CircleShape).background(if (on) accent else MaterialTheme.colorScheme.surfaceVariant)
                                    .clickable { put(look) }.padding(horizontal = 12.dp, vertical = 5.dp))
                        }
                    }
                }
                HorizontalDivider(Modifier.padding(vertical = 6.dp))
                Knob(tr("Brightness"), fx.brightness, -100..100) { v -> put(fx.copy(brightness = v)) }
                Knob(tr("Contrast"), fx.contrast, -100..100) { v -> put(fx.copy(contrast = v)) }
                Knob(tr("Colour"), fx.saturation, -100..100) { v -> put(fx.copy(saturation = v)) }
                Knob(tr("Shadows"), fx.gamma, -100..100) { v -> put(fx.copy(gamma = v)) }
                Knob(tr("Sharpness"), fx.sharpness, 0..100) { v -> put(fx.copy(sharpness = v)) }
            }
        } }
    }
}

@Composable
private fun Knob(label: String, value: Int, range: IntRange, onChange: (Int) -> Unit) {
    Column {
        Row {
            Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Text(if (value > 0 && range.first < 0) "+$value" else "$value", style = MaterialTheme.typography.bodySmall)
        }
        Slider(value.toFloat(), { v -> val n = (kotlin.math.round(v / 5) * 5).toInt(); if (n != value) onChange(n) },
            valueRange = range.first.toFloat()..range.last.toFloat())
    }
}

@Composable
private fun BoostButton(app: AppState, iconSize: Int, accent: Color) {
    var open by remember { mutableStateOf(false) }
    val now = boosts[app] ?: 1f
    Box {
        IconButton(onClick = { open = true }) {
            Box(contentAlignment = Alignment.Center) {
                Icon(Sym.VolumeUp.fill, tr("Volume boost"), tint = if (now > 1f) accent else Color.White, modifier = Modifier.size(iconSize.dp))
                Text("+", color = if (now > 1f) accent else Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.align(Alignment.TopEnd).padding(start = 18.dp))
            }
        }
        AppDirection { DropdownMenu(open, { open = false }) {
            Text(tr("Volume boost"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
            for (x in BOOSTS) DropdownMenuItem(
                text = { Text("${(x * 100).toInt()}%", fontWeight = if (x == now) FontWeight.Bold else null) },
                onClick = { if (x == 1f) boosts.remove(app) else boosts[app] = x; app.player.setBoost(x); open = false },
            )
        } }
    }
}

/**
 * Autoplay on the video, as on YouTube: a small switch left of the other buttons. The same setting as
 * Player & playback → Autoplay; Calm mode keeps it off, and switching it on ends Calm mode there too (#186).
 */
@Composable
fun AutoplaySwitch(app: AppState, scale: Float = 1f) {
    if (app.platform.tv || app.casting.link != null) return
    val set by app.store.settings.state.collectAsState()
    val on = set.autoplay && !set.calm
    val accent = MaterialTheme.colorScheme.primary
    val knob by androidx.compose.animation.core.animateDpAsState(if (on) 14.dp else 0.dp)
    Box(
        Modifier.padding(horizontal = 6.dp).size((36 * scale).dp, (24 * scale).dp)
            .clip(CircleShape)
            .clickable {
                val next = !on
                app.store.settings.update { it.copy(autoplay = next, calm = if (next) false else it.calm) }
                app.toast(tr(if (next) "Autoplay is on" else "Autoplay is off"))
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        // the track, and the knob with play or pause on it
        Box(Modifier.size((34 * scale).dp, (12 * scale).dp).clip(CircleShape).background(if (on) accent.copy(alpha = 0.6f) else Color(0x80FFFFFF)))
        Box(
            Modifier.padding(start = knob * scale).size((20 * scale).dp).clip(CircleShape).background(if (on) Color.White else Color(0xFFE0E0E0)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(if (on) Sym.PlayArrow.fill else Sym.Pause.fill, tr("Autoplay"), tint = Color.Black, modifier = Modifier.size((14 * scale).dp))
        }
    }
}
