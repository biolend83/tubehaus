package app.tubehaus.android

import app.tubehaus.ui.Quiet
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import coil3.request.allowHardware
import app.tubehaus.engine.JsSabr
import app.tubehaus.engine.Fallback
import app.tubehaus.engine.YouTube
import app.tubehaus.cast.Lan as NearLan
import android.os.Build
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import android.app.UiModeManager
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import androidx.core.content.FileProvider
import okhttp3.Request
import app.tubehaus.engine.Net
import app.tubehaus.engine.Cipher
import app.tubehaus.engine.Sabr
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Uri
import android.provider.Settings
import android.view.WindowManager
import app.tubehaus.data.Store
import app.tubehaus.ui.AppState
import app.tubehaus.ui.Platform
import app.tubehaus.ui.VideoPlayer
import app.tubehaus.ui.Caster
import app.tubehaus.cast.GoogleCast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File
import okio.Path
import okio.Path.Companion.toOkioPath
import kotlin.math.roundToInt

class TubeApp : Application() {
    lateinit var platform: AndroidPlatform
        private set
    val state: AppState by lazy { AppState(platform, Store(platform.dataDir)) }

    override fun onCreate() {
        super.onCreate()
        platform = AndroidPlatform(this)
        // an error that ends the app: written down first, and offered to copy the next time it opens (CrashDialog)
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching {
                val dir = File(filesDir, "tubehaus").apply { mkdirs() }
                File(dir, "crash.txt").writeText(
                    "TubeHaus ${app.tubehaus.ui.VERSION} · Android ${Build.VERSION.RELEASE} (${Build.VERSION.SDK_INT}) · ${Build.MANUFACTURER} ${Build.MODEL}\n" +
                        "thread ${t.name}\n" + e.stackTraceToString().take(12_000),
                )
            }
            before?.uncaughtException(t, e)
        }
        // new video notifications, also while TubeHaus is closed (not on a TV)
        if (!platform.tv) runCatching { UploadAlerts.schedule(this) }
    }
}

val Context.tube: TubeApp get() = applicationContext as TubeApp

/** the release key's certificate (TubeHaus-release-*.apk); TubeHaus-*.apk is signed with a debug key */
private const val RELEASE_KEY_SHA256 = "2d827d6ab148e56e3b45d6b84ec6e7cf8e36a4c6bb90babbb994f2fb7dfea595"

class AndroidPlatform(private val app: Application) : Platform {
    override val name = "android"
    override val notifiesUploads: Boolean get() = !tv
    override fun readableImage(b: coil3.request.ImageRequest.Builder) = b.allowHardware(false)

    // the TV client's locked links (videos made for kids...): opened by yt-dlp's solver in a hidden WebView
    init {
        Cipher.solver = WebSolver(app)
        // what nothing else plays: SABR (BotGuard and the n solver in a hidden page), its formats kept in the cache while they play
        Sabr.dir = java.io.File(app.cacheDir, "sabr").apply { deleteRecursively() }
        // V8 with its JIT where the app carries it (arm64): no WebView, and faster than one; else the hidden WebView
        // (QuickJS only interprets, many times slower on a phone); QuickJS where neither is there
        val load = { name: String -> runCatching { app.assets.open(name).use { it.readBytes().decodeToString() } }.getOrNull() }
        val cache = java.io.File(app.cacheDir, "sabr-js")
        val web = runCatching { android.webkit.WebView.getCurrentWebViewPackage() != null }.getOrDefault(false)
        val lite = runCatching { app.assets.open("sabr-lite.js").close() }.isSuccess
        Sabr.host = when {
            lite && V8Runtime.available -> Fallback(JsSabr(load, cache) { V8Runtime(it, 512) }) { if (web) WebSabr(app) else JsSabr(load, cache) }
            web || !lite -> WebSabr(app)
            else -> JsSabr(load, cache)
        }
        YouTube.prewarm(4_000)
        Sabr.only = runCatching {
            app.packageManager.getApplicationInfo(app.packageName, PackageManager.GET_META_DATA).metaData?.get("tubehaus.sabrOnly")?.toString() == "true"
        }.getOrDefault(false)
    }

