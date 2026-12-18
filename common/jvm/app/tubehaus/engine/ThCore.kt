package app.tubehaus.engine

/** libtubehaus (engine-rs) through JNI, where the app carries it: hands its calls to [RustEngine] */
object ThCore {
    @JvmStatic private external fun init(config: String)
    @JvmStatic private external fun call(method: String, args: String): String

    /** loads the library when it is there; false when this build has none */
    fun load(): Boolean {
        if (RustEngine.available) return true
        if (runCatching { System.loadLibrary("tubehaus") }.isFailure) return false
        RustEngine.init = { init(it) }
        RustEngine.call = { m, a -> call(m, a) }
        return true
    }
}
