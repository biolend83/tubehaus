package app.tubehaus.ui

import app.tubehaus.data.storeJson
import app.tubehaus.engine.Caption
import app.tubehaus.engine.HttpError
import app.tubehaus.engine.Stream
import app.tubehaus.engine.Sys
import app.tubehaus.engine.Net
import app.tubehaus.engine.Video
import app.tubehaus.engine.arr
import app.tubehaus.engine.at
import app.tubehaus.engine.bool
import app.tubehaus.engine.long
import app.tubehaus.engine.str
import app.tubehaus.engine.urlEncode
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** a screen waiting on the TubeHaus server for videos sent to it: an app, or the web version in a browser */
data class ServerScreen(val id: String, val name: String, val tv: Boolean, val mine: Boolean = true)

/**
 * Send to TV through your own TubeHaus server: the relay the web version already uses (/api/p/yt/cast/...).
 * A device connected to a server waits there for commands (a long poll), and another device signed in
 * to the same account sends it a video. Unlike Nearby devices it needs no broadcast on the Wi-Fi, so it
 * also works from the iPhone and iPad, across networks (a VPN such as Tailscale), and between the apps
 * and the web version. The server only lists and reaches the screens of the same account.
 *
 * The id and the name are the ones Nearby devices uses, so one device is one entry in either list.
 */
class ServerCast(private val app: AppState) {
    private val _screens = MutableStateFlow<List<ServerScreen>>(emptyList())
    /** the other screens the server knows, from the last [refresh] */
    val screens: StateFlow<List<ServerScreen>> get() = _screens

    /** a server is connected, so videos can be sent through it */
    val available get() = app.sync.connected

    /** every account on the server may send videos here (Settings → Videos from every account) */
    val fromAll get() = app.store.settings.value.castFromAll ?: app.platform.tv

    private var job: Job? = null

    /** waits for videos on the server while [on] (a TV connected to a server, or Nearby devices turned on) */
    fun receive(on: Boolean) {
        job?.cancel()
        job = null
        if (!on) return
        job = app.scope.launch {
            val reporter = launch { report() }
            var since = -1L
            var fails = 0
            while (true) {
                val (base, headers) = app.sync.endpoint() ?: break
                try {
                    val q = "id=" + urlEncode(app.near.myId()) + "&since=$since&name=" + urlEncode(app.near.myName()) +
                        "&tv=" + (if (app.platform.tv) "1" else "0") + "&open=" + (if (fromAll) "1" else "0") + "&remote=1"
                    val d = storeJson.parseToJsonElement(Net.get("$base/api/p/yt/cast/wait?$q", headers))
                    since = d.at("seq").long ?: since
                    fails = 0
                    for (c in d.at("cmds").arr) obey(c.at("cmd"), c.at("from").str.orEmpty())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // signed out, or a server without the relay: nothing to wait for until the settings change
                    if (e is HttpError && (e.code == 401 || e.code == 403 || e.code == 404)) break
                    fails++
                    delay(minOf(30_000L, 2_000L * fails))
                }
            }
            reporter.cancel()
        }
    }

    /** what plays here, every two seconds while receiving: a phone driving this screen shows it (ServerLink) */
    private suspend fun report() {
        var last = ""
        while (true) {
            delay(2000)
            val (base, headers) = app.sync.endpoint() ?: continue
            val v = app.playback.video?.takeIf { !app.playback.music }
            val st = app.player.state.value
            val body = buildJsonObject {
                put("id", app.near.myId())
                if (v != null) {
                    put("v", v.id); put("pos", st.positionMs); put("len", st.durationMs)
                    put("playing", st.playing); put("ended", st.ended); put("title", v.title)
                }
            }.toString()
            // paused or nothing playing: only when it changes; playing: every time (the position moves)
            if (body == last && !st.playing) continue
            last = body
            try {
                Net.post("$base/api/p/yt/cast/state", body, headers + ("Content-Type" to "application/json"))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                last = ""
            }
        }
    }

