package app.tubehaus.desktop

import com.sun.jna.Callback
import com.sun.jna.CallbackReference
import com.sun.jna.Function
import com.sun.jna.JNIEnv
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import org.jetbrains.skia.BackendRenderTarget
import org.jetbrains.skia.ColorSpace
import org.jetbrains.skia.DirectContext
import org.jetbrains.skia.Image
import org.jetbrains.skia.Surface
import org.jetbrains.skia.SurfaceColorFormat
import org.jetbrains.skia.SurfaceOrigin
import org.jetbrains.skiko.GraphicsApi
import org.jetbrains.skiko.SkiaLayer
import java.awt.Component
import java.awt.Container
import java.awt.Window
import java.util.concurrent.ArrayBlockingQueue
import javax.swing.SwingUtilities

private const val TEXTURE = 0x0DE1 // GL_TEXTURE_2D
private const val RGBA8 = 0x8058
private const val FRAMEBUFFER = 0x8D40
private const val COLOR_ATTACHMENT = 0x8CE0
private const val COMPLETE = 0x8CD5
private const val FB_CONFIG_ID = 0x8013

internal fun hardwareGl(version: String, renderer: String): Boolean {
    val parts = version.substringBefore(' ').split('.')
    val major = parts.firstOrNull()?.toIntOrNull() ?: return false
    val minor = parts.getOrNull(1)?.toIntOrNull() ?: return false
    // Sharing a texture safely requires GL sync objects.
    return (major > 3 || (major == 3 && minor >= 2)) && renderer.isNotBlank() &&
        listOf("llvmpipe", "softpipe", "swrast", "software rasterizer").none { renderer.contains(it, true) }
}

/** GLX XIDs and size_t are 64 bits here. This interface is only loaded on Linux with a 64-bit JVM. */
private interface GL : Library {
    fun glXGetCurrentDisplay(): Pointer?
    fun glXGetCurrentContext(): Pointer?
    fun glXGetCurrentDrawable(): Long
    fun glXIsDirect(display: Pointer, ctx: Pointer): Int
    fun glXQueryContext(display: Pointer, ctx: Pointer, attribute: Int, result: IntArray): Int
    fun glXChooseFBConfig(display: Pointer, screen: Int, attributes: IntArray, count: IntArray): Pointer?
    fun glXGetFBConfigAttrib(display: Pointer, config: Pointer, attr: Int, result: IntArray): Int
    fun glXCreateNewContext(display: Pointer, config: Pointer, type: Int, share: Pointer, direct: Int): Pointer?
    fun glXCreatePbuffer(display: Pointer, config: Pointer, attrs: IntArray): Long
    fun glXMakeCurrent(display: Pointer, drawable: Long, ctx: Pointer?): Int
    fun glXDestroyPbuffer(display: Pointer, drawable: Long)
    fun glXDestroyContext(display: Pointer, ctx: Pointer)
    fun glXGetProcAddress(name: String): Pointer?
    fun glGetString(name: Int): String?
    fun glGenTextures(count: Int, name: IntArray)
    fun glDeleteTextures(count: Int, name: IntArray)
    fun glBindTexture(target: Int, id: Int)
    fun glTexParameteri(target: Int, key: Int, value: Int)
    fun glTexImage2D(target: Int, level: Int, internal: Int, w: Int, h: Int, border: Int, format: Int, type: Int, data: Pointer?)
    fun glGenFramebuffers(count: Int, name: IntArray)
    fun glDeleteFramebuffers(count: Int, name: IntArray)
    fun glBindFramebuffer(target: Int, id: Int)
    fun glFramebufferTexture2D(target: Int, attachment: Int, type: Int, id: Int, level: Int)
    fun glCheckFramebufferStatus(target: Int): Int
    fun glGetIntegerv(key: Int, value: IntArray)
    fun glFenceSync(condition: Int, flags: Int): Pointer?
    fun glWaitSync(sync: Pointer, flags: Int, timeout: Long)
    fun glDeleteSync(sync: Pointer)
    fun glFlush()
}

private interface X11 : Library {
    fun XFree(p: Pointer)
}

private val gl by lazy { Native.load("GL", GL::class.java) }
private val x11 by lazy { Native.load("X11", X11::class.java) }

// libmpv 1 also reads extra_exts after get_proc_address and its context. libmpv 2
// uses just the first two fields. Keep both optional pointers null.
internal fun glInitParams(lookup: Pointer) = Memory(3L * Native.POINTER_SIZE).apply {
    clear()
    setPointer(0, lookup)
}

