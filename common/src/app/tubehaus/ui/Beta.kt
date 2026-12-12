package app.tubehaus.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.tubehaus.data.storeJson
import app.tubehaus.engine.Net
import app.tubehaus.engine.Sys
import app.tubehaus.engine.hex
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okio.FileSystem
import okio.Path
import kotlin.random.Random

/**
 * Supporter preview: this build opens only with a supporter's activation code.
 * The server knows each code, how many devices may use it, and whether it was turned off.
 * A device that was let in keeps working for [GRACE_MS] without reaching the server.
 */
object Beta {
    const val SERVER = "https://tubehaus-beta.biolend83.workers.dev/beta"
    private const val GRACE_MS = 7L * 24 * 3600 * 1000
    private const val RECHECK_MS = 12L * 3600 * 1000

    @Serializable
    data class Saved(val code: String = "", val device: String = "", val okAt: Long = 0, val ended: String = "")

    sealed interface Status {
        data object Need : Status
        data object Open : Status
        data class Ended(val msg: String) : Status
    }

    private var file: Path? = null
    private var saved = Saved()
    val status = MutableStateFlow<Status>(Status.Need)

    fun init(dir: Path) {
        file = dir / "beta.json"
        saved = runCatching { storeJson.decodeFromString(Saved.serializer(), FileSystem.SYSTEM.read(dir / "beta.json") { readUtf8() }) }.getOrNull() ?: Saved()
        if (saved.device.isEmpty()) save(saved.copy(device = Random.nextBytes(12).hex()))
        status.value = when {
            saved.ended.isNotEmpty() -> Status.Ended(saved.ended)
            saved.code.isNotEmpty() && Sys.nowMs() - saved.okAt < GRACE_MS -> Status.Open
            else -> Status.Need
        }
    }

    private fun save(s: Saved) {
        saved = s
        val f = file ?: return
        runCatching { FileSystem.SYSTEM.write(f) { writeUtf8(storeJson.encodeToString(Saved.serializer(), s)) } }
    }

    private suspend fun ask(path: String, code: String): JsonObject? = withContext(Sys.IO) {
        val body = buildJsonObject { put("code", code); put("device", saved.device) }.toString()
        runCatching { storeJson.parseToJsonElement(Net.post("$SERVER/$path", body)) as? JsonObject }.getOrNull()
    }

    /** null: let in; otherwise the reason to show */
    suspend fun activate(raw: String): String? {
        val code = raw.trim().uppercase()
        if (code.isEmpty()) return "Enter your code."
        val r = ask("activate", code) ?: return "Couldn't reach the server. Check your connection and try again."
        if (r["ok"]?.jsonPrimitive?.boolean == true) {
            save(saved.copy(code = code, okAt = Sys.nowMs(), ended = ""))
            status.value = Status.Open
            return null
        }
        return r["msg"]?.jsonPrimitive?.contentOrNull ?: "This code didn't work."
    }

    /** now and then: still allowed? A server that can't be reached changes nothing until the grace runs out */
    suspend fun recheck() {
        if (saved.code.isEmpty() || Sys.nowMs() - saved.okAt < RECHECK_MS) return
        val r = ask("check", saved.code) ?: return
        val ok = r["ok"]?.jsonPrimitive?.boolean == true
        val why = r["why"]?.jsonPrimitive?.contentOrNull
        val msg = r["msg"]?.jsonPrimitive?.contentOrNull
        when {
            ok -> save(saved.copy(okAt = Sys.nowMs()))
            why == "ended" -> { save(saved.copy(ended = msg ?: "The preview has ended. Please update to the released version.")); status.value = Status.Ended(saved.ended) }
            else -> { save(saved.copy(code = "", okAt = 0)); status.value = Status.Need }
        }
    }
}

@Composable
fun BetaGate(content: @Composable () -> Unit) {
    val st by Beta.status.collectAsState()
    LaunchedEffect(Unit) { Beta.recheck() }
    when (val s = st) {
        Beta.Status.Open -> content()
        is Beta.Status.Ended -> BetaPage("TubeHaus preview") {
            Text(s.msg, textAlign = TextAlign.Center)
            Text("github.com/biolend83/tubehaus/releases", color = MaterialTheme.colorScheme.primary)
        }
        Beta.Status.Need -> BetaPage("Supporter preview") {
            var code by remember { mutableStateOf("") }
            var err by remember { mutableStateOf<String?>(null) }
            var busy by remember { mutableStateOf(false) }
            val scope = rememberCoroutineScope()
            Text("Thanks for supporting TubeHaus! Enter the activation code you were sent.", textAlign = TextAlign.Center)
            OutlinedTextField(code, { code = it; err = null }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Activation code") }, isError = err != null)
            err?.let { Text(it, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center) }
            if (busy) CircularProgressIndicator()
            else Button({ busy = true; scope.launch { err = Beta.activate(code); busy = false } }) { Text("Activate") }
        }
    }
}

@Composable
private fun BetaPage(title: String, body: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 460.dp).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Logo(Modifier.padding(bottom = 8.dp))
            Text(title, style = MaterialTheme.typography.headlineSmall)
            body()
        }
    }
}
