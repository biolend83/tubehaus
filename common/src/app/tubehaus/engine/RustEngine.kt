package app.tubehaus.engine

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.concurrent.Volatile

/**
 * The engine every device is moving to (engine-rs: Rust running common/engine/engine.js), where this build carries
 * it (Android's libtubehaus.so), behind Settings → "Rust engine (test)". Search, videos and channels go through it;
 * anything it can't answer is asked the usual way, so switching it on can't leave a page empty.
 */
object RustEngine {
    /** the library's call: method and JSON arguments → {"ok": …} or {"error", "kind"}; null in builds without it */
    @Volatile var call: ((String, String) -> String)? = null
    /** the library's init, for the language and region */
    @Volatile var init: ((String) -> Unit)? = null
    @Volatile var on = false
    val available: Boolean get() = call != null

    @Volatile private var told = ""

    /** its answer to [method], or null to ask the usual way (off, not in this build, or it failed) */
    fun ask(method: String, args: JsonObject): JsonElement? {
        if (!on) return null
        val c = call ?: return null
        val lang = InnerTube.hl + "/" + InnerTube.gl
        if (lang != told) {
            init?.invoke("""{"lang":"${InnerTube.hl}","region":"${InnerTube.gl}"}""")
            told = lang
        }
        return try {
            val r = json.parseToJsonElement(c(method, args.toString())).jsonObject
            r["ok"] ?: run { Diag.note("rust engine", "$method: ${r["error"]}"); null }
        } catch (e: Exception) {
            Diag.note("rust engine", e)
            null
        }
    }
}