// AWT owns the X Display. JAWT's public Lock/Unlock serialize our GLX requests with
// its event thread, including on Xlib versions without automatic thread support.
// Never hold this lock while calling mpv, painting, or waiting for the render thread.
private object AwtDisplay {
    private val options = mapOf(Library.OPTION_ALLOW_OBJECTS to true) // JNA converts JNIEnv.CURRENT on each calling thread
    private val jawt = NativeLibrary.getInstance(System.getProperty("java.home") + "/lib/libjawt.so")
    private val lock: Function
    private val unlock: Function

    init {
        // Linux LP64 jawt.h: version (padded), Get/FreeDrawingSurface, Lock, Unlock,
        // GetComponent and the three embedded frame functions (JDK 9+).
        val word = Native.POINTER_SIZE.toLong()
        Memory(9 * word).use { table ->
            table.clear()
            table.setInt(0, 0x00010004) // JAWT_VERSION_1_4 introduced Lock and Unlock
            val ok = jawt.getFunction("JAWT_GetAWT").invoke(Byte::class.javaPrimitiveType, arrayOf(JNIEnv.CURRENT, table), options)
            check(ok == 1.toByte()) { "JAWT lock unavailable" }
            lock = Function.getFunction(checkNotNull(table.getPointer(3 * word)))
            unlock = Function.getFunction(checkNotNull(table.getPointer(4 * word)))
        }
    }

    inline fun <T> locked(action: () -> T): T {
        val env = arrayOf(JNIEnv.CURRENT)
        lock.invoke(Void.TYPE, env, options)
        return try { action() } finally { unlock.invoke(Void.TYPE, env, options) }
    }
}

private fun framebuffer(texture: Int): Int {
    val name = IntArray(1)
    gl.glGenFramebuffers(1, name)
    check(name[0] != 0)
    gl.glBindFramebuffer(FRAMEBUFFER, name[0])
    gl.glFramebufferTexture2D(FRAMEBUFFER, COLOR_ATTACHMENT, TEXTURE, texture, 0)
    if (gl.glCheckFramebufferStatus(FRAMEBUFFER) != COMPLETE) {
        gl.glDeleteFramebuffers(1, name)
        error("Incomplete OpenGL framebuffer")
    }
    return name[0]
}

