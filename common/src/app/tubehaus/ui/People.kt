// The people on one device: adding someone, their picture, and the PIN asked before switching to a person who set one
package app.tubehaus.ui

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tubehaus.data.Store
import app.tubehaus.rec.Profiles

/** a person's name as shown ("" is the first person) */
fun personLabel(app: AppState, entry: String): String {
    val p = app.store.people.value
    return if (entry.isEmpty()) p.firstName.ifEmpty { tr("First person") } else Store.personName(entry)
}

/** switches to [id], asking for their PIN first when they set one; [done] after it switched, [cancel] when it didn't */
@Composable
fun PersonSwitch(app: AppState, id: String?, cancel: () -> Unit, done: () -> Unit = {}) {
    if (id == null) return
    if (!app.store.hasPin(id) || id == app.store.people.value.current) {
        androidx.compose.runtime.LaunchedEffect(id) { if (app.switchPerson(id)) done() else cancel() }
        return
    }
    val who = app.store.people.value.names.firstOrNull { Store.personId(it) == id }?.let { personLabel(app, it) } ?: ""
    PinDialog(app, tr("PIN for {n}").replace("{n}", who), cancel) { pin ->
        if (app.store.pinOk(id, pin)) { if (app.switchPerson(id)) done() else cancel(); true } else false
    }
}

/** four to eight digits; [check] says whether it was right (wrong: the box empties and says so) */
@Composable
fun PinDialog(app: AppState, title: String, cancel: () -> Unit, check: (String) -> Boolean) {
    var pin by remember { mutableStateOf("") }
    var wrong by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = cancel,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                pin, { pin = it.filter(Char::isDigit).take(8); wrong = false }, Modifier.fillMaxWidth().tvField(), singleLine = true,
                label = { Text(tr("PIN")) }, isError = wrong,
                supportingText = if (wrong) ({ Text(tr("Wrong PIN")) }) else null,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
            )
        },
        confirmButton = {
            TextButton(enabled = pin.length >= 4, onClick = { if (!check(pin)) { wrong = true; pin = "" } }) { Text(tr("OK")) }
        },
        dismissButton = { TextButton(onClick = cancel) { Text(tr("Cancel")) } },
    )
}

/** a new PIN for the person using the app now, typed twice; or none, which takes theirs away */
@Composable
fun SetPinDialog(app: AppState, close: () -> Unit) {
    var pin by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    val me = app.store.people.value.current
    AlertDialog(
        onDismissRequest = close,
        title = { Text(tr("PIN for {n}").replace("{n}", personLabel(app, app.store.people.value.names.firstOrNull { Store.personId(it) == me } ?: ""))) },
        text = {
            Column {
                Text(tr("Asked before switching to you, so others can't open your library"), style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    pin, { pin = it.filter(Char::isDigit).take(8) }, Modifier.fillMaxWidth().tvField(), singleLine = true,
                    label = { Text(tr("PIN")) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Next),
                )
                OutlinedTextField(
                    again, { again = it.filter(Char::isDigit).take(8) }, Modifier.fillMaxWidth().tvField(), singleLine = true,
                    label = { Text(tr("PIN again")) }, isError = again.length >= 4 && again != pin,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                )
            }
        },
        confirmButton = {
            TextButton(enabled = pin.length >= 4 && pin == again, onClick = { app.store.setPin(me, pin); app.toast(tr("PIN set")); close() }) { Text(tr("OK")) }
        },
        dismissButton = {
            if (app.store.hasPin(me)) TextButton(onClick = { app.store.setPin(me, null); app.toast(tr("PIN removed")); close() }) { Text(tr("Remove PIN")) }
            else TextButton(onClick = close) { Text(tr("Cancel")) }
        },
    )
}

/** a name for someone new; the first time, a name for the person whose library is here already too */
@Composable
fun AddPersonDialog(app: AppState, close: () -> Unit) {
    val p = app.store.people.value
    var name by remember { mutableStateOf("") }
    var first by remember { mutableStateOf(p.firstName) }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(tr("Add a person")) },
        text = {
            Column {
                if (p.names.isEmpty()) {
                    Text(tr("Your name (the library on this device now)"), style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(first, { first = it.take(30) }, Modifier.fillMaxWidth().tvField(), singleLine = true, keyboardOptions = NextField)
                    Spacer(Modifier.height(12.dp))
                }
                Text(tr("Their name"), style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(name, { name = it.take(30).replace(":", "") }, Modifier.fillMaxWidth().tvField(), singleLine = true)
            }
        },
        confirmButton = {
            TextButton(enabled = name.isNotBlank(), onClick = {
                if (p.names.isEmpty()) app.store.people.update { it.copy(firstName = first.trim()) }
                val id = app.store.addPerson(name.trim())
                close()
                if (app.switchPerson(id)) app.toast(tr("Now using the app: {n}").replace("{n}", name.trim()))
            }) { Text(tr("Add")) }
        },
        dismissButton = { TextButton(onClick = close) { Text(tr("Cancel")) } },
    )
}

