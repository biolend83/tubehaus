package app.tubehaus.desktop

import androidx.compose.runtime.snapshotFlow
import app.tubehaus.ui.AppState
import app.tubehaus.ui.PlayerState
import com.sun.jna.Callback
import com.sun.jna.CallbackReference
import com.sun.jna.Function
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.awt.Frame
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Windows' media panel (the volume flyout, the lock screen, Bluetooth headsets): what plays (title, channel or
 * artist, picture), whether it plays, and its buttons (play, pause, next, previous), as MacMediaControls does
 * for macOS. It is the System Media Transport Controls of the app's window, a WinRT object: there is no Java
 * for WinRT, so it is reached through JNA as plain COM, each call by its place in the interface's table
 * (Windows.Media.h). The buttons call back into a small COM object made here. Anything that fails leaves the
 * panel off and the app as it was.
 */
class WindowsMediaSession(private val app: AppState, private val frame: () -> Frame?) {
    private interface Combase : Library {
        fun RoInitialize(type: Int): Int
        fun RoGetActivationFactory(classId: Pointer, iid: Pointer, factory: PointerByReference): Int
        fun WindowsCreateString(s: WString, length: Int, out: PointerByReference): Int
        fun WindowsDeleteString(s: Pointer?): Int
    }

    /** IUnknown::QueryInterface, AddRef, Release, then ITypedEventHandler::Invoke */
    private fun interface QueryInterface : Callback { fun invoke(self: Pointer, iid: Pointer, out: Pointer): Int }
    private fun interface AddRef : Callback { fun invoke(self: Pointer): Int }
    private fun interface Invoke : Callback { fun invoke(self: Pointer, sender: Pointer?, args: Pointer?): Int }

    // every COM call runs on this one thread, which joins the multithreaded apartment once
    private val com = Executors.newSingleThreadExecutor { r -> Thread(r, "media-session").apply { isDaemon = true } }
    private var combase: Combase? = null
    private var smtc: Pointer? = null
    private var updater: Pointer? = null
    private var told: Any? = null
    private var toldStatus = -1

    // the button handler: a COM object of four functions; JNA keeps only weak references, so all held here
    private val handlerIid = guid("0557e996-7b23-5bae-aa81-ea0d671143a4")
    private val unknownIid = guid("00000000-0000-0000-c000-000000000046")
    private val agileIid = guid("94ea2b94-e9cc-49e0-c0ff-ee64ca8f5b90")
    private val qi = QueryInterface { self, iid, out ->
        val want = iid.getByteArray(0, 16)
        if (want.contentEquals(handlerIid.getByteArray(0, 16)) || want.contentEquals(unknownIid.getByteArray(0, 16)) ||
            want.contentEquals(agileIid.getByteArray(0, 16))) { out.setPointer(0, self); S_OK } else { out.setPointer(0, Pointer.NULL); E_NOINTERFACE }
    }
    // made once and kept for as long as the app runs: counting references would change nothing
    private val ref = AddRef { 2 }
    private val invoke = Invoke { _, _, args ->
        // ISystemMediaTransportControlsButtonPressedEventArgs::get_Button
        if (args != null) runCatching { val b = IntByReference(-1); fn(args, 6).invokeInt(arrayOf(args, b)); pressed(b.value) }
        S_OK
    }
    private val handlerTable = Memory(4L * Native.POINTER_SIZE).apply {
        setPointer(0, CallbackReference.getFunctionPointer(qi))
        setPointer(1L * Native.POINTER_SIZE, CallbackReference.getFunctionPointer(ref))
        setPointer(2L * Native.POINTER_SIZE, CallbackReference.getFunctionPointer(ref))
        setPointer(3L * Native.POINTER_SIZE, CallbackReference.getFunctionPointer(invoke))
    }
    private val handler = Memory(Native.POINTER_SIZE.toLong()).apply { setPointer(0, handlerTable) }

    fun start() {
        if (!System.getProperty("os.name").startsWith("Windows")) return
        app.scope.launch(Dispatchers.Default) {
            // the window has to be on screen: the panel belongs to it
            var f = frame()
            while (f == null || !f.isDisplayable) { delay(250); f = frame() }
            val hwnd = Native.getComponentPointer(f) ?: return@launch
            val ok = runOnCom { open(hwnd) } ?: false
            if (!ok) return@launch
            val pb = app.playback
            val what = snapshotFlow { listOf(pb.video, pb.song, pb.details) }
            combine(app.player.state, what) { s, _ -> s }.collect { s -> runOnCom { show(s) } }
        }
    }

    private fun <T> runOnCom(block: () -> T): T? = runCatching { com.submit<T> { block() }.get() }
        .onFailure { System.err.println("media session: ${it.cause?.message ?: it.message}") }.getOrNull()

    private fun open(hwnd: Pointer): Boolean {
        val cb = Native.load("combase", Combase::class.java)
        combase = cb
        cb.RoInitialize(RO_INIT_MULTITHREADED)
        val interop = factory("Windows.Media.SystemMediaTransportControls", "ddb0472d-c911-4a1f-86d9-dc3d71a95f5a") ?: return false
        // ISystemMediaTransportControlsInterop::GetForWindow
        val out = PointerByReference()
        val hr = fn(interop, 6).invokeInt(arrayOf(interop, hwnd, guid("99fa3ff4-1742-42a6-902e-087d41f965ec"), out))
        val s = out.value
        if (hr != S_OK || s == null) { System.err.println("media session: GetForWindow failed (${hr.toUInt().toString(16)})"); return false }
        smtc = s
        call(s, 11, 1)             // put_IsEnabled
        call(s, 13, 1)             // put_IsPlayEnabled
        call(s, 17, 1)             // put_IsPauseEnabled
        call(s, 15, 1)             // put_IsStopEnabled
        val token = Memory(8)
        fn(s, 32).invokeInt(arrayOf(s, handler, token))   // add_ButtonPressed
        updater = call(s, 8, out = true)                   // get_DisplayUpdater
        return true
    }