    /** what a sender asked for, in the web version's terms (cast.js): play, toggle, seek, stop, pause, resume */
    private fun obey(cmd: JsonElement?, from: String) {
        val p = app.player
        when (cmd.at("type").str) {
            "play" -> {
                val id = cmd.at("id").str ?: return
                if (!Regex("[\\w-]{11}").matches(id)) return
                val t = (cmd.at("t").long ?: 0L).coerceAtLeast(0L)
                // kids mode only plays its own channels, and a sent video comes without one
                if (app.store.settings.value.kids) return
                if (app.playback.video?.id == id) {
                    p.seekTo(t * 1000)
                    p.play()
                } else {
                    app.playback.open(Video(id, ""), startSec = t)
                    app.go(Screen.Watch(id))
                }
                app.toast(tr("Playing what {d} sent").replace("{d}", from.ifEmpty { tr("another device") }))
            }
            "toggle" -> if (p.state.value.playing) p.pause() else p.play()
            "seek" -> {
                val to = cmd.at("to").long
                if (to != null) p.seekTo(to * 1000)
                else p.seekTo((p.state.value.positionMs + (cmd.at("d").long ?: return) * 1000).coerceAtLeast(0))
            }
            "stop", "pause" -> p.pause()
            "resume" -> p.play()
        }
    }

