package app.tubehaus.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tubehaus.engine.Caption
import app.tubehaus.engine.Stream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** A TV or speaker on the local network that videos can be sent to (Google Cast). */
/** [audioOnly]: a speaker (Nest Audio, Google Home, a speaker group), which plays the sound alone (#645) */
data class CastDevice(val id: String, val name: String, val model: String, val host: String, val port: Int, val audioOnly: Boolean = false)

/** An open connection to a [CastDevice], driven like the player on this device. */
interface CastLink : VideoPlayer {
    val device: CastDevice
    /** null while connected; why it ended when the device went away (switched off, another phone took over) */
    val lost: StateFlow<String?>
    /** leaves the device: what it plays stops, the connection closes */
    fun disconnect()
}

/** Finds Cast devices and connects to them (Android and the desktop; the iPad has AirPlay instead). */
interface Caster {
    val devices: StateFlow<List<CastDevice>>
    val scanning: StateFlow<Boolean>
    /** looks for devices for a few seconds; [devices] fills in as they answer */
    fun scan()
    suspend fun connect(d: CastDevice): CastLink
    /** casting to [d] now (null: stopped): Android keeps running meanwhile, with a notification */
    fun casting(d: CastDevice?) {}
}

/**
 * The player the app uses: this device's own, or a TV's while casting. Everything that drives
 * playback goes through this one, so the controls, the queue and the resume points work the
 * same either way.
 */
class SwitchPlayer(val local: VideoPlayer, scope: CoroutineScope) : VideoPlayer {
    val target = MutableStateFlow<VideoPlayer>(local)
    private val out = MutableStateFlow(local.state.value)
    override val state: StateFlow<PlayerState> = out

    init {
        scope.launch { target.collectLatest { p -> p.state.collect { out.value = it } } }
    }

    private val p get() = target.value
    /** counts the speeds set (and the videos loaded at their start speed), so a quick run of < and > knows when something else set a speed */
    var speedSets = 0L
        private set
    override fun load(s: Stream, o: PlayOptions) { speedSets++; p.load(s, o) }
    override fun preload(s: Stream, o: PlayOptions, seconds: Int) = p.preload(s, o, seconds)
    /** Play with nothing of the song in the player (#491: brought back unloaded, or it couldn't load): true when it was
     *  taken care of (loaded now), so every Play (the buttons, keys, the tray) loads it */
    var playUnloaded: (() -> Boolean)? = null
    override fun play() { if (playUnloaded?.invoke() != true) p.play() }
    override fun pause() = p.pause()
    override fun seekTo(ms: Long) = p.seekTo(ms)
    override fun setSpeed(x: Float) { speedSets++; p.setSpeed(x) }
    override fun setHeight(h: Int) = p.setHeight(h)
    override fun plays(f: app.tubehaus.engine.Format) = p.plays(f)
    override fun setCaptions(c: Caption?, translateTo: String?) = p.setCaptions(c, translateTo)
    override fun setAudioTrack(lang: String) = p.setAudioTrack(lang)
    override fun setLoop(on: Boolean) = p.setLoop(on)
    override fun setDuck(on: Boolean) = local.setDuck(on)
    override fun setTitle(title: String) = p.setTitle(title)
    override fun setZoom(on: Boolean) = local.setZoom(on)
    override fun setStretch(on: Boolean) = local.setStretch(on)
    override fun setAspect(ratio: Float) = local.setAspect(ratio)
    // the sound's pitch is this device's own (a TV being cast to keeps its own)
    override val canPitch get() = local.canPitch
    override fun setPitch(semitones: Float) = local.setPitch(semitones)
    override val canSkipSilence get() = local.canSkipSilence
    override fun setSkipSilence(on: Boolean) = local.setSkipSilence(on)
    override fun setReadAhead(long: Boolean) = local.setReadAhead(long)
    override fun setQuic(on: Boolean) = local.setQuic(on)
    override val memoryLimit get() = local.memoryLimit
    override fun setBufferMb(mb: Int) = local.setBufferMb(mb)
    override fun setCaptionStyle(size: Int, bg: Int, pos: Int) = local.setCaptionStyle(size, bg, pos)
    override fun setCaptionLift(up: Boolean) = local.setCaptionLift(up)
    override fun audioDevices() = local.audioDevices()
    override fun setAudioDevice(name: String) = local.setAudioDevice(name)
    override val canLightPicture: Boolean get() = local.canLightPicture
    override fun setLightPicture(on: Boolean) = local.setLightPicture(on)
    // the player playing now: a TV being cast to has none
    override fun nerdStats() = p.nerdStats()
    override suspend fun frame() = p.frame()
    override val canFrame: Boolean get() = local.canFrame
    override fun stop() = p.stop()
    override val hasVolume: Boolean get() = p.hasVolume
    override fun setVolume(v: Float) = p.setVolume(v)
    override fun setMuted(on: Boolean) = p.setMuted(on)
    // the computer's extra buttons work on this device's player only (gone while casting)
    override val canScreenshot: Boolean get() = local.canScreenshot
    override val canBoost: Boolean get() = local.canBoost
    override val canPicture: Boolean get() = local.canPicture
    override fun setBoost(x: Float) = local.setBoost(x)
    override fun setPicture(fx: app.tubehaus.data.PictureFx) = local.setPicture(fx)
    override suspend fun screenshot(path: String) = local.screenshot(path)

