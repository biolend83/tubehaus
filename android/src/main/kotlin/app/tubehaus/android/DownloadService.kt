package app.tubehaus.android

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.tubehaus.ui.tr

/**
 * Runs while videos are being saved for offline: without it Android freezes the app and cuts its
 * network soon after the screen goes off, and the downloads stop. Keeps the CPU and the Wi-Fi awake;
 * a quiet notification says how many are on their way.
 */
class DownloadService : Service() {
    companion object {
        private const val CHANNEL = "downloads"
        private const val ID = 8

        /** [n] videos downloading or waiting their turn now; 0: none, the service goes */
        fun set(ctx: Context, n: Int) {
            val i = Intent(ctx, DownloadService::class.java)
            if (n <= 0) {
                // stopped between its start and its first call, Android ends the whole app
                // (ForegroundServiceDidNotStartInTime): then it goes by itself as soon as it has begun
                if (starting > 0) unwanted = true else if (running) runCatching { ctx.stopService(i) }
                return
            }
            i.putExtra("n", n)
            unwanted = false
            // a download that starts with the app in the background (AutoSave) may not be allowed one: it goes on as before
            if (runCatching { ContextCompat.startForegroundService(ctx, i) }.isSuccess) starting++
        }

        // started and not begun yet: every start has to, also one that only changes the number (all of it on the main thread)
        private var starting = 0
        private var unwanted = false
        private var running = false
    }

    private var wifi: WifiManager.WifiLock? = null
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (starting > 0) starting--
        val n = intent?.getIntExtra("n", 1) ?: 1
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel(CHANNEL, tr("Downloads"), NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(
            this, 3, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val note = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(tr("{n} downloading").replace("{n}", "$n"))
            .setContentIntent(open)
            .setProgress(0, 0, true)
            .setOngoing(true)
            .setSilent(true)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(ID, note)
        } catch (_: Exception) {
            // not allowed just now: the downloads go on while the app is open
            stopSelf()
            return START_NOT_STICKY
        }
        running = true
        if (unwanted && starting == 0) { unwanted = false; stopSelf(); return START_NOT_STICKY }
        if (wifi == null) wifi = runCatching {
            @Suppress("DEPRECATION")
            (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "tubehaus:download").apply { setReferenceCounted(false); acquire() }
        }.getOrNull()
        if (wake == null) wake = runCatching {
            (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tubehaus:download").apply { setReferenceCounted(false); acquire(6 * 60 * 60 * 1000L) }
        }.getOrNull()
        return START_NOT_STICKY
    }

    /** Android's own time limit for this kind of service (Android 15): the downloads go on while the app is open */
    override fun onTimeout(startId: Int, fgsType: Int) { stopSelf() }

    override fun onDestroy() {
        running = false
        runCatching { wifi?.release() }
        runCatching { wake?.release() }
        wifi = null
        wake = null
        super.onDestroy()
    }
}