/** the person using the app, a round letter at the right of the top bar: a click lists everyone to switch to */
@Composable
fun PersonButton(app: AppState) {
    val p = app.store.people.state.collectAsState().value
    var open by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf<String?>(null) }
    var adding by remember { mutableStateOf(false) }
    val names = p.names.ifEmpty { listOf("") }
    val me = names.firstOrNull { Store.personId(it) == p.current } ?: ""
    val c = MaterialTheme.colorScheme
    Box {
        Box(Modifier.padding(horizontal = 6.dp).size(32.dp).clip(CircleShape).clickable { open = true }) {
            PersonFace(app, p.current, Modifier.fillMaxSize()) {
                LetterFace(personLabel(app, me), Modifier.fillMaxSize(), c.primary, c.onPrimary)
            }
        }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            for (e in names) {
                val id = Store.personId(e)
                DropdownMenuItem(
                    text = { Text(personLabel(app, e), fontWeight = if (id == p.current) FontWeight.SemiBold else null) },
                    leadingIcon = { Icon(if (id == p.current) Sym.Check.fill else Sym.Person.outline, null) },
                    onClick = { open = false; if (id != p.current) picking = id },
                )
            }
            // the recommendation profiles too (Home's chip): switched from here on any page
            val prof = app.store.settings.state.collectAsState().value.profile
            val profs = remember(prof, open) { Profiles.names(app.store) }
            if (profs.size > 1) {
                HorizontalDivider()
                Text(tr("Recommendation profile"), Modifier.padding(horizontal = 16.dp, vertical = 6.dp), style = MaterialTheme.typography.labelMedium, color = c.onSurfaceVariant)
                for (n in profs) DropdownMenuItem(
                    text = { Text(profileLabel(n), fontWeight = if (n == prof) FontWeight.SemiBold else null) },
                    leadingIcon = { Icon(if (n == prof) Sym.Check.fill else Sym.Psychology.outline, null) },
                    onClick = { open = false; if (n != prof) { Profiles.switch(app.store, n); clearHome(); app.rec.clearCache() } },
                )
            }
            HorizontalDivider()
            val inc = app.store.incognito.collectAsState().value
            DropdownMenuItem(text = { Text(tr(if (inc) "Turn off incognito" else "Turn on incognito")) }, leadingIcon = { Icon(Sym.Incognito.outline, null) },
                onClick = { open = false; app.store.incognito.value = !inc; app.toast(tr(if (inc) "Incognito off" else "Incognito on: nothing you watch or search is remembered until you turn it off or close the app")) })
            DropdownMenuItem(text = { Text(tr("Add a person")) }, leadingIcon = { Icon(Sym.Add.fill, null) }, onClick = { open = false; adding = true })
            DropdownMenuItem(text = { Text(tr("People on this device")) }, leadingIcon = { Icon(Sym.Settings.outline, null) },
                onClick = { open = false; app.go(Screen.Settings) })
        }
    }
    if (adding) AddPersonDialog(app) { adding = false }
    PersonSwitch(app, picking, cancel = { picking = null }) { picking = null }
}

/** the picture a person gets when they have none: the first letter of [name] on a circle */
@Composable
fun LetterFace(name: String, modifier: Modifier, bg: Color, fg: Color, size: TextUnit = TextUnit.Unspecified) {
    Box(modifier.clip(CircleShape).background(bg), contentAlignment = Alignment.Center) {
        Text(name.take(1).uppercase(), color = fg, fontSize = size, fontWeight = FontWeight.SemiBold)
    }
}

/**
 * The built-in pictures (#655): the app's own symbols on circles of their own colour, so they work on every device,
 * a TV without a file picker too. White on colours dark enough for it, in the light and the dark theme alike;
 * kept as "b:<index>", so new ones go at the end.
 */
internal val BUILT_IN_PICTURES by lazy { listOf(
    Sym.Favorite to Color(0xFFD6455D), Sym.Music to Color(0xFF8E44AD), Sym.Gaming to Color(0xFF3F51B5),
    Sym.Sparkle to Color(0xFFC2410C), Sym.Bolt to Color(0xFFA16207), Sym.Trophy to Color(0xFF2E7D32),
    Sym.Palette to Color(0xFF00838F), Sym.Public to Color(0xFF1565C0), Sym.School to Color(0xFF6D4C41),
    Sym.LiveTv to Color(0xFF455A64),
) }

/** "b:3" -> 3; null for anything else (a picture from a file, or one this version doesn't have) */
internal fun builtInIndex(key: String?): Int? =
    key?.removePrefix("b:")?.takeIf { key.startsWith("b:") }?.toIntOrNull()?.takeIf { it in BUILT_IN_PICTURES.indices }

/** the size a picture from a file is kept at: sharp on the TV's big circle, small on disk */
const val PICTURE_SIZE = 256

