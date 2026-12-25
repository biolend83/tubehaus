package app.tubehaus.engine

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.function
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.serialization.json.JsonPrimitive
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * The JavaScript engine [JsSabr] runs its page in: QuickJS everywhere ([QuickJsRuntime]), or V8 where the app
 * carries it (Android on arm64: android's V8Runtime, which compiles the page's code and is many times faster on a phone).
 * Values between the two sides: strings, numbers, booleans, null, and bytes (ByteArray here, Uint8Array there).
 * Every call goes to the engine's one thread.
 */
interface JsRuntime {
    /** a global JavaScript function [name] that calls [f] and returns its answer */
    fun function(name: String, f: (Array<Any?>) -> Any?)
    /** a global JavaScript function [name] that returns a promise of [f]'s answer */
    fun asyncFunction(name: String, f: suspend (Array<Any?>) -> Any?)
    /** runs [code] (a script) and gives its value */
    suspend fun evaluate(code: String, name: String): Any?
    /** runs [code] (an expression giving a promise) until that promise settles; throws when it is rejected */
    suspend fun await(code: String, name: String)
    fun close()
}

/**
 * [JsRuntime] in QuickJS (quickjs-kt): every platform.
 *
 * quickjs-kt 1.0.5 keeps every promise of an async function, with its answer, until the engine closes, and never frees
 * the copy it makes of a ByteArray for JavaScript: with SABR some two bytes for each byte of the video (#651). So an
 * async function's promise carries only a number, for which the page's side takes the answer with a plain call, and
 * bytes cross as ints, four to one (their arrays it frees), in a list that the page's side makes a Uint8Array again.
 */
@OptIn(ExperimentalUnsignedTypes::class)
class QuickJsRuntime(private val thread: CoroutineDispatcher, memory: Long, stack: Long) : JsRuntime {
    private val q = QuickJs.create(thread).apply { memoryLimit = memory; maxStackSize = stack }
    private val answers = ConcurrentHashMap<Int, Any?>()
    private val ids = AtomicInteger()
    // the page's side of the functions bound since the last evaluation
    private val unset = ArrayList<String>()
    private fun inn(a: Array<Any?>) = Array(a.size) { i -> a[i].let { if (it is UByteArray) it.asByteArray() else it } }
    private fun out(v: Any?): Any? {
        if (v !is ByteArray) return v
        val ints = IntArray((v.size + 3) / 4)
        ByteBuffer.wrap(if (v.size % 4 == 0) v else v.copyOf(ints.size * 4)).order(ByteOrder.nativeOrder()).asIntBuffer().get(ints)
        return listOf(ints, v.size)
    }
    private fun bind(name: String, how: String) {
        synchronized(unset) { unset += "(f=>{globalThis[${JsonPrimitive(name)}]=(...a)=>$how})(globalThis[${JsonPrimitive(RAW + name)}])" }
    }
    private suspend fun ready() {
        val s = synchronized(unset) { unset.joinToString(";").also { unset.clear() } }
        if (s.isNotEmpty()) q.evaluate<Any?>(BYTES + s, "host.js", false)
    }
    init { function("__thTake") { a -> answers.remove((a[0] as Number).toInt()) } }
    override fun function(name: String, f: (Array<Any?>) -> Any?) { q.function(RAW + name) { a -> out(f(inn(a))) }; bind(name, "__thBytes(f(...a))") }
    override fun asyncFunction(name: String, f: suspend (Array<Any?>) -> Any?) {
        q.asyncFunction(RAW + name) { a -> f(inn(a)).let { if (it == null || it == Unit) it else ids.incrementAndGet().also { id -> answers[id] = it } } }
        bind(name, "f(...a).then(t=>t==null?t:__thTake(t))")
    }
    override suspend fun evaluate(code: String, name: String): Any? { ready(); return q.evaluate<Any?>(code, name, false) }
    override suspend fun await(code: String, name: String) { ready(); q.evaluate<Any?>("await ($code)", name, false) }
    // on the engine's own thread, after what runs there now: close() frees the engine even while a job of an async function
    // is in it on that thread, and the app went down in QuickJS (EXCEPTION_ACCESS_VIOLATION in executePendingJob)
    override fun close() { thread.dispatch(kotlin.coroutines.EmptyCoroutineContext, Runnable { runCatching { q.close() } }) }

    private companion object {
        const val RAW = "__thRaw_"
        // out's list back to bytes: the ints' own bytes, cut to the length (a copy, not a view: quickjs-kt hands Kotlin
        // a view's whole buffer)
        const val BYTES = "globalThis.__thBytes=v=>{if(!Array.isArray(v))return v;const u=new Uint8Array(new Int32Array(v[0]).buffer);" +
            "return u.length===v[1]?u:u.slice(0,v[1])};"
    }
}