/** Keep all Skiko-specific access in one place. A window owns its own GL share group. */
internal class GpuWindow private constructor(
    private val layer: SkiaLayer, private val dc: DirectContext,
    val display: Pointer, private val drawable: Long, private val parent: Pointer,
) {
    companion object {
        val supported get() = System.getProperty("os.name") == "Linux" && Native.POINTER_SIZE == 8

        private fun layer(c: Component): SkiaLayer? = when (c) {
            is SkiaLayer -> c
            is Container -> c.components.firstNotNullOfOrNull { layer(it) }
            else -> null
        }

        // Skiko 0.9.4.2 records a Picture before it binds the GL context for replay. Only its
        // existing DirectContext can make a GPU snapshot that the window can actually draw.
        fun capture(window: Window): GpuWindow? {
            if (!supported || !SwingUtilities.isEventDispatchThread()) return null
            val l = layer(window) ?: return null
            if (!l.isShowing || l.renderApi != GraphicsApi.OPENGL) return null
            val redrawer = l.javaClass.getMethod("getRedrawer\$skiko").invoke(l) ?: return null
            if (redrawer.javaClass.name != "org.jetbrains.skiko.redrawer.LinuxOpenGLRedrawer") return null
            // Another window may have painted last. Let Skiko bind this window's context
            // itself. Sharing with the wrong window would produce invalid texture names.
            if (gl.glXGetCurrentDrawable() != l.contentHandle) {
                redrawer.javaClass.getMethod("redrawImmediately").invoke(redrawer)
            }
            val current = gl.glXGetCurrentContext() ?: return null
            val display = gl.glXGetCurrentDisplay() ?: return null
            val drawable = gl.glXGetCurrentDrawable()
            if (drawable == 0L || l.contentHandle != drawable || AwtDisplay.locked { gl.glXIsDirect(display, current) } == 0) return null
            val handler = redrawer.javaClass.getDeclaredField("contextHandler").apply { isAccessible = true }.get(redrawer)
            val context = Class.forName("org.jetbrains.skiko.context.ContextHandler")
                .getDeclaredField("context").apply { isAccessible = true }.get(handler) as? DirectContext ?: return null
            if (context.isClosed) return null
            if (!hardwareGl(gl.glGetString(0x1F02).orEmpty(), gl.glGetString(0x1F01).orEmpty())) return null
            return GpuWindow(l, context, display, drawable, current)
        }
    }

    fun open(): GpuVideo = AwtDisplay.locked {
        check(SwingUtilities.isEventDispatchThread())
        check(!dc.isClosed)
        val attr = IntArray(1)
        check(gl.glXQueryContext(display, parent, FB_CONFIG_ID, attr) == 0)
        val id = attr[0]
        check(gl.glXQueryContext(display, parent, 0x800C, attr) == 0) // GLX_SCREEN
        val list = checkNotNull(gl.glXChooseFBConfig(display, attr[0], intArrayOf(FB_CONFIG_ID, id, 0), IntArray(1)))
        val config = try { checkNotNull(list.getPointer(0)) } finally { x11.XFree(list) }
        check(gl.glXGetFBConfigAttrib(display, config, 0x8010, attr) == 0 && (attr[0] and 4) != 0) {
            "GLX configuration does not support a pbuffer"
        }
        val ctx = checkNotNull(gl.glXCreateNewContext(display, config, 0x8014, parent, 1)) // GLX_RGBA_TYPE
        var pbuffer = 0L
        try {
            pbuffer = gl.glXCreatePbuffer(display, config, intArrayOf(0x8041, 1, 0x8040, 1, 0))
            check(pbuffer != 0L)
            GpuVideo(this, ctx, pbuffer)
        } catch (e: Throwable) {
            if (pbuffer != 0L) gl.glXDestroyPbuffer(display, pbuffer)
            gl.glXDestroyContext(display, ctx)
            throw e
        }
    }

    /** Runs between Skiko frames on the AWT thread. FBOs are context-local, only the texture is shared. */
    fun withCurrent(block: () -> Unit) {
        check(SwingUtilities.isEventDispatchThread() && !dc.isClosed && layer.isDisplayable &&
            layer.renderApi == GraphicsApi.OPENGL && layer.contentHandle == drawable) {
            "The original OpenGL window is no longer available"
        }
        // Like Skiko's redrawer, bind our window for each draw. Do not restore
        // another window's handle: it can be pending destruction, and switching
        // away would then destroy it. Skiko binds its own context before drawing.
        if (gl.glXGetCurrentContext() != parent || gl.glXGetCurrentDrawable() != drawable) {
            AwtDisplay.locked { check(gl.glXMakeCurrent(display, drawable, parent) != 0) { "Cannot bind video window" } }
        }
        block()
    }

    // A different window may be current by the time the EDT releases the previous
    // image. Bind the owning context for texture deletion while it is still live.
    fun release(image: Image) {
        try {
            withCurrent { image.close() }
        } catch (_: IllegalStateException) {
            if (!image.isClosed) image.close() // the original surface has already gone
        }
    }

    // Skiko wraps a framebuffer as a render target. Its snapshot is an immutable GPU
    // image, so Compose can keep it for later redraws while mpv reuses the texture.
    fun snapshot(texture: Int, width: Int, height: Int): Image {
        val old = IntArray(1)
        gl.glGetIntegerv(0x8CA6, old) // GL_DRAW_FRAMEBUFFER_BINDING
        val read = IntArray(1)
        gl.glGetIntegerv(0x8CAA, read) // GL_READ_FRAMEBUFFER_BINDING
        var fbo = 0
        try {
            fbo = framebuffer(texture)
            dc.resetGLAll()
            return BackendRenderTarget.makeGL(width, height, 0, 0, fbo, RGBA8).use { target ->
                checkNotNull(Surface.makeFromBackendRenderTarget(dc, target, SurfaceOrigin.BOTTOM_LEFT,
                    SurfaceColorFormat.RGBA_8888, ColorSpace.sRGB)).use { surface ->
                    val img = surface.makeImageSnapshot()
                    dc.flush()
                    dc.submit(false)
                    img
                }
            }
        } finally {
            if (fbo != 0) gl.glDeleteFramebuffers(1, intArrayOf(fbo))
            gl.glBindFramebuffer(0x8CA9, old[0]) // GL_DRAW_FRAMEBUFFER
            gl.glBindFramebuffer(0x8CA8, read[0]) // GL_READ_FRAMEBUFFER
            dc.resetGLAll()
        }
    }
}

/** mpv owns an independent GL context on the render thread. A frame never travels via a CPU bitmap. */
internal class GpuVideo(val window: GpuWindow, private val ctx: Pointer, private val pbuffer: Long) : AutoCloseable {
    private fun interface Proc : Callback { fun lookup(data: Pointer?, name: String): Pointer? }
    // The JNA callback must stay reachable for the whole lifetime of the mpv context.
    private val lookup = Proc { _, name -> gl.glXGetProcAddress(name) }
    private val api = LibMpv.cString("opengl")
    private val init = glInitParams(CallbackReference.getFunctionPointer(lookup))
    private val yes = Memory(4).apply { setInt(0, 1) }
    private val fbo = Memory(16)
    private val args = LibMpv.params(LibMpv.RENDER_PARAM_OPENGL_FBO to fbo, LibMpv.RENDER_PARAM_FLIP_Y to yes)
    private val skip = LibMpv.params(LibMpv.RENDER_PARAM_SKIP_RENDERING to yes)
    private val slots = List(3) { Slot() }
    private val free = ArrayBlockingQueue(slots.size, false, slots)
    private var closed = false
    private val retry = java.util.concurrent.atomic.AtomicBoolean()