/** the middle square of a [w] by [h] picture, as (left, top, side): what a person's round picture shows */
fun squareCrop(w: Int, h: Int): Triple<Int, Int, Int> {
    val s = minOf(w, h)
    return Triple((w - s) / 2, (h - s) / 2, s)
}

/** how much smaller a [w] by [h] picture can be read (a power of two) and still have [size] pixels in its square */
fun pictureSample(w: Int, h: Int, size: Int): Int {
    var n = 1
    while (minOf(w, h) / (n * 2) >= size) n *= 2
    return n
}

@Composable
private fun BuiltInFace(i: Int, modifier: Modifier) {
    val (sym, color) = BUILT_IN_PICTURES[i]
    Box(modifier.clip(CircleShape).background(color), contentAlignment = Alignment.Center) {
        Icon(sym.fill, null, Modifier.fillMaxSize(0.56f), tint = Color.White)
    }
}

/** [id]'s picture in a circle as big as [modifier]: built in or from a file; [letter] when they have none or its file is gone */
@Composable
fun PersonFace(app: AppState, id: String, modifier: Modifier, letter: @Composable () -> Unit) {
    val pic = app.store.people.state.collectAsState().value.pictures[id]
    var broken by remember(id, pic) { mutableStateOf(false) }
    val b = builtInIndex(pic)
    when {
        b != null -> BuiltInFace(b, modifier)
        pic != null && pic.startsWith("f:") && !broken -> Box(modifier) {
            var shown by remember(id, pic) { mutableStateOf(false) }
            // the letter until the file is read (the first time, e.g. "Who's watching?" at start), not an empty circle
            if (!shown) letter()
            val ctx = coil3.compose.LocalPlatformContext.current
            // the same file for each new picture: the time in [pic] tells it from the one before
            val req = remember(id, pic) { coil3.request.ImageRequest.Builder(ctx).data(app.store.pictureFile(id)).memoryCacheKey("person:$id:$pic").build() }
            coil3.compose.AsyncImage(req, null, Modifier.matchParentSize().clip(CircleShape), contentScale = ContentScale.Crop,
                onSuccess = { shown = true }, onError = { broken = true })
        }
        else -> letter()
    }
}

/** a person's picture chosen: their letter, a built-in one, or one from a file where the device can pick one (#655) */
@Composable
fun PictureDialog(app: AppState, id: String, close: () -> Unit) {
    val p = app.store.people.state.collectAsState().value
    val who = p.names.firstOrNull { Store.personId(it) == id }?.let { personLabel(app, it) } ?: ""
    val now = p.pictures[id]
    val c = MaterialTheme.colorScheme
    // a file still being read when they choose something else or leave: its late result is dropped, not saved over that
    var reading by remember { mutableStateOf(false) }
    DisposableEffect(Unit) { onDispose { reading = false } }
    fun set(key: String?) { reading = false; app.store.setPicture(id, key); close() }
    AlertDialog(
        onDismissRequest = { reading = false; close() },
        title = { Text(tr("Picture for {n}").replace("{n}", who)) },
        text = {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                PictureChoice(builtInIndex(now) == null && now?.startsWith("f:") != true, tr("First letter"), { set(null) }) {
                    LetterFace(who, it, c.primary, c.onPrimary, 22.sp)
                }
                // a name for screen readers: "Picture 3", not ten unnamed buttons
                for (i in BUILT_IN_PICTURES.indices) PictureChoice(builtInIndex(now) == i, tr("Picture {n}").replace("{n}", "${i + 1}"), { set("b:$i") }) {
                    BuiltInFace(i, it)
                }
            }
        },
        confirmButton = {
            if (app.platform.canPickPicture) TextButton(onClick = {
                reading = true
                app.platform.pickPicture(PICTURE_SIZE) { r ->
                    if (!reading) return@pickPicture
                    reading = false
                    // cancelled: the choices stay open
                    if (r == null) return@pickPicture
                    if (r.getOrNull()?.let { app.store.setPictureFile(id, it) } == true) close()
                    else app.toast(tr("The picture couldn't be opened"))
                }
            }) { Text(tr("From a file…")) }
        },
        dismissButton = { TextButton(onClick = { reading = false; close() }) { Text(tr("Cancel")) } },
    )
}

/** one of [PictureDialog]'s pictures: ringed when it is theirs now, and when a TV remote's focus is on it */
@Composable
private fun PictureChoice(chosen: Boolean, label: String?, onClick: () -> Unit, face: @Composable (Modifier) -> Unit) {
    val src = remember { MutableInteractionSource() }
    val focused by src.collectIsFocusedAsState()
    val c = MaterialTheme.colorScheme
    val ring: Dp = if (focused) 3.dp else 2.dp
    Box(
        Modifier.size(60.dp).clip(CircleShape)
            .border(ring, if (focused) c.onSurface else if (chosen) c.primary else Color.Transparent, CircleShape)
            .clickable(src, LocalIndication.current, onClick = onClick)
            .let { m -> if (label != null) m.semantics { contentDescription = label } else m }
            .padding(5.dp),
    ) { face(Modifier.fillMaxSize()) }
}
