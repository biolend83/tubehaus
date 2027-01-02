package app.tubehaus.ui

import app.tubehaus.engine.YouTube
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.foundation.Canvas
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** The TubeHaus mark (web/y/icon.svg): a teal house with an arched door and a play triangle in it */
@Composable
fun HouseMark(modifier: Modifier = Modifier) {
    val house = remember { PathParser().parsePathString("M72 244 256 82l184 162h-42v184H114V244z").toPath() }
    val door = remember { PathParser().parsePathString("M204 428V312a52 52 0 0 1 104 0v116z").toPath() }
    val play = remember { PathParser().parsePathString("m226 286 58 26-58 26z").toPath() }
    Canvas(modifier) {
        // the house spans x 72..440, y 82..428 of the 512 grid
        val s = minOf(size.width / 368f, size.height / 346f)
        withTransform({
            translate((size.width - 368f * s) / 2f, (size.height - 346f * s) / 2f)
            scale(s, s, pivot = Offset.Zero)
            translate(-72f, -82f)
        }) {
            drawPath(house, Color(0xFF2DD4BF))
            drawPath(door, Color(0xFF14283F))
            drawPath(play, Color.White)
        }
    }
}

/** shown once per start of the app (not again when the language or the TV look rebuilds the page) */
private var introDone = false

/**
 * The opening, like a film studio's: the house drops in big in the middle with a glow behind it, then
 * moves aside as the name slides out from behind it letter by letter, holds a beat, and the whole mark
 * rushes toward you and fades into the page (already loading underneath). About a second and a half.
 */
@Composable
internal fun OpeningIntro(app: AppState) {
    // Settings → Display → Opening animation, off: the page at once (it is ready under the animation anyway)
    if (introDone || app.store.settings.value.noIntro) return
    val word = "TubeHaus"
    val mark = remember { Animatable(0f) }
    val slide = remember { Animatable(0f) }
    val letters = remember { List(word.length) { Animatable(0f) } }
    val glow = remember { Animatable(0f) }
    val zoom = remember { Animatable(0f) }
    var gone by remember { mutableStateOf(false) }
    var wordW by remember { mutableStateOf(0f) }
    LaunchedEffect(Unit) {
        if (app.platform.weak) {
            // a small TV stick: everything at once and a short fade
            mark.snapTo(1f); slide.snapTo(1f); letters.forEach { it.snapTo(1f) }
            delay(400); zoom.animateTo(1f, tween(250))
        } else {
            launch { glow.animateTo(1f, tween(700, easing = Motion.out)) }
            mark.animateTo(1f, spring(dampingRatio = 0.5f, stiffness = 260f))
            // the house steps aside while the letters come out from behind it, one after another
            launch { slide.animateTo(1f, tween(520, easing = Motion.emphasizedIn)) }
            letters.forEachIndexed { i, a ->
                launch { delay(i * 45L); a.animateTo(1f, spring(dampingRatio = 0.62f, stiffness = 420f)) }
            }
            delay(word.length * 45L + 520)
            zoom.animateTo(1f, tween(480, easing = androidx.compose.animation.core.CubicBezierEasing(0.55f, 0f, 0.9f, 0.4f)))
        }
        introDone = true
        gone = true
    }
    if (gone) return
    val c = MaterialTheme.colorScheme
    val accent = Color(0xFF2FD3B8)
    Box(
        Modifier.fillMaxSize().graphicsLayer { alpha = (1f - zoom.value * 1.25f).coerceIn(0f, 1f) }.background(c.background)
            // nothing under it takes a tap while it shows
            .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } } },
        contentAlignment = Alignment.Center,
    ) {
        // the soft light behind the mark, swelling as it lands
        Box(Modifier.size(320.dp).graphicsLayer { val k = 0.5f + 0.7f * glow.value + 2.5f * zoom.value; scaleX = k; scaleY = k; alpha = glow.value * 0.55f }
            .background(Brush.radialGradient(listOf(accent.copy(alpha = 0.35f), Color.Transparent))))
        Row(
            Modifier.graphicsLayer {
                // centred on the house alone at first, on the whole name once it is out; then the rush forward
                translationX = (1f - slide.value) * wordW / 2
                val k = 1f + 5f * zoom.value * zoom.value
                scaleX = k; scaleY = k
            },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            HouseMark(Modifier.zIndex(1f).size(width = 64.dp, height = 54.dp).graphicsLayer {
                val k = 2.2f - 1.2f * mark.value; scaleX = k; scaleY = k; alpha = mark.value.coerceIn(0f, 1f)
            })
            Row(Modifier.padding(start = 12.dp).onSizeChanged { wordW = it.width.toFloat() }) {
                word.forEachIndexed { i, ch ->
                    val a = letters[i]
                    Text(ch.toString(), Modifier.graphicsLayer {
                        alpha = a.value.coerceIn(0f, 1f)
                        // each letter slides out from the house's side
                        translationX = -(i + 1) * 18.dp.toPx() * (1f - a.value)
                    }, fontWeight = FontWeight.ExtraBold, fontSize = 40.sp, letterSpacing = (-1.4).sp, color = c.onBackground)
                }
            }
        }
    }
}