    fun create(lib: LibMpv, handle: Pointer): Pointer {
        AwtDisplay.locked { check(gl.glXMakeCurrent(window.display, pbuffer, ctx) != 0) }
        val result = PointerByReference()
        val params = LibMpv.params(LibMpv.RENDER_PARAM_API_TYPE to api, LibMpv.RENDER_PARAM_OPENGL_INIT_PARAMS to init)
        check(lib.mpv_render_context_create(result, handle, params) >= 0) { "libmpv rejected the OpenGL context" }
        return checkNotNull(result.value)
    }

    private class Slot {
        var width = 0
        var height = 0
        var texture = 0
        var buffer = 0
        // Publish commands in one context, then wait on the GPU in the other one.
        // Neither the window thread nor the mpv thread has to wait for GPU completion.
        private var fence: Pointer? = null
        fun publish() {
            fence = checkNotNull(gl.glFenceSync(0x9117, 0)) // GL_SYNC_GPU_COMMANDS_COMPLETE
            gl.glFlush()
        }
        fun acquire() {
            val f = fence ?: return
            gl.glWaitSync(f, 0, -1L) // GL_TIMEOUT_IGNORED
            gl.glDeleteSync(f)
            fence = null
        }
        fun allocate(w: Int, h: Int) {
            acquire()
            if (w == width && h == height) return
            release()
            val name = IntArray(1)
            gl.glGenTextures(1, name)
            texture = name[0]
            check(texture != 0)
            gl.glBindTexture(TEXTURE, texture)
            gl.glTexParameteri(TEXTURE, 0x2801, 0x2601)
            gl.glTexImage2D(TEXTURE, 0, RGBA8, w, h, 0, 0x1908, 0x1401, null)
            gl.glBindTexture(TEXTURE, 0)
            buffer = framebuffer(texture)
            gl.glBindFramebuffer(FRAMEBUFFER, 0)
            width = w
            height = h
        }
        fun release() {
            fence?.let { gl.glDeleteSync(it) }
            fence = null
            if (buffer != 0) gl.glDeleteFramebuffers(1, intArrayOf(buffer))
            if (texture != 0) gl.glDeleteTextures(1, intArrayOf(texture))
            texture = 0
            buffer = 0
        }
    }

    /** Acknowledge a hidden or late frame without allocating or painting it. Otherwise
     * mpv can wait for the UI while the window is minimized or busy. */
    fun skip(lib: LibMpv, render: Pointer) {
        check(lib.mpv_render_context_render(render, skip) >= 0) { "mpv rejected skipped frame" }
    }

    fun draw(lib: LibMpv, render: Pointer, w: Int, h: Int, hold: Boolean,
             show: (Image) -> Unit, failure: (Throwable) -> Unit, redraw: () -> Unit) {
        val slot = free.poll()
        if (slot == null) {
            skip(lib, render)
            // This may be the last frame of a paused seek. One request behind
            // the queued snapshots is enough, however long the EDT stays busy.
            if (retry.compareAndSet(false, true)) SwingUtilities.invokeLater {
                retry.set(false)
                redraw()
            }
            return
        }
        var queued = false
        try {
            slot.allocate(w, h)
            fbo.setInt(0, slot.buffer)
            fbo.setInt(4, w)
            fbo.setInt(8, h)
            fbo.setInt(12, RGBA8)
            check(lib.mpv_render_context_render(render, args) >= 0) { "mpv rejected GPU frame" }
            if (hold) return
            slot.publish()
            SwingUtilities.invokeLater {
                synchronized(this) {
                    if (closed) return@synchronized
                    try {
                        window.withCurrent {
                            slot.acquire()
                            val image = window.snapshot(slot.texture, w, h)
                            try {
                                slot.publish()
                                show(image)
                            } catch (e: Throwable) {
                                image.close()
                                throw e
                            }
                        }
                    } catch (e: Throwable) {
                        failure(e)
                    } finally {
                        free.offer(slot)
                    }
                }
            }
            queued = true
        } finally { if (!queued) free.offer(slot) }
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        slots.forEach { it.release() }
        AwtDisplay.locked {
            gl.glXMakeCurrent(window.display, 0, null)
            gl.glXDestroyPbuffer(window.display, pbuffer)
            gl.glXDestroyContext(window.display, ctx)
        }
    }
}