    @Composable
    override fun View(modifier: Modifier) {
        val t by target.collectAsState()
        t.View(modifier)
    }
}

/** Casting as the app sees it: the device list, connecting, and handing the video over and back. */
class Casting(private val app: AppState) {
    val caster: Caster? get() = app.platform.caster
    var link by mutableStateOf<CastLink?>(null); private set
    var connecting by mutableStateOf<CastDevice?>(null); private set
    /** the list of devices is open */
    var picking by mutableStateOf(false)
    private var job: Job? = null

    fun open() {
        picking = true
        caster?.let { if (it.devices.value.isEmpty() || link == null) it.scan() }
    }

    fun connect(d: CastDevice) {
        val c = caster ?: return
        start(d, viaCaster = true) { c.connect(d) }
    }

    /** the TubeHaus app on another screen, driven through the TubeHaus server (ServerCast) */
    fun connect(s: ServerScreen) = start(ServerLink.deviceOf(s), viaCaster = false) { ServerLink(app, s) }

    /** a Google Cast link: the platform keeps running meanwhile (Android: a notification) */
    private var viaCaster = false

    private fun start(d: CastDevice, viaCaster: Boolean, make: suspend () -> CastLink) {
        picking = false
        if (link?.device?.id == d.id) return
        job?.cancel()
        job = app.scope.launch {
            connecting = d
            val l = try {
                make()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                connecting = null
                app.toast(tr("Couldn't connect to {d}").replace("{d}", d.name))
                return@launch
            }
            if (!isActive) {
                l.disconnect()
                return@launch
            }
            connecting = null
            val pos = app.player.state.value.positionMs
            link?.let { leave(it, resume = false) }
            link = l
            this@Casting.viaCaster = viaCaster
            if (viaCaster) caster?.casting(d)
            app.player.target.value = l
            app.player.local.stop()
            app.playback.replay(pos)
            app.starNote(cast = true)
            // until the device goes away by itself
            val why = l.lost.filterNotNull().first()
            if (link === l) {
                leave(l, resume = true)
                app.toast(tr("Lost the connection to {d}").replace("{d}", d.name) + " (" + tr(why) + ")")
            }
        }
    }

    /** back to this device, paused where the TV was */
    fun stop() { link?.let { leave(it, resume = true) } }

    /** The window is leaving too. Do not start local playback again. */
    internal fun close() {
        job?.cancel()
        connecting = null
        link?.let { leave(it, resume = false) }
    }

    private fun leave(l: CastLink, resume: Boolean) {
        if (link !== l) return
        val pos = l.state.value.positionMs
        link = null
        if (viaCaster) caster?.casting(null)
        app.player.target.value = app.player.local
        l.disconnect()
        if (resume) app.playback.replay(pos, autoplay = false)
    }
}

