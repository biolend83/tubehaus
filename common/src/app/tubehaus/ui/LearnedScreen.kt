package app.tubehaus.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.tubehaus.data.RecSync
import app.tubehaus.data.ServerSync
import app.tubehaus.rec.Learn
import app.tubehaus.rec.Profiles
import kotlin.math.abs
import androidx.compose.material3.Icon

/** Everything the recommenders learned, and a way to change or wipe it. */
@Composable
fun LearnedScreen(app: AppState) {
    val t by app.store.taste.state.collectAsState()
    val st by app.store.settings.state.collectAsState()
    val parked by app.store.profiles.state.collectAsState()
    val names = remember(st.profile, parked) { Profiles.names(app.store) }
    var confirm by remember { mutableStateOf(false) }
    var naming by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<String?>(null) }
    var addingTopic by remember { mutableStateOf(false) }
    // the first start's topics, picked again (they add to what was learned, nothing is lost)
    var picking by remember { mutableStateOf(false) }
    // synced with the server's account: what is shown comes from it, and the next sync would undo a change made here
    val synced = RecSync.on(st)
    if (picking) { TopicPicker(app) { picking = false; app.rec.clearCache() }; return }
    Narrow {
        LazyColumn(Modifier.fillMaxSize()) {
            item { SectionTitle(tr("Profiles")) }
            item {
                Text(
                    tr("Separate tastes, such as one for documentaries and one for music. What you watch teaches only the profile in use; switch it from Home."),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            items(names, key = { "p:" + it }) { n ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(profileLabel(n), Modifier.weight(1f), maxLines = 1)
                    if (n == st.profile) Text(tr("In use"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 12.dp))
                    else TextButton(onClick = { Profiles.switch(app.store, n); app.rec.clearCache(); clearHome() }) { Text(tr("Use")) }
                    Box {
                        var menu by remember { mutableStateOf(false) }
                        TextButton(onClick = { menu = true }) {
                            androidx.compose.material3.Icon(Sym.MoreVert.fill, tr("More"), Modifier.size(18.dp))
                        }
                        DropdownMenu(menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text(tr("Export")) }, onClick = {
                                menu = false
                                val (file, bytes) = Profiles.export(app.store, n)
                                app.platform.saveFile(file, "application/json", bytes) { ok -> if (ok) app.toast(tr("Saved")) }
                            })
                            if (n.isNotEmpty()) {
                                DropdownMenuItem(text = { Text(tr("Rename")) }, onClick = { menu = false; renaming = n })
                                DropdownMenuItem(text = { Text(tr("Delete")) }, onClick = { menu = false; deleting = n })
                            }
                        }
                    }
                }
            }
            item {
                Row(Modifier.padding(horizontal = 8.dp)) {
                    TextButton(onClick = { naming = true }) { Text(tr("New profile")) }
                    TextButton(onClick = {
                        app.platform.openTextFile { text ->
                            if (text != null && importProfile(app, text) == null) app.toast(tr("This file isn't a TubeHaus profile"))
                        }
                    }) { Text(tr("Import a profile")) }
                }
            }
            if (names.size > 1) item { SectionTitle(tr("Profile: {p}").replace("{p}", profileLabel(st.profile))) }
            item {
                Column(Modifier.padding(16.dp)) {
                    Text(tr("What TubeHaus learned about you"), style = MaterialTheme.typography.titleLarge)
                    Text(
                        if (synced) tr("Learned on {s} from what you watch on all your devices, and kept there. Old tastes fade by themselves. Start over clears it there too.")
                            .replace("{s}", st.server.substringAfter("://"))
                        else tr("Worked out on this device from what you watch, how much of it, and what you like, skip or hide. Old tastes fade by themselves. Nothing here is sent anywhere."),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp),
                    )
                    TextButton(onClick = { confirm = true }) { Text(tr("Start over")) }
                }
            }
            item { SectionTitle(tr("Channels")) }
            val ch = t.ch.entries.sortedByDescending { it.value }
            if (ch.isEmpty()) item { Empty(tr("Nothing yet")) }
            items(ch.take(100), key = { "c" + it.key }) { (cid, score) ->
                Score(t.names[cid] ?: cid, score, onClick = { app.go(Screen.Channel(cid, t.names[cid] ?: "")) },
                    remove = if (synced) null else { { app.store.taste.update { x -> x.copy(ch = x.ch - cid) } } })
            }
            item { SectionTitle(tr("Topics")) }
            // an interest of your own: it counts as strongly liked from the start
            if (!synced) item {
                Row(Modifier.padding(horizontal = 8.dp)) {
                    TextButton(onClick = { addingTopic = true }) { Text(tr("Add a topic")) }
                    TextButton(onClick = { picking = true }) { Text(tr("Pick your interests")) }
                }
            }
            val kw = t.kw.entries.sortedByDescending { it.value }
            if (kw.isEmpty()) item { Empty(tr("Nothing yet")) }
            items(kw.take(150), key = { "k" + it.key }) { (k, score) ->
                Score(k, score, onClick = null, remove = if (synced) null else { { app.store.taste.update { x -> x.copy(kw = x.kw - k) } } })
            }
            if (t.hiddenChannels.isNotEmpty()) {
                item { SectionTitle(tr("Channels you hid")) }
                // (once the connected server took the list, data/ServerSync: one before 2.6 keeps none)
                if (st.blockedSentTo.isNotEmpty() && st.blockedSentTo == ServerSync.normalize(st.server)) item {
                    Text(tr("Hidden on all devices connected to {s}.").replace("{s}", st.server.substringAfter("://")),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                }
                items(t.hiddenChannels, key = { "h$it" }) { cid ->
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(t.names[cid] ?: cid, Modifier.weight(1f))
                        TextButton(onClick = {
                            app.store.taste.update { x -> x.copy(hiddenChannels = x.hiddenChannels - cid, ch = x.ch - cid) }
                            app.store.pushBlock(cid, t.names[cid] ?: cid, false)
                        }) { Text(tr("Show again")) }
                    }
                }
            }
        }
    }
    if (addingTopic) NameDialog(tr("Add a topic"), "", { addingTopic = false }) { name ->
        val w = name.trim()
        if (w.isNotEmpty()) { Learn.pickTopics(app.store, listOf(w)); app.rec.clearCache(); clearHome() }
    }
    if (naming) NameDialog(tr("New profile"), "", { naming = false }) { name ->
        if (name in names) app.toast(tr("That name is already used"))
        else { Profiles.switch(app.store, name); app.rec.clearCache(); clearHome() }
    }
    renaming?.let { old ->
        NameDialog(tr("Rename"), old, { renaming = null }) { name ->
            if (name != old && !Profiles.rename(app.store, old, name)) app.toast(tr("That name is already used"))
        }
    }
    deleting?.let { n ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(tr("Delete the profile “{p}”?").replace("{p}", n)) },
            text = { Text(tr("What it learned is forgotten. Your library stays.")) },
            confirmButton = { TextButton(onClick = { Profiles.delete(app.store, n); app.rec.clearCache(); clearHome(); deleting = null }) { Text(tr("Delete")) } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(tr("Cancel")) } },
        )
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(tr("Forget everything TubeHaus learned?")) },
        text = { Text(tr("Your subscriptions, history and playlists stay.")) },
        confirmButton = { TextButton(onClick = { Learn.reset(app.store); RecSync.reset(app.store); app.rec.clearCache(); confirm = false }) { Text(tr("Start over")) } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text(tr("Cancel")) } },
    )
}

@Composable
private fun Score(label: String, score: Double, onClick: (() -> Unit)?, remove: (() -> Unit)?) {
    Row(
        Modifier.fillMaxWidth().let { if (onClick != null) it.clickable(onClick = onClick) else it }.padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f), maxLines = 1)
        Box(Modifier.width(100.dp).height(6.dp).background(MaterialTheme.colorScheme.surfaceVariant)) {
            Box(Modifier.fillMaxWidth((abs(score) / 10).toFloat().coerceIn(0.02f, 1f)).height(6.dp).background(if (score >= 0) Blue else Red))
        }
        if (remove != null) TextButton(onClick = remove) { Text(tr("Forget")) }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outline)
}