    /** asks the server which of this account's screens are waiting now (not this one) */
    suspend fun refresh() {
        val (base, headers) = app.sync.endpoint() ?: run { _screens.value = emptyList(); return }
        _screens.value = try {
            val d = storeJson.parseToJsonElement(Net.get("$base/api/p/yt/cast/devices", headers))
            val me = app.near.myId()
            d.at("devices").arr.mapNotNull { s ->
                val id = s.at("id").str ?: return@mapNotNull null
                // only the screens that can be driven from here (the apps: "remote"); an older server doesn't say it
                if (id == me || !s.at("remote").bool) null
                else ServerScreen(id, s.at("name").str ?: "TubeHaus", s.at("tv").bool, s.at("mine").bool)
            }.sortedWith(compareByDescending<ServerScreen> { it.mine }.thenByDescending { it.tv })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** one command to the screen [to], in the background; [extra] adds its fields */
    fun command(to: String, type: String, extra: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}) {
        val (base, headers) = app.sync.endpoint() ?: return
        val body = buildJsonObject {
            put("to", to)
            put("from", app.near.myName())
            put("cmd", buildJsonObject { put("type", type); extra() })
        }
        suspend fun post() {
            try {
                Net.post("$base/api/p/yt/cast/send", body.toString(), headers + ("Content-Type" to "application/json"))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
        // Quit can cancel all window scopes in this very event. Dispatch the
        // final pause to the network before returning, without blocking the UI.
        if (type == "pause") app.first.scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { post() }
        } else app.scope.launch { post() }
    }
}

/** The screens waiting on the server, one row each, in the cast list; asked again every few seconds while it shows */
@Composable
fun ServerScreenRows(app: AppState, pick: (ServerScreen) -> Unit) {
    if (!app.serverCast.available) return
    LaunchedEffect(Unit) { while (true) { app.serverCast.refresh(); delay(5000) } }
    val screens by app.serverCast.screens.collectAsState()
    for (d in screens) {
        Row(
            Modifier.fillMaxWidth().clip(Round(12.dp)).tvClickable(Round(12.dp)) { pick(d) }.padding(vertical = 10.dp, horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon((if (d.tv) Sym.LiveTv else Sym.GridView).outline, null)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(d.name, style = MaterialTheme.typography.titleSmall)
                Text(tr(if (d.mine) "Through your TubeHaus server" else "Another account, through your TubeHaus server"), style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/**
 * The TubeHaus app (or the web version) on another screen, driven from here like a Chromecast: this
 * device's player controls, seek bar, queue and next video steer it through the TubeHaus server, and
 * what it plays comes back every couple of seconds (ServerCast.report on that side).
 */
class ServerLink(private val app: AppState, private val screen: ServerScreen) : CastLink {
    override val device = deviceOf(screen)
    private val st = MutableStateFlow(PlayerState())
    override val state: StateFlow<PlayerState> = st
    override val lost = MutableStateFlow<String?>(null)

    /** the video this side asked for; what the screen last said it plays */
    private var current: String? = null
    private var there: String? = null
    /** a video the screen moved on to by itself, opened here without sending it back */
    private var following: String? = null
    /** the screen has played [current] (so another video there means it went on by itself, not that it's still loading) */
    private var reached = false
    /** after a command, the screen's reports are older than it for a moment: keep what this side set */
    private var quietUntil = 0L
    private var sentAt = 0L
    private var left = false

    private val poll: Job = app.scope.launch {
        var misses = 0
        while (!left) {
            delay(1000)
            val (base, headers) = app.sync.endpoint() ?: continue
            val d = try {
                storeJson.parseToJsonElement(Net.get("$base/api/p/yt/cast/state?id=" + urlEncode(screen.id), headers))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // gone from the server (closed there, or another account took it back): give up after a while
                misses += if (e is HttpError && e.code == 404) 3 else 1
                if (misses >= 15 && !left) { lost.value = "TubeHaus was closed there"; return@launch }
                continue
            }
            misses = 0
            val now = d.at("now")
            val v = now.at("v").str
            there = v
            val cur = current ?: continue
            val t = Sys.nowMs()
            if (v != cur) {
                // it went on to another video by itself (its own Up next): carry on with that one here too
                if (v != null && reached && t - sentAt > 3000) follow(v, now.at("title").str.orEmpty(), now.at("pos").long ?: 0L)
                continue
            }
            reached = true
            if (t < quietUntil) continue
            val playing = now.at("playing").bool
            val pos = (now.at("pos").long ?: 0L) + if (playing) (d.at("age").long ?: 0L) else 0L
            st.value = st.value.copy(videoId = cur, playing = playing, buffering = false, positionMs = pos,
                durationMs = now.at("len").long?.takeIf { it > 0 } ?: st.value.durationMs, ended = now.at("ended").bool)
        }
    }

    private fun follow(v: String, title: String, posMs: Long) {
        following = v
        current = v
        app.playback.open(Video(v, title), startSec = posMs / 1000)
    }

    private fun send(type: String, extra: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}) {
        quietUntil = Sys.nowMs() + 3000
        app.serverCast.command(screen.id, type, extra)
    }

    override fun load(s: Stream, o: PlayOptions) {
        current = s.id
        reached = false
        st.value = PlayerState(videoId = s.id, buffering = true, playing = o.autoplay, positionMs = o.startMs,
            durationMs = s.lengthSec * 1000L, speed = o.speed)
        if (following == s.id) { following = null; quietUntil = 0; return }
        sentAt = Sys.nowMs()
        send("play") { put("id", s.id); put("t", o.startMs / 1000) }
        if (!o.autoplay) app.scope.launch { delay(2500); if (current == s.id) send("pause") }
    }

    override fun play() {
        if (st.value.ended) seekTo(0)
        send("resume")
        st.value = st.value.copy(playing = true, ended = false)
    }

    override fun pause() {
        send("pause")
        st.value = st.value.copy(playing = false)
    }

    override fun seekTo(ms: Long) {
        send("seek") { put("to", ms / 1000) }
        st.value = st.value.copy(positionMs = ms, ended = false)
    }

    // the screen keeps its own quality, captions, speed and sound
    override fun setSpeed(x: Float) {}
    override fun setHeight(h: Int) {}
    override fun setCaptions(c: Caption?, translateTo: String?) {}
    override fun setLoop(on: Boolean) {}

    override fun stop() {
        if (current != null) send("pause")
        current = null
        st.value = PlayerState()
    }

    override fun disconnect() {
        if (left) return
        left = true
        poll.cancel()
        // the screen stays where it is, paused, as a TV does when casting stops
        if (current != null) app.serverCast.command(screen.id, "pause")
    }

    @Composable
    override fun View(modifier: Modifier) = CastingView(device, modifier)

    companion object {
        fun deviceOf(s: ServerScreen) = CastDevice(s.id, s.name, if (s.mine) "TubeHaus" else tr("Another account"), "", 0)
    }
}