/** The cast button in the player's controls (AirPlay's on the iPad); nothing where neither exists */
@Composable
fun CastButton(app: AppState, tint: Color = Color.White, iconSize: Int = 24, poke: () -> Unit = {}) {
    // Settings → Cast button off (#57); still there while something is playing on a TV, to stop it
    if (app.store.settings.value.hideCastButton && app.casting.link == null) return
    val air = app.platform.airplay
    // TubeHaus on the account's other screens, through the TubeHaus server (ServerCast)
    val viaServer = app.serverCast.available && !app.platform.tv
    if (air != null) {
        air(Modifier.size(48.dp))
        // AirPlay's list is the system's own: the server's screens get a button of their own beside it
        if (viaServer) IconButton(onClick = { app.casting.open(); poke() }) {
            Icon(Sym.LiveTv.outline, tr("Play on another device"), tint = tint, modifier = Modifier.size(iconSize.dp))
        }
        return
    }
    if (app.platform.tv || (app.platform.caster == null && !viaServer)) return
    val c = app.casting
    IconButton(onClick = { c.open(); poke() }) {
        if (c.connecting != null) CircularProgressIndicator(Modifier.size(20.dp), color = tint, strokeWidth = 2.dp)
        else Icon(if (c.link != null) Sym.Cast.fill else Sym.Cast.outline, tr("Cast"), tint = tint, modifier = Modifier.size(iconSize.dp))
    }
}

/** The list of TVs on this Wi-Fi to cast to, and the way to stop casting */
@Composable
fun CastDialog(app: AppState) {
    val c = app.casting
    // no Google Cast here (the iPhone and iPad): only the TubeHaus screens on the server
    val caster = c.caster
    val none = remember { MutableStateFlow(emptyList<CastDevice>()) }
    val idle = remember { MutableStateFlow(false) }
    val devices by (caster?.devices ?: none).collectAsState()
    val scanning by (caster?.scanning ?: idle).collectAsState()
    val viaServer by app.serverCast.screens.collectAsState()
    AlertDialog(
        onDismissRequest = { c.picking = false },
        title = { Text(tr("Cast to a TV")) },
        text = {
            Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState())) {
                c.link?.let { l ->
                    Text(
                        tr("Playing on {d}").replace("{d}", l.device.name),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                }
                for (d in devices) {
                    val on = c.link?.device?.id == d.id
                    Row(
                        Modifier.fillMaxWidth().clip(Round(8.dp)).clickable { c.connect(d) }.padding(horizontal = 4.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(if (on) Sym.Cast.fill else Sym.Cast.outline, null, Modifier.size(24.dp), tint = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                        Column(Modifier.padding(start = 16.dp).weight(1f)) {
                            // set apart (U+2068/U+2069): a TV's name reads its own way in an Arabic dialog, where
                            // "[LG] webOS TV" would otherwise come out as "webOS TV [LG]" (#390)
                            Text("\u2068${d.name}\u2069", maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                            if (d.model.isNotEmpty()) Text("\u2068${d.model}\u2069", maxLines = 1, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                ServerScreenRows(app) { c.connect(it) }
                if (scanning) {
                    Row(Modifier.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text(tr("Looking for TVs on this Wi-Fi..."), style = MaterialTheme.typography.bodyMedium)
                    }
                } else if (caster == null && viaServer.isEmpty()) {
                    Text(tr("No other TubeHaus found. Open TubeHaus on the TV, connected to the same TubeHaus server."), style = MaterialTheme.typography.bodyMedium)
                } else if (caster != null && devices.isEmpty() && viaServer.isEmpty()) {
                    Text(tr("No TVs found. The TV (Chromecast, Google TV or a TV with Cast built in) has to be on the same Wi-Fi as this device."), style = MaterialTheme.typography.bodyMedium)
                }
                if (caster != null) Text(
                    tr("While casting, the video goes to the TV through this device: keep it on the same Wi-Fi, with TubeHaus open."),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 12.dp),
                )
            }
        },
        confirmButton = {
            if (c.link != null) TextButton(onClick = { c.stop(); c.picking = false }) { Text(tr("Stop casting")) }
            else if (caster != null) TextButton(enabled = !scanning, onClick = { caster.scan() }) { Text(tr("Search again")) }
        },
        dismissButton = { TextButton(onClick = { c.picking = false }) { Text(tr("Close")) } },
    )
}

/** What the player area shows while the video plays on a TV */
@Composable
fun CastingView(d: CastDevice, modifier: Modifier) {
    Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Sym.Cast.fill, null, tint = Color.White, modifier = Modifier.size(40.dp))
            Text(
                tr("Playing on {d}").replace("{d}", d.name), color = Color.White, textAlign = TextAlign.Center, maxLines = 2,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 10.dp, start = 16.dp, end = 16.dp),
            )
        }
    }
}
