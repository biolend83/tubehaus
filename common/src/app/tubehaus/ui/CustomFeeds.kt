package app.tubehaus.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.tubehaus.data.CustomFeed
import app.tubehaus.engine.Item
import app.tubehaus.engine.Page
import app.tubehaus.engine.SearchOptions
import app.tubehaus.engine.Video
import app.tubehaus.engine.YouTube
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * Custom feeds (YouTube's, without the account or the AI): you describe one in a few words ("woodworking,
 * japanese home cooking, no shorts, not reactions") and it is made of searches for each part, newest first,
 * mixed one from each in turn. "no …" / "not …" / "-word" parts are kept out of the titles.
 */
object Feeds {
    data class Plan(val asks: List<String>, val without: List<String>, val noShorts: Boolean, val long: Boolean)

    fun plan(prompt: String): Plan {
        val parts = prompt.split(',', ';', '\n', '/').flatMap { it.split(" and ", " & ", " 그리고 ") }.map { it.trim() }.filter { it.isNotEmpty() }
        val without = ArrayList<String>()
        val asks = ArrayList<String>()
        var noShorts = false
        var long = false
        for (p in parts) {
            val l = p.lowercase()
            val neg = listOf("no ", "not ", "without ", "-", "except ").firstOrNull { l.startsWith(it) }
            when {
                neg != null -> {
                    val w = l.removePrefix(neg).trim()
                    if (w.startsWith("short")) noShorts = true else if (w.isNotEmpty()) without += w.removeSuffix("s")
                }
                l == "long videos" || l == "long" || l.startsWith("long videos") -> long = true
                else -> asks += p
            }
        }
        return Plan(asks.take(6).ifEmpty { listOf(prompt.trim()) }, without, noShorts, long)
    }

    private const val SEP = "\u0001"
    private const val KV = "\u0002"

    private fun keep(p: Plan, i: Item): Boolean {
        if (i !is Video) return false
        if (p.noShorts && i.short) return false
        if (p.long && i.lengthSec in 1..1199) return false
        val t = i.title.lowercase()
        return p.without.none { it in t }
    }

    /** one from each search in turn, with the searches' next pages as the next token */
    private fun mix(p: Plan, pages: List<Pair<Int, Page<Item>>>): Page<Item> {
        val lists = pages.map { (_, pg) -> pg.items.filter { keep(p, it) } }
        val out = ArrayList<Item>()
        val seen = HashSet<String>()
        var k = 0
        while (lists.any { k < it.size }) {
            for (l in lists) l.getOrNull(k)?.let { if (seen.add(it.id)) out += it }
            k++
        }
        val next = pages.mapNotNull { (i, pg) -> pg.next?.let { "$i$KV$it" } }.joinToString(SEP).ifEmpty { null }
        return Page(out, next)
    }

    suspend fun first(f: CustomFeed): Page<Item> = coroutineScope {
        val p = plan(f.prompt)
        val o = SearchOptions(type = 1, sort = 2, duration = if (p.long) 2 else 0)
        mix(p, p.asks.mapIndexed { i, q -> async { i to runCatching { YouTube.search(q, o) }.getOrDefault(Page<Item>(emptyList())) } }.awaitAll())
    }

    suspend fun more(f: CustomFeed, token: String): Page<Item> = coroutineScope {
        val p = plan(f.prompt)
        val parts: List<Pair<Int, String>> = token.split(SEP).mapNotNull { e -> e.substringBefore(KV).toIntOrNull()?.let { it to e.substringAfter(KV) } }
        mix(p, parts.map { (i, t) -> async { i to runCatching { YouTube.searchMore(t) }.getOrDefault(Page<Item>(emptyList())) } }.awaitAll())
    }
}

@Composable
fun FeedScreen(app: AppState, name: String) {
    val f = app.store.settings.value.feeds.firstOrNull { it.name == name } ?: run { Empty(tr("This feed was removed")); return }
    val scope = rememberCoroutineScope { Quiet }
    val pager = rememberPager("feed:" + f.name + "\u0000" + f.prompt, { Feeds.first(f) }, { Feeds.more(f, it) })
    var editing by remember { mutableStateOf(false) }
    if (editing) FeedDialog(app, f) { editing = false }
    val header: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth().padding(end = 8.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                SectionTitle(f.name)
                Text(f.prompt, Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = { editing = true }) { Text(tr("Edit")) }
        }
    }
    when {
        pager.items.isEmpty() && pager.error != null -> Problem(pager.error!!) { scope.launch { pager.load() } }
        pager.items.isEmpty() && (pager.loading || !pager.started) -> Skeleton()
        pager.items.isEmpty() -> Column { header(); Empty(tr("Nothing found for these words. Try others")) }
        else -> ItemGrid(pager.items, app, loading = pager.loading, onEnd = { pager.loadMore() }, ended = pager.started && pager.next == null && pager.failed == null, header = header, playsOn = true)
    }
}

/** making a feed (no [old]) or changing one: its name and what it should show, in your words */
@Composable
fun FeedDialog(app: AppState, old: CustomFeed?, done: () -> Unit) {
    var name by remember { mutableStateOf(old?.name ?: "") }
    var prompt by remember { mutableStateOf(old?.prompt ?: "") }
    val taken = name.trim() != old?.name && app.store.settings.value.feeds.any { it.name == name.trim() }
    AlertDialog(
        onDismissRequest = done,
        title = { Text(tr(if (old == null) "New custom feed" else "Edit feed")) },
        text = {
            Column {
                OutlinedTextField(name, { name = it.take(40) }, singleLine = true, label = { Text(tr("Name")) }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(prompt, { prompt = it.take(300) }, label = { Text(tr("What should it show?")) }, minLines = 2,
                    placeholder = { Text(tr("e.g. woodworking, japanese home cooking, no shorts, not reactions")) },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
                Text(tr("Separate topics with commas. \"no …\" keeps a word out; \"no shorts\" and \"long videos\" work too."),
                    Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (taken) Text(tr("That name is already used"), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(enabled = name.isNotBlank() && prompt.isNotBlank() && !taken, onClick = {
                val nf = CustomFeed(name.trim(), prompt.trim())
                app.store.settings.update { s -> s.copy(feeds = if (old == null) s.feeds + nf else s.feeds.map { if (it.name == old.name) nf else it }) }
                done()
                if (old == null || app.current != Screen.Feed(nf.name)) app.go(Screen.Feed(nf.name))
            }) { Text(tr("Save")) }
        },
        dismissButton = {
            Row {
                if (old != null) TextButton(onClick = {
                    app.store.settings.update { s -> s.copy(feeds = s.feeds.filter { it.name != old.name }) }
                    done(); app.back()
                }) { Text(tr("Delete")) }
                TextButton(onClick = done) { Text(tr("Cancel")) }
            }
        },
    )
}
