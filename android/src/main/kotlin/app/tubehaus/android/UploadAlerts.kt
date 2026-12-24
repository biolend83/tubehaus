package app.tubehaus.android

import app.tubehaus.ui.Quiet
import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import app.tubehaus.engine.Sys
import app.tubehaus.engine.Video
import app.tubehaus.ui.tr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/**
 * New video notifications on Android (Settings → New video notifications, on by default): about every
 * 15 minutes Android's own job scheduler wakes this, the subscriptions' feeds are read, and an upload not seen
 * before shows as a notification, while TubeHaus isn't on the screen (there the bell already counts it).
 * The same rules as the computer's (desktop/TrayMenu.kt): what was there the first time isn't news; Shorts,
 * channels muted in the bell and uploads older than two days are left out. One upload says its channel and
 * title, and opens it; several say how many, and open the app.
 */
object UploadAlerts {
    private const val JOB_ID = 4711
    private const val CHANNEL = "uploads"
    private const val NOTIFY_ID = 4712
    private const val EVERY_MS = 15 * 60_000L
    private const val MAX_AGE_SEC = 2 * 86400L
    /** besides what the feeds list now, this many uploads seen before are remembered, so each is told once */
    private const val KEEP = 600

    /** asked at each start; a job already there is left as it is */
    fun schedule(ctx: Context) {
        val js = ctx.getSystemService(JobScheduler::class.java) ?: return
        if (js.getPendingJob(JOB_ID) != null) return
        js.schedule(
            JobInfo.Builder(JOB_ID, ComponentName(ctx, UploadAlertJob::class.java))
                .setPeriodic(EVERY_MS)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .build(),
        )
    }

    private fun seenFile(ctx: Context) = File(ctx.filesDir, "upload-alerts-seen.txt")

    /** one look at the feeds; false when it should be tried again later */
    suspend fun check(ctx: Context): Boolean {
        val state = ctx.tube.state
        val set = state.store.settings.value
        if (!set.uploadAlerts || set.subsFeedOff || set.kids || state.store.lib.value.subs.isEmpty()) return true
        val all = runCatching { state.feed.all(force = true) }.getOrNull().orEmpty()
        if (all.isEmpty()) return false
        val file = seenFile(ctx)
        val first = !file.exists()
        val seen = if (first) emptyList() else file.readLines().filter { it.isNotBlank() }
        val (fresh, keep) = step(seen, all, set.bellMuted.toSet(), Sys.nowMs() / 1000 - MAX_AGE_SEC)
        file.writeText(keep.joinToString("\n"))
        if (!first && fresh.isNotEmpty() && !onScreen()) notify(ctx, fresh)
        return true
    }

    /**
     * One look, without Android: the uploads to tell (not seen before, no Short, not muted, newer than [from]) and
     * the uploads to remember for the next look. What the feeds list now goes last, so it is never the part let go
     * while it is still there: a stream live for days (whose time is when it was first seen, so it always looks
     * new) was among the first remembered and the first let go, and came back as news again and again.
     */
    internal fun step(seen: Collection<String>, all: List<Video>, muted: Set<String>, from: Long): Pair<List<Video>, List<String>> {
        val known = seen.toHashSet()
        val fresh = all.filter { it.id !in known && !it.short && it.channelId !in muted && it.publishedAt > from }.distinctBy { it.id }
        val now = all.mapTo(LinkedHashSet()) { it.id }
        val keep = (seen.filter { it !in now } + now).takeLast(now.size + KEEP)
        return fresh to keep
    }

    /** TubeHaus is the app in front */
    private fun onScreen(): Boolean {
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        return info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    private fun notify(ctx: Context, fresh: List<Video>) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel(CHANNEL, tr("New video notifications"), NotificationManager.IMPORTANCE_DEFAULT))
        if (Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        val one = fresh.singleOrNull()
        // one upload opens it (MainActivity opens YouTube links); several open the app
        val open = Intent(ctx, MainActivity::class.java).apply {
            if (one != null) { action = Intent.ACTION_VIEW; data = Uri.parse("https://www.youtube.com/watch?v=" + one.id) }
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val tap = PendingIntent.getActivity(ctx, 0, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(if (one != null) one.author.ifEmpty { "TubeHaus" } else tr("{n} new videos").replace("{n}", "${fresh.size}"))
            .setContentText(one?.title ?: fresh.take(3).joinToString(" · ") { it.author })
            .setStyle(if (one == null) NotificationCompat.BigTextStyle().bigText(fresh.take(5).joinToString("\n") { it.author + ": " + it.title }) else null)
            .setContentIntent(tap)
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIFY_ID, n)
    }
}

/** Android's job scheduler runs this about every 15 minutes (UploadAlerts) */
class UploadAlertJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + Quiet)
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        work = scope.launch {
            val ok = runCatching { UploadAlerts.check(applicationContext) }.getOrDefault(false)
            // smart downloads and the channels saved by themselves go on with the app closed (Discord): the job stays
            // until they are down, as long as Android lets it
            runCatching {
                val state = applicationContext.tube.state
                kotlinx.coroutines.withContext(Dispatchers.Main) { app.tubehaus.ui.saveInBackground(state) }
                val end = System.currentTimeMillis() + 8 * 60_000L
                kotlinx.coroutines.delay(3000)
                while (state.offline.pending.isNotEmpty() && System.currentTimeMillis() < end) kotlinx.coroutines.delay(3000)
            }
            jobFinished(params, !ok)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        return true
    }
}
