package app.tubehaus.android

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.core.content.FileProvider
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cronet.CronetDataSource
import app.tubehaus.engine.Net
import okhttp3.Request
import org.chromium.net.CronetEngine
import java.io.File
import java.util.concurrent.Executor

/** What the app has that the F-Droid edition (src/fdroid, built with -Pfdroid=true) leaves out: its own updater, and Cronet. */
internal object Edition {
    const val UPDATES = true
    const val QUIC = true

    /** downloads the APK into the cache and hands it to the system installer (same signing key, so it updates in place) */
    fun install(app: Context, url: String, progress: (Float) -> Unit, done: (Boolean) -> Unit): Boolean {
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

    /** makes connections over Chrome's network stack (Cronet); null when it can't be loaded here */
    @UnstableApi
    fun quic(ctx: Context, exec: Executor): (() -> DataSource)? {
        val e = CronetEngine.Builder(ctx.applicationContext).enableQuic(true).enableHttp2(true).enableBrotli(true).build() ?: return null
        return { CronetDataSource.Factory(e, exec).setConnectionTimeoutMs(8_000).setReadTimeoutMs(15_000).createDataSource() }
    }
}