@Composable
fun Logo(modifier: Modifier = Modifier, app: AppState? = null) {
    // connected to a server with a name and picture of its own: those, as on its website (#753)
    val set = app?.store?.settings?.state?.collectAsState()?.value?.takeIf { it.server.isNotEmpty() }
    val name = set?.serverName.orEmpty().ifEmpty { "TubeHaus" }
    val logo = set?.serverLogo.orEmpty()
    // (one that can't be loaded or drawn leaves the house in its place)
    var failed by remember(logo) { mutableStateOf(false) }
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        if (logo.isNotEmpty() && !failed) coil3.compose.AsyncImage(logo, null, Modifier.height(26.dp).widthIn(min = 22.dp, max = 90.dp),
            onError = { failed = true }, contentScale = androidx.compose.ui.layout.ContentScale.Fit)
        else {
        // the computer: the house on its dark rounded square, as the app's icon in the taskbar and on the .exe
        val p = LocalPlatform.current
        if (!p.touch && !p.tv) Box(Modifier.size(28.dp).clip(Round(6.5.dp)).background(Color(0xFF14283F)), contentAlignment = Alignment.Center) {
            HouseMark(Modifier.fillMaxSize().padding(4.dp))
        }
        else HouseMark(Modifier.size(width = 26.dp, height = 22.dp))
        }
        Spacer(Modifier.width(6.dp))
        Text(name, Modifier.widthIn(max = 200.dp), fontWeight = FontWeight.ExtraBold, fontSize = 19.sp, letterSpacing = (-0.6).sp,
            maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
    }
}

@Composable
// page, depth: the page shown and how deep it is, without the watch sheet over it (so the bar under
// the sheet is already what it will be when the video folds away)
internal fun TopBar(app: AppState, onMenu: (() -> Unit)? = null, page: Screen = app.current, depth: Int = app.stack.size, tabs: Boolean = true) {
    // the settings read as state, so the bar is drawn again when one changes: the logo and the bell switched in
    // Settings show at once (a plain read of them waited for something else to redraw the bar)
    val set = app.store.settings.state.collectAsState().value
    val incognito = app.store.incognito.collectAsState().value
    Column {
        Row(Modifier.fillMaxWidth().height(52.dp).padding(start = 14.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (onMenu != null) IconButton(onClick = onMenu) { Icon(Sym.Menu.fill, tr("Menu")) }
            // on a computer too: a touchpad has no side buttons, and Alt+arrows aren't known to everyone (#442, #502)
            if (depth > 1) {
                IconButton(onClick = { app.back() }) { Icon(Sym.ArrowBack.fill, tr("Back")) }
            }
            if (!set.hideLogo) Logo(Modifier.clickable { app.go(Screen.Home) }, app)
            // a computer: a search box in the middle of the bar, as on YouTube's website (a click opens search)
            if (!LocalCompact.current && !app.platform.touch && !app.platform.tv) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    DeskSearchBox(app, Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = 24.dp))
                }
            } else {
                Spacer(Modifier.weight(1f))
                if (app.bellShown()) NotifBell(app)
                IconButton(onClick = { app.go(Screen.Search()) }) { Icon(Sym.Search.outline, tr("Search")) }
            }
            // incognito on (#416): said in the bar on every page, a tap switches it off
            if (incognito) IconButton(onClick = { app.store.incognito.value = false; app.toast(tr("Incognito off")) }) {
                Icon(Sym.Incognito.fill, tr("Turn off incognito"), tint = MaterialTheme.colorScheme.primary)
            }
            // a computer: the bell beside the search box, as on YouTube's website
            if (!LocalCompact.current && !app.platform.touch && !app.platform.tv && app.bellShown()) NotifBell(app)
            // the person using it, with a quick switch to someone else (a TV asks who's watching instead)
            // a phone: only once there is someone to switch to (#437: an account each, a tap apart)
            if (!app.platform.tv && (!LocalCompact.current || app.store.people.state.collectAsState().value.names.size > 1)) PersonButton(app)
            if (LocalCompact.current || (onMenu != null && app.store.settings.value.railCollapsed && !app.desk)) IconButton(onClick = { app.go(Screen.Settings) }) { Icon(Sym.Settings.outline, tr("Settings")) }
        }
        // every device: Home, Subscriptions, Music, Live and More under the logo, on those pages themselves
        // with the side menu they sit beside it instead, over the page (Shell); a phone's Subscriptions is a bottom tab of its own
        if (tabs && depth == 1 && page.underHome() && !(LocalCompact.current && page == Screen.Subs)) TopTabs(app)
    }
}