    /** the certificate this copy is signed with is the release key's (its SHA-256, as apksigner prints it) */
    override val releaseKey: Boolean by lazy {
        runCatching {
            val pm = app.packageManager
            val certs = if (Build.VERSION.SDK_INT >= 28)
                pm.getPackageInfo(app.packageName, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo?.apkContentsSigners
            else @Suppress("DEPRECATION") pm.getPackageInfo(app.packageName, PackageManager.GET_SIGNATURES).signatures
            certs.orEmpty().any { s ->
                java.security.MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) } == RELEASE_KEY_SHA256
            }
        }.getOrDefault(false)
    }
    override val dataDir: Path = File(app.filesDir, "tubehaus").toOkioPath()
    override val cacheDir: Path = app.cacheDir.toOkioPath()
    /** the Downloads page's Change opens Android's folder picker (an SD card too) */
    override val canChooseDownloads: Boolean get() = !isTv
    override fun mediaChanged(path: String) {
        runCatching { android.media.MediaScannerConnection.scanFile(app, arrayOf(path), null, null) }
    }
    override fun pickFolder(start: String, done: (String?) -> Unit) { activity?.pickFolder(done) ?: done(null) }
    /** a TV says so by its UI mode (Android TV, Google TV) or the leanback feature */
    private val isTv: Boolean by lazy {
        (app.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager).currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
            app.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }
    // Android's developer or accessibility setting that turns animations off (the animator scale at 0)
    override val stillScreen: Boolean
        get() = runCatching { android.provider.Settings.Global.getFloat(app.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }.getOrDefault(false)
    override val weak: Boolean by lazy {
        val am = app.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        // TV sticks with 1.5 to 2 GB (Chromecast HD, Fire TV Stick 4K Max) may give an app a large heap and still
        // have a slow GPU: count them as small too (#142)
        val total = runCatching { android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.totalMem }.getOrDefault(0L)
        Runtime.getRuntime().maxMemory() <= 300L * 1024 * 1024 || am.isLowRamDevice ||
            (isTv && total in 1L..(2560L * 1024 * 1024))
    }
    // Settings → TV mode can force it either way (a TV box that doesn't say it is one)
    override val tv: Boolean
        get() = when (runCatching { (app as TubeApp).state.store.settings.value.tvMode }.getOrDefault(0)) {
            1 -> true
            2 -> false
            else -> isTv
        }
    // a TV has a remote, not a touch screen: it gets the wide layout and the keyboard player
    override val touch: Boolean get() = !tv
    private val playerLazy = lazy {
        AndroidPlayer.longBuffer = runCatching { (app as TubeApp).state.store.settings.value.longBuffer }.getOrDefault(false)
        AndroidPlayer(app).also { it.onScreen(appOnScreen) }
    }
    val androidPlayer by playerLazy
    /** the app is on the phone's screen (#129: the picture with Android Auto connected); never makes the player itself */
    var appOnScreen = true
        set(v) { field = v; if (playerLazy.isInitialized()) androidPlayer.onScreen(v) }
    override val inSight: Boolean get() = appOnScreen
    override val keyboardOnTop: Boolean by lazy { isTv && android.os.Build.MANUFACTURER.equals("Amazon", ignoreCase = true) }
    override val player: VideoPlayer get() = androidPlayer

    /** lets multicast packets in while looking for Cast devices (Android drops them otherwise) */
    private val multicastLock by lazy {
        (app.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager)
            .createMulticastLock("tubehaus-cast").apply { setReferenceCounted(false) }
    }
    override val caster: Caster by lazy {
        GoogleCast(
            CoroutineScope(SupervisorJob() + Dispatchers.Main + Quiet),
            awake = { d -> CastService.set(app, d) },
            multicast = { on -> runCatching { if (on) multicastLock.acquire() else multicastLock.release() } },
        )
    }

    /** nearby devices: lets the other devices' hellos in, as for Cast */
    private val nearLock by lazy {
        (app.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager)
            .createMulticastLock("tubehaus-near").apply { setReferenceCounted(false) }
    }
    override val nearby: app.tubehaus.ui.Nearby by lazy {
        NearLan { on -> runCatching { if (on) nearLock.acquire() else nearLock.release() } }
    }

    /** set by the activity: runs file pickers and full screen, which need an Activity */
    var activity: MainActivity? = null

    override fun share(title: String, url: String): Boolean {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, title).putExtra(Intent.EXTRA_TEXT, url)
        val chooser = Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try { app.startActivity(chooser); true } catch (e: ActivityNotFoundException) { false }
    }

    override val canVpnSettings get() = true
    override fun openVpnSettings() {
        try { app.startActivity(Intent(android.provider.Settings.ACTION_VPN_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        catch (_: Exception) { try { app.startActivity(Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {} }
    }

    override fun openExternal(url: String) {
        try {
            app.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {}
    }

    override fun saveFile(name: String, mime: String, bytes: ByteArray, done: (Boolean) -> Unit) {
        activity?.saveFile(name, mime, bytes, done) ?: done(false)
    }

    override fun openTextFile(done: (String?) -> Unit) {
        activity?.openTextFile(done) ?: done(null)
    }

    override val canOpenFolderFiles: Boolean get() = !isTv
    /** phones and tablets; a TV only when something there opens files (a Fire TV often has nothing: #509, #655) */
    override val canPickPicture: Boolean by lazy {
        !isTv || runCatching {
            Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*").resolveActivity(app.packageManager) != null
        }.getOrDefault(false)
    }
    override fun pickPicture(size: Int, done: (Result<ByteArray>?) -> Unit) { activity?.pickPicture(size, done) ?: done(null) }
    override fun openFolderFiles(done: (List<Pair<String, String>>) -> Unit) { activity?.openFolderFiles(done) ?: done(emptyList()) }
    override fun openTextFiles(done: (List<Pair<String, String>>) -> Unit) {
        activity?.openTextFiles(done) ?: done(emptyList())
    }

    override fun setImmersive(on: Boolean) {
        activity?.setHideBars(on)
    }

    override val canPip: Boolean
        get() = !tv && android.os.Build.VERSION.SDK_INT >= 26 &&
            app.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE)
    override fun startPip() { activity?.startPip() }

    /** a saved part of a video (#650): into Movies/TubeHaus with MediaStore, where the gallery and other apps see it */
    override fun keepClip(path: String): String? {
        if (Build.VERSION.SDK_INT < 29) { mediaChanged(path); return path }
        val src = java.io.File(path)
        return runCatching {
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Video.Media.DISPLAY_NAME, src.name)
                put(android.provider.MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(android.provider.MediaStore.Video.Media.RELATIVE_PATH, android.os.Environment.DIRECTORY_MOVIES + "/TubeHaus")
                put(android.provider.MediaStore.Video.Media.IS_PENDING, 1)   // the gallery shows it once it is whole
            }
            val r = app.contentResolver
            val uri = r.insert(android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return@runCatching null
            try {
                (r.openOutputStream(uri) ?: error("no output")).use { out -> src.inputStream().use { it.copyTo(out) } }
                r.update(uri, android.content.ContentValues().apply { put(android.provider.MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            } catch (e: Exception) {
                runCatching { r.delete(uri, null, null) }   // no empty or cut-off video left in the gallery
                throw e
            }
            src.delete()
            android.os.Environment.DIRECTORY_MOVIES + "/TubeHaus/" + src.name
        }.getOrNull() ?: path.also { mediaChanged(it) }
    }

    /** the Screenshot button: into Pictures/TubeHaus with MediaStore (no permission needed on Android 10+), and the clipboard */
    override fun saveScreenshot(png: String, name: String): String? = runCatching {
        if (Build.VERSION.SDK_INT < 29) return null
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, "$name.png")
            put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, android.os.Environment.DIRECTORY_PICTURES + "/TubeHaus")
        }
        val r = app.contentResolver
        val uri = r.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        r.openOutputStream(uri)?.use { out -> java.io.File(png).inputStream().use { it.copyTo(out) } } ?: return null
        java.io.File(png).delete()
        runCatching {
            val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newUri(r, name, uri))
        }
        uri.toString()
    }.getOrNull()
    override fun openScreenshot(at: String) {
        runCatching {
            app.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(at), "image/png")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }
    }
    override val screenshotOpen: String get() = "Open"
    override val linkSettings: Boolean get() = !tv && android.os.Build.VERSION.SDK_INT >= 31
    override fun openLinkSettings() {
        runCatching {
            app.startActivity(android.content.Intent(android.provider.Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS,
                android.net.Uri.parse("package:" + app.packageName)).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    override fun fullscreenPortrait(portrait: Boolean) { activity?.fullPortrait = portrait }

    // the app's theme, not the phone's, behind and in the status and navigation bars: a dark theme on a phone in
    // light mode had a white strip with dark icons at the top (#280)
    override fun titleBar(background: androidx.compose.ui.graphics.Color) {
        val w = activity?.window ?: return
        w.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(background.toArgb()))
        val light = background.luminance() > 0.5f
        androidx.core.view.WindowCompat.getInsetsController(w, w.decorView).apply {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
    }

    override fun setFullscreen(on: Boolean) {
        activity?.setFullscreen(on)
    }

    /** brightness set by the gesture lasts until the video is closed (Discord); then the system's applies again */
    override fun resetBrightness() {
        activity?.runOnUiThread { activity?.window?.let { w -> w.attributes = w.attributes.apply { screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE } } }
    }

    private val audio by lazy { app.getSystemService(Context.AUDIO_SERVICE) as AudioManager }

    /** this window's brightness; until the gesture sets one it follows the system setting */
    private val haptics by lazy { Haptics(app) }
    override fun vibrate(type: androidx.compose.ui.hapticfeedback.HapticFeedbackType) = haptics.play(type)

    override fun brightness(): Float? {
        val w = activity?.window ?: return null
        val own = w.attributes.screenBrightness
        if (own >= 0) return own
        return runCatching { Settings.System.getInt(app.contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f }.getOrDefault(0.5f)
    }

    override fun setBrightness(v: Float) {
        val w = activity?.window ?: return
        w.attributes = w.attributes.apply { screenBrightness = v.coerceIn(0.01f, 1f) }
    }

    override fun mediaVolume(): Float {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        return audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max
    }

    override fun setMediaVolume(v: Float) {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, (v.coerceIn(0f, 1f) * max).roundToInt(), 0)
    }

    /** downloads the APK into the cache and hands it to the system installer (same signing key, so it updates in place) */
    override fun installUpdate(url: String, progress: (Float) -> Unit, done: (Boolean) -> Unit): Boolean {
        val main = Handler(Looper.getMainLooper())
        Thread {
            val ok = runCatching {
                val dir = File(app.cacheDir, "updates").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
                val apk = File(dir, "TubeHaus.apk")
                Net.client.newCall(Request.Builder().url(url).build()).execute().use { r ->
                    require(r.isSuccessful) { "HTTP ${r.code}" }
                    val body = r.body ?: error("empty")
                    val total = body.contentLength().takeIf { it > 0 } ?: -1
                    body.byteStream().use { inp ->
                        apk.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            var got = 0L
                            var shown = -1
                            while (true) {
                                val n = inp.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n); got += n
                                val pct = if (total > 0) (got * 100 / total).toInt() else 0
                                if (pct != shown) { shown = pct; main.post { progress(pct / 100f) } }
                            }
                        }
                    }
                }
                val uri = FileProvider.getUriForFile(app, app.packageName + ".updates", apk)
                main.post { progress(1f) }
                app.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
            }.isSuccess
            main.post { done(ok) }
        }.start()
        return true
    }

    /** Pretendard, one variable font file for every weight (assets: common/fonts) */
    override val font: androidx.compose.ui.text.font.FontFamily? by lazy {
        runCatching {
            androidx.compose.ui.text.font.FontFamily(listOf(400, 500, 600, 700, 800).map { w ->
                androidx.compose.ui.text.font.Font("PretendardVariable.ttf", app.assets, androidx.compose.ui.text.font.FontWeight(w),
                    variationSettings = androidx.compose.ui.text.font.FontVariation.Settings(androidx.compose.ui.text.font.FontVariation.weight(w)))
            })
        }.getOrNull()
    }

    override fun wallpaperColors(dark: Boolean): ColorScheme? =
        if (Build.VERSION.SDK_INT < 31) null else if (dark) dynamicDarkColorScheme(app) else dynamicLightColorScheme(app)

    /** YTDLnis and Seal take a shared link and download it; the first one installed gets it */
    override fun externalDownload(url: String): Boolean {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url)
        val pm = app.packageManager
        for (pkg in listOf("com.deniscerri.ytdl", "com.junkfood.seal", "com.junkfood.seal.foss")) {
            val target = Intent(send).setPackage(pkg)
            if (pm.queryIntentActivities(target, 0).isEmpty()) continue
            return try { app.startActivity(target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true } catch (_: ActivityNotFoundException) { false }
        }
        return false
    }

    override fun online(): Boolean = runCatching {
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }.getOrDefault(true)

    // the device's own text-to-speech, started with the first line it is to read
    private var tts: android.speech.tts.TextToSpeech? = null
    @Volatile private var ttsReady = false
    @Volatile private var queued = 0
    override val canSpeak: Boolean get() = true
    override fun speak(text: String, lang: String, rate: Float) {
        val t = tts ?: android.speech.tts.TextToSpeech(app) { ok -> ttsReady = ok == android.speech.tts.TextToSpeech.SUCCESS }.also { n ->
            tts = n
            n.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { queued = (queued - 1).coerceAtLeast(0) }
                @Deprecated("Deprecated in Java") override fun onError(id: String?) { queued = (queued - 1).coerceAtLeast(0) }
            })
        }
        if (!ttsReady) return
        t.language = java.util.Locale.forLanguageTag(lang)
        t.setSpeechRate(rate)
        // two lines behind: straight to the one said now
        val mode = if (queued >= 2) { queued = 0; android.speech.tts.TextToSpeech.QUEUE_FLUSH } else android.speech.tts.TextToSpeech.QUEUE_ADD
        queued++
        t.speak(text, mode, null, "vo" + System.nanoTime())
    }
    override fun stopSpeaking() { queued = 0; runCatching { tts?.stop() } }

    override fun charging(): Boolean =
        (app.getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager).isCharging
}
