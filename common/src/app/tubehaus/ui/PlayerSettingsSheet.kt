package app.tubehaus.ui

import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.shape.CircleShape
import app.tubehaus.engine.YouTube
import androidx.compose.ui.layout.layout
import app.tubehaus.engine.Sys
import app.tubehaus.engine.Video
import androidx.compose.ui.input.key.key
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Quality, speed, audio track, captions, loop, sleep timer, ambient mode and stats for nerds:
 * a sheet on phones, a menu on the desktop.
 */
@Composable
internal fun ColumnScope.SettingsPages(app: AppState, pageState: androidx.compose.runtime.MutableState<String>? = null, dismiss: () -> Unit) {
    val player = app.player
    val st by player.state.calmState()
    val own = remember { mutableStateOf("") }
    var page by (pageState ?: own)
    when (page) {
        "" -> {
            val pb = app.playback
            val codec = app.store.settings.state.collectAsState().value.codec
            val families = pb.stream?.video?.map { it.codecFamily }?.distinct().orEmpty()
            SheetHeader(tr("Video"))
            SheetGroup(app) {
            // on Auto, what is playing now: "Auto (720p)"
            val nowH = pb.stream?.video?.firstOrNull { it.itag == st.videoItag }?.height ?: 0
            SheetRow(Sym.HighQuality.outline, tr("Quality"), (if (st.height > 0) "${st.height}p" else if (nowH > 0) tr("Auto") + " (${nowH}p)" else autoLabel(app)) + codecName(codec).let { if (it.isEmpty()) "" else " · $it" }) { page = "q" }
            if (families.size > 1) SheetRow(Sym.Tune.outline, tr("Video codec"), codecName(codec).ifEmpty { tr("Auto") }) { page = "k" }
            if (YouTube.methods.isNotEmpty()) {
                SheetRow(Sym.Tune.outline, tr("Playback method"), methodName(app.store.settings.state.collectAsState().value.playMethod) +
                    (pb.stream?.client?.let { c -> if (app.store.settings.value.playMethod.isEmpty() && c.isNotEmpty()) " · " + methodName(c) else "" } ?: "")) { page = "m" }
            }
            if (st.audioTracks.size > 1) {
                SheetRow(Sym.VolumeUp.outline, tr("Audio track"), st.audioTracks.firstOrNull { it.first == st.audioTrack }?.second ?: "") { page = "a" }
            }
            if (app.platform.name == "android") {
                val ambient = app.store.settings.state.collectAsState().value.ambient
                SheetRow(Sym.BrightnessMedium.outline, tr("Ambient mode"), tr(if (ambient) "On" else "Off")) {
                    app.store.settings.update { it.copy(ambient = !ambient) }
                }
            }
            if (!app.playback.stream?.captions.isNullOrEmpty()) {
                SheetRow(Sym.ClosedCaption.fill, tr("Captions"), st.captions?.let { c -> st.captionsTranslated?.let { l -> tr("Auto-translate") + " (" + langName(l) + ")" } ?: c.name } ?: tr("Off")) { page = "c" }
                if (!pb.music && !app.platform.tv) SheetRow(Sym.Transcript.outline, tr("Transcript"), "") { pb.transcriptAsked = true; dismiss() }
            }
            if (!pb.music && app.platform.canSpeak && !pb.stream?.captions.isNullOrEmpty())
                SheetRow(Sym.VolumeUp.outline, tr("Voice-over"), if (pb.voice.on) langName(pb.voice.lang()) else tr("Off")) { page = "v" }
            }
            SheetHeader(tr("Playback"))
            SheetGroup(app) {
            SheetRow(Sym.Speed.outline, tr("Speed"), if (st.speed == 1f) tr("Normal") else "${st.speed}x") { page = "s" }
            if (app.fullscreen && !pb.music) SheetRow(Sym.Fullscreen.outline, tr("Fit to screen"), fitName(pb)) { page = "f" }
            if (app.fullscreen && app.platform.touch) SheetRow(Sym.Lock.outline, tr("Lock screen"), "") { pb.locked = true; dismiss(); app.toast(tr("Screen locked")) }
            // darker than the system lets go, or black as if off, while the sound plays on (for listening in bed, on a TV)
            if (!pb.music) SheetRow(Sym.BrightnessMedium.fill, tr("Dim screen"), if (pb.dim > 0f) "${(pb.dim * 100).toInt()}%" else tr("Off")) { page = "d" }
            val sb = app.store.settings.state.collectAsState().value
            if (!pb.music && sb.sponsor && pb.channel.isNotEmpty()) {
                val keep = pb.channel in sb.sponsorKeep
                SheetRow(Sym.SkipNext.outline, tr("Skip sponsors on this channel"), tr(if (keep) "Off" else "On")) {
                    app.store.settings.update { it.copy(sponsorKeep = if (keep) it.sponsorKeep - pb.channel else it.sponsorKeep + pb.channel) }
                }
            }
            SheetRow(Sym.Replay.outline, tr("Loop video"), tr(if (pb.loop) "On" else "Off")) { pb.loopVideo(!pb.loop); dismiss() }
            // the sound alone: the picture isn't loaded at all (#240)
            if (!pb.music && pb.stream?.audio?.isNotEmpty() == true) SheetRow(Sym.Music.outline, tr("Audio only"), tr(if (pb.soundOnly) "On" else "Off")) { pb.setAudioOnly(!pb.soundOnly); dismiss() }
            SheetRow(Sym.SwapVert.outline, tr("A-B repeat"), when {
                pb.abB > 0 -> durationMs(pb.abA) + "–" + durationMs(pb.abB)
                pb.abA >= 0 -> "A " + durationMs(pb.abA)
                else -> tr("Off")
            }) { pb.abStep(); dismiss() }
            SheetRow(Sym.WatchLater.outline, tr("Sleep timer"), when {
                pb.sleepAt == Playback.END -> tr("End of video")
                pb.sleepAt == Playback.CHAPTER -> tr("End of chapter")
                pb.sleepAt > 0 -> tr("{n} min left").replace("{n}", "${((pb.sleepAt - Sys.nowMs()) / 60_000 + 1)}")
                else -> tr("Off")
            }) { page = "t" }
            if (player.canSound) {
                val ss = app.store.settings.state.collectAsState().value
                SheetRow(Sym.Tune.outline, tr("Sound & equalizer"), when {
                    ss.eqOn && (pb.music || ss.soundVideo) -> tr(presetName(presetOf(eqGains(ss))))
                    ss.soundNorm -> tr("Loudness matching")
                    else -> tr("Off")
                }) { pb.soundOpen = true; dismiss() }
            }
            }
            SheetHeader(tr("More"))
            SheetGroup(app) {
            SheetRow(Sym.Bolt.outline, tr("Stats for nerds"), "") { page = "n" }
            }
            Spacer(Modifier.height(8.dp))
        }
        "f" -> {
            // VLC's choices: the whole picture (Best fit), cut to fill, stretched to fill, or forced into 16:9 or 4:3
            val pb = app.playback
            for ((key, label) in FITS) Pick(tr(label), fitKey(pb) == key) { setFit(pb, key); dismiss() }
        }
        "d" -> {
            val pb = app.playback
            Pick(tr("Off"), pb.dim == 0f) { pb.dim = 0f; dismiss() }
            for (x in listOf(0.4f, 0.6f, 0.8f)) Pick("${(x * 100).toInt()}%", pb.dim == x) { pb.dim = x; dismiss() }
            Pick(tr("Screen off"), pb.dim >= 1f) { pb.dim = 1f; dismiss(); app.toast(tr(if (app.platform.tv) "Press any button to turn the screen back on" else "Tap twice to turn the screen back on")) }
        }
        "k" -> {
            val now = app.store.settings.value.codec
            val families = app.playback.stream?.video?.filter { app.player.plays(it) }?.map { it.codecFamily }?.distinct().orEmpty()
            Pick(tr("Auto"), now.isEmpty()) { setCodec(app, ""); dismiss() }
            for (f in listOf("h264", "vp9", "av1")) if (f in families) Pick(codecName(f), now == f) { setCodec(app, f); dismiss() }
        }
        "m" -> {
            val now = app.store.settings.value.playMethod
            Pick(tr("Auto"), now.isEmpty()) { app.playback.playWith(""); dismiss() }
            for (m in YouTube.methods) Pick(methodName(m), now == m) { app.playback.playWith(m); dismiss() }
        }
        "t" -> {
            val pb = app.playback
            Pick(tr("Off"), pb.sleepAt == 0L) { pb.sleep(0); dismiss() }
            for (m in listOf(10, 15, 20, 30, 45, 60, 90)) Pick(tr("{n} minutes").replace("{n}", "$m"), false) { pb.sleep(m); dismiss() }
            if (pb.chapters.size > 1) Pick(tr("End of chapter"), pb.sleepAt == Playback.CHAPTER) { pb.sleep(-2); dismiss() }
            Pick(tr("End of video"), pb.sleepAt == Playback.END) { pb.sleep(-1); dismiss() }
            if (app.player.hasVolume) Text(tr("The sound fades out over the last 10 seconds"), fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
        }
        "n" -> {
            val now by player.state.collectAsState()
            val s = app.playback.stream
            // what plays now, as the player reports it; before, Auto showed the highest the video has (4K) whatever played (#167)
            val v = s?.video?.firstOrNull { st.videoItag > 0 && it.itag == st.videoItag }
                ?: s?.video?.filter { st.height == 0 || it.height == st.height }?.maxByOrNull { it.height * 1000 + it.bitrate / 1000 }?.takeIf { st.videoItag == 0 && st.height > 0 }
            val a = s?.audio?.firstOrNull { st.audioItag > 0 && it.itag == st.audioItag }
                ?: s?.audio?.firstOrNull { st.audioTrack == null || it.audioTrack == null || it.audioTrack.startsWith(st.audioTrack!!) }
            val lines = listOfNotNull(
                tr("Video ID") to (s?.id ?: st.videoId ?: ""),
                tr("Through") to (s?.client ?: ""),
                tr("Resolution") to (v?.let { "${it.width}x${it.height}@${it.fps}" + if (st.height == 0) " (" + autoLabel(app) + ")" else "" } ?: ""),
                tr("Video codec") to (v?.let { "${it.codecs} (itag ${it.itag}, ${it.bitrate / 1000} kbps)" } ?: ""),
                tr("Audio codec") to (a?.let { "${it.codecs} (itag ${it.itag}, ${it.bitrate / 1000} kbps, ${it.sampleRate} Hz)" } ?: ""),
                tr("Buffer health") to "${(now.bufferedMs - now.positionMs).coerceAtLeast(0) / 100 / 10.0} s",
                tr("Speed") to "${st.speed}x",
                s?.live?.takeIf { it }?.let { tr("LIVE") to (s.hls?.let { "HLS" } ?: "") },
            ).plus(player.nerdStats().map { (k, x) -> tr(k) to tr(x) }).filter { it.second.isNotEmpty() }
            SelectableInSheet(app) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
                    for ((k, x) in lines) Row(Modifier.padding(vertical = 3.dp)) {
                        Text(k, Modifier.width(120.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(x, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        "q" -> {
            // higher qualities only another codec reaches (the one playing stops at 1080p, say): marked with that
            // codec, and picking one plays this video with it. Not on the iPad, whose player has H.264 only.
            val pb = app.playback
            val top = st.heights.maxOrNull() ?: 0
            val more = if (app.platform.name == "ios") emptyMap() else pb.stream?.video.orEmpty()
                .filter { it.height > top && it.indexRange != null && player.plays(it) }.groupBy { it.height }
                .mapValues { (_, l) -> listOf("vp9", "av1", "h264").firstOrNull { c -> l.any { it.codecFamily == c } } ?: l.first().codecFamily }
            Pick(autoLabel(app), st.height == 0) { player.setHeight(0); dismiss() }
            for ((h, c) in more.entries.sortedByDescending { it.key }) Pick("${h}p", false, codecName(c)) { pb.playWithCodec(c, h); dismiss() }
            for (h in st.heights.sortedDescending()) Pick("${h}p", st.height == h) { player.setHeight(h); dismiss() }
        }
        "a" -> for ((lang, name) in st.audioTracks) {
            Pick(name, st.audioTrack == lang) {
                player.setAudioTrack(lang)
                // remembered for the next videos (#355): a dubbed track is kept, the original clears it
                val original = app.playback.stream?.audio?.firstOrNull { it.audioDefault }?.audioLang
                val kept = if (lang == original) "" else lang
                val ch = app.playback.video?.channelId.orEmpty().ifEmpty { app.playback.stream?.channelId.orEmpty() }
                app.store.settings.update { s -> when {
                    s.audioDefault == "" -> s.copy(audioLang = kept)
                    s.audioDefault == "channel" && ch.isNotEmpty() -> s.copy(channelAudio = if (kept.isEmpty()) s.channelAudio - ch else s.channelAudio + (ch to kept))
                    else -> s     // always the original, or always one language: this video only
                } }
                dismiss()
            }
        }
        "v" -> {
            val voice = app.playback.voice
            Pick(tr("Off"), !voice.on) { voice.stop(); dismiss() }
            for ((k, name) in LANGS) Pick(name, voice.on && voice.lang() == k) {
                voice.stop(); app.store.settings.update { it.copy(voiceLang = k) }; voice.toggle(); dismiss()
            }
        }
        // a TV keeps the plain list (a slider is hard with a remote); elsewhere YouTube's speed sheet
        "s" -> if (app.platform.tv) for (x in SPEEDS) {
            Pick(if (x == 1f) tr("Normal") else "${x}x", st.speed == x) {
                app.playback.setSpeed(x); dismiss()
            }
        } else SpeedPage(app)
        "c" -> {
            val caps = app.playback.stream?.captions ?: emptyList()
            val lang = app.store.settings.value.let { s -> s.captionLang.ifEmpty { s.lang.ifEmpty { "en" } } }
            Pick(tr("Off"), st.captions == null) {
                player.setCaptions(null, null); app.store.settings.update { it.copy(captions = false) }; dismiss()
            }
            for (c in caps) Pick(c.name, st.captions == c && st.captionsTranslated == null) {
                player.setCaptions(c, null); app.store.settings.update { it.copy(captions = true) }; dismiss()
            }
            if (caps.none { it.lang.substringBefore('-') == lang }) caps.firstOrNull()?.let { c ->
                Pick(tr("Auto-translate") + " (" + langName(lang) + ")", st.captions != null && st.captionsTranslated == lang) {
                    player.setCaptions(c, lang); app.store.settings.update { it.copy(captions = true) }; dismiss()
                }
            }
            // YouTube translates into any of these, not only the app's language (#62)
            if (caps.isNotEmpty() && app.playback.stream?.client != "offline") SheetRow(Sym.Language.outline, tr("Translate to"), langName(lang)) { page = "l" }
        }
        "l" -> {
            val now = app.store.settings.value.let { s -> s.captionLang.ifEmpty { s.lang.ifEmpty { "en" } } }
            for ((code, name) in CAPTION_LANGS) Pick(name, code == now) {
                app.store.settings.update { it.copy(captionLang = code, captions = true) }
                app.playback.captionChoice()?.let { (c, t) -> player.setCaptions(c, t) }
                dismiss()
            }
        }
    }
}

/** the languages captions can be read or translated in: the app's own, then more that YouTube translates into */
private val CAPTION_LANGS = (LANGS + listOf(
    "ar" to "العربية", "it" to "Italiano", "nl" to "Nederlands", "pl" to "Polski",
    "vi" to "Tiếng Việt", "th" to "ไทย", "fa" to "فارسی", "he" to "עברית", "ur" to "اردو", "sv" to "Svenska",
    "el" to "Ελληνικά", "cs" to "Čeština", "ro" to "Română", "hu" to "Magyar", "ms" to "Bahasa Melayu",
    "fil" to "Filipino", "ta" to "தமிழ்",
)).distinctBy { it.first }

internal fun langName(code: String) = CAPTION_LANGS.firstOrNull { it.first == code }?.second ?: code

internal val FITS = listOf("fit" to "Best fit", "zoom" to "Zoom to fill", "stretch" to "Stretch to fill", "16:9" to "16:9", "4:3" to "4:3")

internal fun fitKey(pb: Playback) = when {
    pb.aspect > 0f -> if (pb.aspect > 1.5f) "16:9" else "4:3"
    pb.stretch -> "stretch"
    pb.fillScreen -> "zoom"
    else -> "fit"
}

@Composable
private fun fitName(pb: Playback) = tr(FITS.first { it.first == fitKey(pb) }.second)

internal fun setFit(pb: Playback, key: String, remember: Boolean = true) {
    if (remember) pb.video?.id?.let { pb.fitFor = it to key }
    pb.fillScreen = key == "zoom"
    pb.stretch = key == "stretch"
    pb.aspect = when (key) { "16:9" -> 16f / 9f; "4:3" -> 4f / 3f; else -> 0f }
}

private fun codecName(c: String) = when (c) { "h264" -> "H.264"; "vp9" -> "VP9"; "av1" -> "AV1"; else -> "" }

/** the codec picked here is kept (Settings → Quality) and the video reloads where it is */
private fun setCodec(app: AppState, c: String) {
    if (app.store.settings.value.codec == c) return
    app.store.settings.update { it.copy(codec = c) }
    app.playback.settingsChanged(keepHeight = true)
}

/** a small heading in the accent colour between the groups of the sheet */
@Composable
private fun SheetHeader(t: String) {
    if (LocalSegmented.current || LocalCompact.current) SectionLabel(t, Modifier.padding(start = 0.dp))
    else Text(t, Modifier.padding(start = 20.dp, top = 10.dp, bottom = 2.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** rows in a group: on a touch screen, segmented pieces; the desktop's menu and a TV keep plain rows */
private val LocalSegmented = androidx.compose.runtime.compositionLocalOf { false }

@Composable
private fun SheetGroup(app: AppState, content: @Composable () -> Unit) {
    if (!app.platform.touch || app.platform.tv) { content(); return }
    Column(Modifier.padding(horizontal = 12.dp).fillMaxWidth().clip(Round(24.dp)), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        androidx.compose.runtime.CompositionLocalProvider(LocalSegmented provides true) { content() }
    }
}

/** a row of the settings sheet; with a remote or keyboard the focused one turns solid, so you can see where you are */
@Composable
private fun SheetLine(onClick: () -> Unit, picked: Boolean = false, content: @Composable androidx.compose.foundation.layout.RowScope.(Boolean) -> Unit) {
    val src = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val focused by src.collectIsFocusedAsState()
    val cs = MaterialTheme.colorScheme
    val seg = LocalSegmented.current
    androidx.compose.runtime.CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides if (focused) cs.surface else androidx.compose.material3.LocalContentColor.current) {
        Row(
            Modifier.fillMaxWidth().then(if (seg) Modifier.clip(Round(6.dp)) else Modifier.padding(horizontal = 8.dp).clip(Round(12.dp)))
                .background(if (focused) cs.onSurface else if (picked) cs.secondaryContainer else if (seg) cs.surfaceContainerHigh else Color.Transparent)
                .clickable(src, androidx.compose.foundation.LocalIndication.current, onClick = onClick)
                .padding(horizontal = 12.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) { content(focused) }
    }
}

@Composable
private fun SheetRow(icon: ImageVector, label: String, value: String, onClick: () -> Unit) {
    SheetLine(onClick) { focused ->
        if (LocalSegmented.current && !focused) Box(Modifier.size(36.dp).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)
        } else Icon(icon, null, tint = androidx.compose.material3.LocalContentColor.current)
        // the label keeps its width; the value sits at the end or, when both don't fit, goes under it
        // (a long audio track name squeezed the label, #70; the computer's narrow menu cut it to "Qual")
        androidx.compose.foundation.layout.FlowRow(Modifier.weight(1f).padding(start = if (LocalSegmented.current) 14.dp else 20.dp), horizontalArrangement = APART,
            itemVerticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (value.isNotEmpty()) Text(value, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold,
                color = if (focused) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (LocalSegmented.current) Icon(Sym.ChevronRight.outline, null, Modifier.padding(start = 4.dp).size(20.dp),
            tint = if (focused) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** label and value at the two ends, at least 12 dp apart (a value on a line of its own starts under the label) */
private val APART = object : Arrangement.Horizontal {
    override val spacing = 12.dp
    override fun androidx.compose.ui.unit.Density.arrange(totalSize: Int, sizes: IntArray, layoutDirection: androidx.compose.ui.unit.LayoutDirection, outPositions: IntArray) =
        with(Arrangement.SpaceBetween) { arrange(totalSize, sizes, layoutDirection, outPositions) }
}

@Composable
private fun Pick(label: String, on: Boolean, note: String = "", onClick: () -> Unit) {
    // the one in use: a tinted row with a filled tick, so it is found at a glance
    SheetLine(onClick, picked = on) {
        Box(Modifier.width(40.dp)) {
            if (on) Box(Modifier.size(24.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary), contentAlignment = Alignment.Center) {
                Icon(Sym.Check.fill, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onPrimary)
            }
        }
        Text(label, style = MaterialTheme.typography.bodyLarge, fontWeight = if (on) FontWeight.Bold else FontWeight.Normal)
        // what sets it apart, to its right (the codec of a quality only it reaches)
        if (note.isNotEmpty()) Text(note, Modifier.padding(start = 10.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** a playback method's name in the player's menu ("" = automatic) */
internal fun methodName(m: String): String = when (m) {
    "" -> tr("Auto")
    "VISIONOS" -> "visionOS"
    "ANDROID_VR" -> "Android VR"
    "IOS_PRODUCER" -> "iOS Studio"
    "KIDS", "ANDROID_KIDS" -> "YouTube Kids"
    "SABR", "WEB_SABR" -> "SABR (web)"
    "TV", "TVHTML5" -> "TV"
    "SERVER", "server", "server-kept", "server-kept-webm" -> tr("TubeHaus server")
    else -> m
}

/** "Auto", and with a highest quality set in Settings "Auto · up to 1080p" (#207) */
fun autoLabel(app: AppState): String {
    val set = app.store.settings.value
    val cap = set.maxHeight
    return if (cap > 0) tr("Auto") + " · " + tr("up to {q}").replace("{q}", "${cap}p") else tr("Auto")
}

// ---------------------------------------------------------------------- the mouse's right button