    private fun show(st: PlayerState) {
        val s = smtc ?: return
        val u = updater ?: return
        val pb = app.playback
        val v = pb.video
        val song = pb.song
        // nothing loaded: the panel goes away
        val status = when {
            v == null && song == null -> STATUS_CLOSED
            st.playing -> STATUS_PLAYING
            st.ended -> STATUS_STOPPED
            else -> STATUS_PAUSED
        }
        if (status != toldStatus) { call(s, 7, status); toldStatus = status }   // put_PlaybackStatus
        call(s, 25, if (status != STATUS_CLOSED) 1 else 0)                        // put_IsPreviousEnabled
        call(s, 27, if (pb.next != null) 1 else 0)                                // put_IsNextEnabled
        if (status == STATUS_CLOSED) { if (told != null) { call(u, 16); call(u, 17); told = null }; return }   // ClearAll, Update
        val title = song?.title ?: pb.details?.title?.ifEmpty { null } ?: v?.title.orEmpty()
        val by = song?.artist ?: pb.details?.author?.ifEmpty { null } ?: v?.author.orEmpty()
        val art = song?.art?.ifEmpty { null } ?: v?.thumbHigh.orEmpty()
        val key = listOf(title, by, art, song != null)
        if (key == told) return
        told = key
        call(u, 16)                                                   // ClearAll
        if (song != null) {
            call(u, 7, TYPE_MUSIC)                                    // put_Type
            call(u, 12, out = true)?.let { m -> withString(title) { call(m, 7, it) }; withString(by) { call(m, 11, it) } }   // Title, Artist
        } else {
            call(u, 7, TYPE_VIDEO)
            call(u, 13, out = true)?.let { m -> withString(title) { call(m, 7, it) }; withString(by) { call(m, 9, it) } }    // Title, Subtitle
        }
        if (art.startsWith("http")) thumbnail(art)?.let { call(u, 11, it) }   // put_Thumbnail
        call(u, 17)                                                   // Update
    }

    /** the picture, by its address: RandomAccessStreamReference.CreateFromUri(new Uri(url)) */
    private fun thumbnail(url: String): Pointer? {
        val uris = factory("Windows.Foundation.Uri", "44a9796f-723e-4fdf-a218-033e75b0c084") ?: return null
        val uri = withString(url) { call(uris, 6, it, out = true) } ?: return null
        val refs = factory("Windows.Storage.Streams.RandomAccessStreamReference", "857309dc-3fbf-4e7d-986f-ef3b1a07a964") ?: return null
        return call(refs, 7, uri, out = true)
    }

    private fun pressed(button: Int) {
        val p = app.player
        app.scope.launch {
            when (button) {
                BUTTON_PLAY -> p.play()
                BUTTON_PAUSE, BUTTON_STOP -> p.pause()
                BUTTON_NEXT -> app.playback.skipNext()
                BUTTON_PREVIOUS -> app.playback.previous()
            }
        }
    }

    /** a WinRT class's activation factory, as the interface [iid] */
    private fun factory(name: String, iid: String): Pointer? = withString(name) { h ->
        val out = PointerByReference()
        val hr = combase!!.RoGetActivationFactory(h, guid(iid), out)
        if (hr != S_OK) { System.err.println("media session: no factory for $name (${hr.toUInt().toString(16)})"); null } else out.value
    }

    private fun <T> withString(s: String, use: (Pointer) -> T): T {
        val out = PointerByReference()
        combase!!.WindowsCreateString(WString(s), s.length, out)
        try { return use(out.value) } finally { combase!!.WindowsDeleteString(out.value) }
    }

    private fun fn(obj: Pointer, index: Int): Function = Function.getFunction(obj.getPointer(0).getPointer(index.toLong() * Native.POINTER_SIZE))

    /** calls method [index] of [obj] with [args]; with [out], one more argument receives a pointer, which is returned */
    private fun call(obj: Pointer, index: Int, vararg args: Any, out: Boolean = false): Pointer? {
        if (!out) { fn(obj, index).invokeInt(arrayOf(obj, *args)); return null }
        val r = PointerByReference()
        val hr = fn(obj, index).invokeInt(arrayOf(obj, *args, r))
        return if (hr == S_OK) r.value else null
    }

    /** a GUID as Windows lays it out in memory (the first three parts little-endian) */
    private fun guid(s: String): Memory {
        val u = UUID.fromString(s)
        val hi = u.mostSignificantBits
        val m = Memory(16)
        m.setInt(0, (hi ushr 32).toInt())
        m.setShort(4, (hi ushr 16).toShort())
        m.setShort(6, hi.toShort())
        val lo = u.leastSignificantBits
        for (i in 0 until 8) m.setByte(8L + i, (lo ushr (56 - 8 * i)).toByte())
        return m
    }

    private companion object {
        const val S_OK = 0
        const val E_NOINTERFACE = 0x80004002.toInt()
        const val RO_INIT_MULTITHREADED = 1
        // MediaPlaybackStatus, MediaPlaybackType, SystemMediaTransportControlsButton
        const val STATUS_CLOSED = 0
        const val STATUS_STOPPED = 2
        const val STATUS_PLAYING = 3
        const val STATUS_PAUSED = 4
        const val TYPE_MUSIC = 1
        const val TYPE_VIDEO = 2
        const val BUTTON_PLAY = 0
        const val BUTTON_PAUSE = 1
        const val BUTTON_STOP = 2
        const val BUTTON_NEXT = 6
        const val BUTTON_PREVIOUS = 7
    }
}
