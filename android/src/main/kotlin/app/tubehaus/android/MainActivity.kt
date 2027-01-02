package app.tubehaus.android

import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import android.Manifest
import android.app.PictureInPictureParams
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.OrientationEventListener
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.ui.Modifier
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import app.tubehaus.engine.Video
import app.tubehaus.engine.YouTube
import app.tubehaus.ui.App
import app.tubehaus.ui.Screen
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val state get() = tube.state
    private var controller: ListenableFuture<MediaController>? = null

    private var pendingSave: Pair<ByteArray, (Boolean) -> Unit>? = null
    private var pendingOpen: ((String?) -> Unit)? = null
    private var pendingOpenMany: ((List<Pair<String, String>>) -> Unit)? = null
    /** the download folder: what to tell once it is picked (and, if needed, all files access is given) */
    private var pendingFolder: ((String?) -> Unit)? = null
    /** a folder picked that needs all files access: answered when the user comes back from that setting */
    private var pendingAccess: Pair<String, (String?) -> Unit>? = null
    private var accessLeft = false
    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val done = pendingFolder ?: return@registerForActivityResult
        pendingFolder = null
        if (uri == null) return@registerForActivityResult done(null)
        // a folder whose path can't be told: said, rather than nothing happening
        val path = treePath(uri) ?: run {
            state.toast(app.tubehaus.ui.tr("TubeHaus can't write to that folder."))
            return@registerForActivityResult done(null)
        }
        if (writable(path)) return@registerForActivityResult done(path)
        if (Build.VERSION.SDK_INT >= 30 && !android.os.Environment.isExternalStorageManager()) {
            // the downloads are written as plain files (and indexed in place, MuxIndex), which a folder outside
            // TubeHaus's own needs all files access for; Android asks for it on its settings page
            pendingAccess = path to done
            val pkg = android.net.Uri.parse("package:$packageName")
            runCatching { startActivity(Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, pkg)) }
                .recoverCatching { startActivity(Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
                .onFailure { pendingAccess = null; done(path) }
        } else if (Build.VERSION.SDK_INT < 30 && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            pendingAccess = path to done
            askWrite.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else done(path)
    }
    private val askWrite = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        val (path, done) = pendingAccess ?: return@registerForActivityResult
        pendingAccess = null
        done(path)
    }

    /** a folder picked in the system's picker as a file path (TreePath: the phone's, a card's, or picked through Downloads) */
    private fun treePath(uri: android.net.Uri): String? = runCatching {
        val id = android.provider.DocumentsContract.getTreeDocumentId(uri)
        TreePath.of(uri.authority, id, android.os.Environment.getExternalStorageDirectory(),
            android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)) {
            runCatching {
                val doc = android.provider.DocumentsContract.buildDocumentUriUsingTree(uri, id)
                contentResolver.query(doc, arrayOf(android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
                    ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            }.getOrNull()
        }
    }.getOrNull()

    private fun writable(path: String): Boolean = runCatching {
        val d = java.io.File(path)
        if (!d.isDirectory) return@runCatching false
        val t = java.io.File(d, ".tubehaus-write-test")
        t.writeText("") ; t.delete()
    }.getOrDefault(false)

    fun pickFolder(done: (String?) -> Unit) {
        pendingFolder = done
        // without a picker (#509) the Change button did nothing at all: say why
        runCatching { folderPicker.launch(null) }.onFailure {
            pendingFolder = null
            state.toast(app.tubehaus.ui.tr("This device has no folder picker, so the download folder can't be changed."))
            done(null)
        }
    }

    private val saver = registerForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val (bytes, done) = pendingSave ?: return@registerForActivityResult
        pendingSave = null
        if (uri == null) return@registerForActivityResult done(false)
        done(runCatching { contentResolver.openOutputStream(uri)!!.use { it.write(bytes) } }.isSuccess)
    }
    private val opener = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val done = pendingOpen ?: return@registerForActivityResult
        pendingOpen = null
        if (uri == null) return@registerForActivityResult done(null)
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val text = runCatching { readText(uri) }.getOrNull()
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { done(text) }
        }
    }
    private val openerMany = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val done = pendingOpenMany ?: return@registerForActivityResult
        pendingOpenMany = null
        if (uris.isEmpty()) return@registerForActivityResult done(emptyList())
        // read away from the screen's thread: a big file froze the app (#110)
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val files = uris.map { uri ->
                val name = runCatching {
                    contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                }.getOrNull() ?: ""
                // a file that can't be read still comes back (empty), so the import says it found nothing instead of nothing at all (#110)
                name to (runCatching { readText(uri) }.onFailure { android.util.Log.w("TubeHaus", "import: $name", it) }.getOrNull() ?: "")
            }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { done(files) }
        }
    }

    /** a whole Takeout folder: what to tell with its files once it is picked */
    private var pendingTree: ((List<Pair<String, String>>) -> Unit)? = null
    private val treeOpener = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val done = pendingTree ?: return@registerForActivityResult
        pendingTree = null
        if (uri == null) return@registerForActivityResult done(emptyList())
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val files = runCatching { treeFiles(uri) }.onFailure { android.util.Log.w("TubeHaus", "takeout folder", it) }.getOrDefault(emptyList())
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { done(files) }
        }
    }

    /** the .csv, .json and .html files under a picked folder (its folders too), as (path under it, text); through the picker's own access, no storage permission */
    private fun treeFiles(tree: android.net.Uri): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        fun walk(docId: String, path: String, depth: Int) {
            if (depth > 8 || out.size > 2000) return
            val kids = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            val cols = arrayOf(android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID, android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME, android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE)
            val rows = ArrayList<Triple<String, String, String>>()
            contentResolver.query(kids, cols, null, null, null)?.use { c ->
                while (c.moveToNext()) rows += Triple(c.getString(0), c.getString(1) ?: "", c.getString(2) ?: "")
            }
            for ((id, name, mime) in rows) {
                val p = if (path.isEmpty()) name else "$path/$name"
                if (mime == android.provider.DocumentsContract.Document.MIME_TYPE_DIR) walk(id, p, depth + 1)
                else if (name.substringAfterLast('.', "").lowercase() in setOf("csv", "json", "html"))
                    out += p to (runCatching { readText(android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, id)) }.getOrNull() ?: "")
            }
        }
        walk(android.provider.DocumentsContract.getTreeDocumentId(tree), "", 0)
        return out
    }

    fun openFolderFiles(done: (List<Pair<String, String>>) -> Unit) {
        pendingTree = done
        runCatching { treeOpener.launch(null) }.onFailure { pendingTree = null; noPicker(); done(emptyList()) }
    }

    /**
     * A picked file as text. Takeout's watch history (an HTML page that can be hundreds of MB) is read a
     * piece at a time with only its video entries kept, so it fits in a phone's memory (#110).
     */
    private fun readText(uri: android.net.Uri): String = contentResolver.openInputStream(uri)!!.use { ins ->
        val r = java.io.BufferedReader(java.io.InputStreamReader(ins, Charsets.UTF_8), 1 shl 16)
        val buf = CharArray(1 shl 20)
        fun piece(): String? { val got = r.read(buf); return if (got <= 0) null else String(buf, 0, got) }
        val first = piece() ?: return@use ""
        // any Takeout activity page or watch history CSV is read in pieces, never whole
        when {
            "content-cell" in first -> {
                var pending: String? = first
                app.tubehaus.data.Transfer.takeoutHtmlCells { pending?.also { pending = null } ?: piece() }
            }
            app.tubehaus.data.Transfer.looksLikeHistoryCsv(first) -> {
                var pending: String? = first
                app.tubehaus.data.Transfer.takeoutHistoryCsvCells { pending?.also { pending = null } ?: piece() }
            }
            else -> first + r.readText()
        }
    }
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        // the navigation bar clear, the app's own colour under it: no grey band behind the three buttons
        enableEdgeToEdge(navigationBarStyle = androidx.activity.SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT))
        if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
        super.onCreate(savedInstanceState)
        tube.platform.activity = this
        if (Build.VERSION.SDK_INT >= 31) lifecycleScope.launch {
            // the window's "go small on Home" follows what plays: a video yes, music (only sound) no
            kotlinx.coroutines.flow.combine(
                state.player.state.map { it.playing }.distinctUntilChanged(),
                androidx.compose.runtime.snapshotFlow { listOf(state.playback.video?.id, state.playback.music, state.playback.withVideo, state.casting.link != null) },
                // and the setting for it (#385)
                state.store.settings.state.map { it.pipOnLeave to it.backgroundPlay }.distinctUntilChanged(),
            ) { _, _, _ -> }.collect { if (Build.VERSION.SDK_INT >= 26) runCatching { setPictureInPictureParams(pipParams()) } }
        }
        setContent {
            // not the bottom: the pages run under the clear navigation bar and keep their own last rows above it
            Box(Modifier.fillMaxSize().let { if (state.fullscreen || state.pip) it else it.windowInsetsPadding(androidx.compose.foundation.layout.WindowInsets.safeDrawing.only(androidx.compose.foundation.layout.WindowInsetsSides.Top + androidx.compose.foundation.layout.WindowInsetsSides.Horizontal)) }) { App(state) }
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                state.backPeek = 0f
                if (!state.back()) moveTaskToBack(true)
            }
            // Android 14+: the page follows the back gesture before it is let go
            override fun handleOnBackStarted(e: androidx.activity.BackEventCompat) { state.backFromRight = e.swipeEdge == androidx.activity.BackEventCompat.EDGE_RIGHT }
            override fun handleOnBackProgressed(e: androidx.activity.BackEventCompat) { state.backPeek = e.progress }
            override fun handleOnBackCancelled() { state.backPeek = 0f }
        })
        // the media session service keeps playing in the background and shows the controls
        controller = MediaController.Builder(this, SessionToken(this, ComponentName(this, PlaybackService::class.java))).buildAsync()
        // the media notification; a TV has none worth asking for (and the question would take the remote's focus)
        if (Build.VERSION.SDK_INT >= 33 && !state.platform.tv) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    /** a shared or opened YouTube link */
    private fun handle(i: Intent?) {
        // developer builds: adb shell am start -n <app>/.MainActivity --es th_sabrcheck <video id> (results in logcat, tag THSABR)
        val check = i?.getStringExtra("th_sabrcheck")
        if (check != null && (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            state.scope.launch(kotlinx.coroutines.Dispatchers.IO) { app.tubehaus.engine.sabrCheck(check) { android.util.Log.i("THSABR", it) } }
            return
        }
        val text = when (i?.action) {
            Intent.ACTION_VIEW -> i.dataString
            Intent.ACTION_SEND -> i.getStringExtra(Intent.EXTRA_TEXT)
            else -> null
        } ?: return
        val url = Regex("https?://\\S+").find(text)?.value ?: return
        state.scope.launch {
            val r = runCatching { YouTube.resolve(url) }.getOrNull() ?: return@launch
            when (r.first) {
                "video" -> state.watch(Video(r.second, ""), startSec = app.tubehaus.ui.linkTime(url))
                "playlist" -> state.go(Screen.Playlist(r.second))
                "channel" -> state.go(Screen.Channel(r.second))
            }
        }
    }

    fun saveFile(name: String, @Suppress("UNUSED_PARAMETER") mime: String, bytes: ByteArray, done: (Boolean) -> Unit) {
        pendingSave = bytes to done
        runCatching { saver.launch(name) }.onFailure { pendingSave = null; noPicker(); done(false) }
    }

    fun openTextFile(done: (String?) -> Unit) {
        pendingOpen = done
        runCatching { opener.launch(arrayOf("*/*")) }.onFailure { pendingOpen = null; noPicker(); done(null) }
    }

    fun openTextFiles(done: (List<Pair<String, String>>) -> Unit) {
        pendingOpenMany = done
        runCatching { openerMany.launch(arrayOf("*/*")) }.onFailure { pendingOpenMany = null; noPicker(); done(emptyList()) }
    }

    /** a person's picture (#655): its size, and what to tell once it is picked and made small */
    private var pendingPicture: Pair<Int, (Result<ByteArray>?) -> Unit>? = null
    private val pictureOpener = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val (size, done) = pendingPicture ?: return@registerForActivityResult
        pendingPicture = null
        if (uri == null) return@registerForActivityResult done(null)
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val r = runCatching { squareJpeg(uri, size) }.onFailure { android.util.Log.w("TubeHaus", "picture", it) }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { done(r) }
        }
    }

    fun pickPicture(size: Int, done: (Result<ByteArray>?) -> Unit) {
        pendingPicture = size to done
        // no picker after all (#509): a failure, which the dialog says, instead of a crash
        runCatching { pictureOpener.launch(arrayOf("image/*")) }.onFailure { pendingPicture = null; done(Result.failure(it)) }
    }

    /** the picture at [uri] as its middle square, at most [size] pixels a side, as a JPEG */
    private fun squareJpeg(uri: android.net.Uri, size: Int): ByteArray {
        val bmp = if (Build.VERSION.SDK_INT >= 28) {
            // (ImageDecoder turns a phone photo the way its camera was held; BitmapFactory leaves it on its side)
            android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(contentResolver, uri)) { d, info, _ ->
                d.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                d.setTargetSampleSize(app.tubehaus.ui.pictureSample(info.size.width, info.size.height, size))
            }
        } else {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)!!.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) }
            val o = android.graphics.BitmapFactory.Options().apply { inSampleSize = app.tubehaus.ui.pictureSample(bounds.outWidth, bounds.outHeight, size) }
            contentResolver.openInputStream(uri)!!.use { android.graphics.BitmapFactory.decodeStream(it, null, o) } ?: error("not a picture")
        }
        val (x, y, side) = app.tubehaus.ui.squareCrop(bmp.width, bmp.height)
        val n = minOf(size, side)
        val square = android.graphics.Bitmap.createScaledBitmap(android.graphics.Bitmap.createBitmap(bmp, x, y, side, side), n, n, true)
        // JPEG has no transparency: a PNG's see-through parts become white, not black
        val out = android.graphics.Bitmap.createBitmap(n, n, android.graphics.Bitmap.Config.ARGB_8888)
        android.graphics.Canvas(out).apply { drawColor(android.graphics.Color.WHITE); drawBitmap(square, 0f, 0f, null) }
        return java.io.ByteArrayOutputStream().also { out.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
    }

    /** a Fire TV and some other TVs have no file picker: opening one crashed the app (#509) */
    private fun noPicker() = state.toast(app.tubehaus.ui.tr("This device has no file picker. Import on a phone or computer connected to the same TubeHaus server, or install a file manager."))

    // Full screen the YouTube way: the button turns the screen and holds it there until the phone
    // is physically turned the same way; from then on turning the phone enters and leaves full
    // screen by itself (as long as the system's auto-rotate allows it).
    /** the status and navigation bars stay hidden outside full screen too (Settings) */
    private var immersive = false
    private var full = false
    /** the video going full screen is a tall one (a Short or a phone recording): it fills the screen upright */
    var fullPortrait = false

    fun setHideBars(on: Boolean) {
        immersive = on
        bars(!on && !full)
    }

    fun setFullscreen(on: Boolean) {
        full = on
        bars(!on && !immersive)
        // a TV never turns
        if (state.platform.tv) return
        // tablets keep whichever way they're held when leaving full screen; phones go back upright
        val tablet = resources.configuration.smallestScreenWidthDp >= 600
        requestedOrientation = when {
            on && fullPortrait -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            on -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            tablet -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            else -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        }
    }

    private fun bars(show: Boolean) {
        val c = WindowCompat.getInsetsController(window, window.decorView)
        if (show) c.show(WindowInsetsCompat.Type.systemBars())
        else {
            c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            c.hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    private val tilt by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(angle: Int) {
                if (angle == ORIENTATION_UNKNOWN) return
                val sideways = angle in 60..120 || angle in 240..300
                val upright = angle <= 30 || angle >= 330
                // with the system's auto-rotate off, letting go would snap back to the locked
                // (portrait) way and leave full screen: then the button's direction stays
                if (!autoRotate()) return
                when (requestedOrientation) {
                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE -> if (sideways) requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT -> if (upright) requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                }
            }
        }
    }

    private fun autoRotate() =
        android.provider.Settings.System.getInt(contentResolver, android.provider.Settings.System.ACCELEROMETER_ROTATION, 0) == 1

    override fun onStart() {
        super.onStart()
        // with Android Auto connected the picture plays again while the app is on screen (#129)
        tube.platform.appOnScreen = true
        // opening the app again (it often stays alive in the background): look for a new version
        state.checkForUpdates()
        // and what the other devices changed, when a server is connected
        state.sync.refreshSoon()
    }

    override fun onResume() {
        super.onResume()
        if (!state.platform.tv && tilt.canDetectOrientation()) tilt.enable()
        // back from the all files access setting: moving there is tried either way, and says if it can't write
        // (the activity also resumes once before the setting covers it: only after it was left)
        if (Build.VERSION.SDK_INT >= 30 && accessLeft) pendingAccess?.let { (path, done) -> pendingAccess = null; accessLeft = false; done(path) }
    }

    override fun onPause() {
        if (pendingAccess != null) accessLeft = true
        tilt.disable()
        super.onPause()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (state.pip || state.platform.tv) return
        val landscape = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (newConfig.smallestScreenWidthDp >= 600) return
        // Settings → Full screen when turned sideways (#58)
        if (landscape && state.store.settings.value.rotateFull && !state.fullscreen && state.current is Screen.Watch && state.playback.video != null) {
            state.fullscreen = true; bars(false)
        } else if (!landscape && state.fullscreen && !(full && fullPortrait)) {
            state.fullscreen = false; bars(true)
        }
    }

    /** while casting, the volume keys turn the TV up and down */
    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent?): Boolean {
        val l = state.casting.link
        if (l != null && (keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP || keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN)) {
            l.setVolume(l.state.value.volume + if (keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP) 0.05f else -0.05f)
            return true
        }
        // a mouse's forward button (Samsung DeX, a mouse on a tablet); its back button is Android's own Back (#278)
        if (keyCode == android.view.KeyEvent.KEYCODE_FORWARD && state.forward()) return true
        return super.onKeyDown(keyCode, event)
    }

    /** a video on screen and playing; a song from the Music tab is only sound and keeps playing behind
     *  other apps (a black picture-in-picture window for it was no use), unless its video is shown */
    private fun watchingVideo() = state.playback.video != null && state.casting.link == null && state.player.state.value.playing &&
        (!state.playback.music || state.playback.withVideo) && pipOnLeave()

    /** a TV goes small on leaving only with Background play on: off, a TV's own menus (Philips' picture settings,
     *  which count as leaving) put the video in a corner and its settings couldn't be changed for TubeHaus (#207);
     *  a phone or tablet unless it's switched off in Settings (#385) */
    private fun pipOnLeave() = state.store.settings.value.let { if (state.platform.tv) it.backgroundPlay else it.pipOnLeave }

    @androidx.annotation.RequiresApi(26)
    private fun pipParams(): PictureInPictureParams {
        val b = PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9))
        if (Build.VERSION.SDK_INT >= 31) b.setAutoEnterEnabled(watchingVideo()).setSeamlessResizeEnabled(true)
        return b.build()
    }

    /** the player's picture-in-picture button */
    fun startPip() {
        if (Build.VERSION.SDK_INT >= 26) runCatching { enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build()) }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // going home while a video plays: keep it in a small window
        if (watchingVideo() && Build.VERSION.SDK_INT >= 26) {
            runCatching { enterPictureInPictureMode(pipParams()) }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        state.pip = isInPictureInPictureMode
    }

    override fun onStop() {
        super.onStop()
        tube.platform.appOnScreen = false
        // the music queue's place, should the app not come back (#491)
        state.playback.keepQueue()
        state.store.flush()
        // background play is off: pause when the app goes away (but not into picture-in-picture)
        // (music always keeps playing, as a music app does)
        if (!state.store.settings.value.backgroundPlay && !state.pip && !state.playback.music) state.platform.player.pause()
    }

    override fun onDestroy() {
        if (tube.platform.activity === this) tube.platform.activity = null
        controller?.let { MediaController.releaseFuture(it) }
        super.onDestroy()
    }
}
