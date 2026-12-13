package app.tubehaus.ios

import app.tubehaus.ui.VERSION
import kotlinx.cinterop.staticCFunction
import okio.FileSystem
import okio.Path
import platform.Foundation.NSDate
import platform.Foundation.NSException
import platform.Foundation.NSSetUncaughtExceptionHandler
import platform.Foundation.timeIntervalSince1970
import platform.UIKit.UIDevice
import kotlin.experimental.ExperimentalNativeApi

/**
 * What ended the app, for the "Copy report" dialog on the next start (AppState reads crash.txt), as Android has it.
 *
 * Three ways an iPhone or iPad app ends on its own:
 *  - a Kotlin error nothing caught: its stack, from Kotlin's own hook;
 *  - an Objective-C exception (UIKit, AVFoundation): its name, reason and stack;
 *  - everything else (a crash in native code, iOS ending it for using too much memory, the watchdog): nothing runs
 *    then, so session.txt says what was on screen while the app is in front; still there on the next start
 *    (it is deleted when the app ends normally) and written "front", the app ended in front of the person.
 *    The version is part of it: installing an update over the open app (AltStore, Sideloadly) ends it too, and isn't one.
 * An app iOS ends in the background (as it does all the time) says nothing.
 */
object CrashLog {
    private var dir: Path? = null
    private var front = true
    private var where = ""
    private var memWarnings = 0
    private var startedAt = 0L

    private val session get() = dir!! / "session.txt"
    private val crash get() = dir!! / "crash.txt"

    /** before AppState, which reads crash.txt */
    @OptIn(ExperimentalNativeApi::class)
    fun start(dataDir: Path) {
        dir = dataDir
        runCatching { FileSystem.SYSTEM.createDirectories(dataDir) }
        val last = runCatching { FileSystem.SYSTEM.read(session) { readUtf8() } }.getOrNull()
        if (last != null && last.lineSequence().firstOrNull() == "front $VERSION" && !FileSystem.SYSTEM.exists(crash)) {
            write(crash, header() + "\nThe app closed by itself last time while it was open (no error was caught: " +
                "most often iOS ending it for using too much memory).\n" + last.lineSequence().drop(1).joinToString("\n"))
        }
        startedAt = nowSec()
        save()
        setUnhandledExceptionHook { t ->
            write(crash, header() + "\n" + state() + "\n" + t.stackTraceToString())
            runCatching { FileSystem.SYSTEM.delete(session) }
            terminateWithUnhandledException(t)
        }
        NSSetUncaughtExceptionHandler(staticCFunction { e: NSException? ->
            CrashLog.objc(e)
        })
    }

    internal fun objc(e: NSException?) {
        val stack = e?.callStackSymbols?.joinToString("\n") { it.toString() } ?: ""
        write(crash, header() + "\n" + state() + "\n" + (e?.name ?: "NSException") + ": " + (e?.reason ?: "") + "\n" + stack)
        runCatching { FileSystem.SYSTEM.delete(session) }
    }

    /** the app came to the front or went to the background */
    fun front(on: Boolean) { front = on; save() }

    /** what is on screen now (a page, a video id), for a report */
    fun at(text: String) { if (text != where) { where = text; save() } }

    fun memoryWarning() { memWarnings++; save() }

    /** the app ends as it should (iOS asks it to, while it is still running) */
    fun ended() { runCatching { FileSystem.SYSTEM.delete(session) } }

    private fun state() = "On screen: $where\nMemory warnings: $memWarnings\nOpen for: ${nowSec() - startedAt} s"

    private fun save() {
        if (dir == null) return
        write(session, (if (front) "front " else "back ") + VERSION + "\n" + state())
    }

    private fun header(): String {
        val d = UIDevice.currentDevice
        return "TubeHaus $VERSION, ${d.systemName} ${d.systemVersion}, ${d.model}, engine ${runCatching { app.tubehaus.engine.Engine.inUse() }.getOrDefault(0)}"
    }

    private fun write(p: Path, text: String) { runCatching { FileSystem.SYSTEM.write(p) { writeUtf8(text) } } }

    private fun nowSec() = NSDate().timeIntervalSince1970.toLong()
}
