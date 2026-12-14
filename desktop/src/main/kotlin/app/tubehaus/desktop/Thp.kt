package app.tubehaus.desktop

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.ptr.FloatByReference
import com.sun.jna.ptr.IntByReference

/** thplay, the app's own player library (player/thplay): FFmpeg's decoders with the rest in Rust */
@Suppress("FunctionName")
internal interface LibThp : Library {
    fun thp_new(): Pointer?
    fun thp_free(p: Pointer)
    fun thp_load(p: Pointer, video: String, audio: String?, headers: String?, startMs: Long, flags: Int): Int
    fun thp_stop(p: Pointer)
    fun thp_play(p: Pointer)
    fun thp_pause(p: Pointer)
    fun thp_seek(p: Pointer, ms: Long)
    fun thp_set_speed(p: Pointer, v: Double)
    fun thp_set_pitch(p: Pointer, semitones: Double)
    fun thp_set_loop(p: Pointer, on: Int)
    fun thp_set_volume(p: Pointer, v: Double)
    fun thp_set_muted(p: Pointer, on: Int)
    fun thp_set_hwdec(p: Pointer, on: Int)
    fun thp_set_light(p: Pointer, on: Int)
    fun thp_set_sound(p: Pointer, gainDb: Double, eq: FloatArray?, width: Int, balance: Int, night: Int)
    fun thp_set_picture(p: Pointer, brightness: Int, contrast: Int, saturation: Int, gamma: Int, sharpness: Int)
    fun thp_set_buffer(p: Pointer, aheadSecs: Double, maxBytes: Long)
    fun thp_audio_devices(): Pointer?
    fun thp_free_str(s: Pointer?)
    fun thp_set_audio_device(p: Pointer, name: String?)
    fun thp_state(p: Pointer, st: ThpState)
    fun thp_error(p: Pointer): Pointer?
    fun thp_render(p: Pointer, dst: Pointer, w: Int, h: Int, stride: Int, force: Int): Int
    fun thp_snapshot(p: Pointer, dst: Pointer, w: Int, h: Int, stride: Int): Int
    fun thp_video_size(p: Pointer, w: IntByReference, h: IntByReference, dar: FloatByReference)

    companion object {
        const val LIVE = 1
        const val PAUSED = 2
        const val LOOP = 4

        /** next to the app (its resources folder), else wherever the system looks (a build run from Gradle) */
        val lib: LibThp? by lazy {
            val opts = mapOf(Library.OPTION_STRING_ENCODING to "UTF-8")
            val dir = System.getProperty("compose.application.resources.dir")
            val names = listOf("thplay.dll", "libthplay.so", "libthplay.dylib")
            val here = dir?.let { d -> names.map { java.io.File(d, it) }.firstOrNull { it.isFile } }
            runCatching { Native.load(here?.absolutePath ?: "thplay", LibThp::class.java, opts) }
                .onFailure { System.err.println("thplay: ${it.message?.lineSequence()?.firstOrNull()}") }
                .getOrNull()
        }

        fun string(l: LibThp, p: Pointer?): String? = p?.let { try { it.getString(0, "UTF-8") } finally { l.thp_free_str(it) } }

        const val MISSING = "The video player couldn't start. Reinstalling TubeHaus should bring it back."
    }
}

/** what thp_state fills in (ThpState in player/thplay/src/lib.rs, field for field) */
@Structure.FieldOrder("pos_ms", "dur_ms", "buffered_ms", "playing", "paused", "buffering", "ended", "error",
    "has_audio", "audio_out_ok", "audio_failed", "first_frame", "live", "speed")
internal class ThpState : Structure() {
    @JvmField var pos_ms: Long = 0
    @JvmField var dur_ms: Long = 0
    @JvmField var buffered_ms: Long = 0
    @JvmField var playing: Int = 0
    @JvmField var paused: Int = 0
    @JvmField var buffering: Int = 0
    @JvmField var ended: Int = 0
    @JvmField var error: Int = 0
    @JvmField var has_audio: Int = 0
    @JvmField var audio_out_ok: Int = 0
    @JvmField var audio_failed: Int = 0
    @JvmField var first_frame: Int = 0
    @JvmField var live: Int = 0
    @JvmField var speed: Double = 1.0
    // pictures dropped: decoded too late, or passed over when drawing; and whether the graphics card decodes
    @JvmField var late_frames: Long = 0
    @JvmField var passed_frames: Long = 0
    @JvmField var hw_decoding: Int = 0
}
