package com.example.engine

import android.app.Notification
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
import com.example.BoltFetchApp
import com.example.MainActivity
import com.example.R
import com.example.util.Formatters
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class DownloadForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var monitorJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    private fun acquireLocks() {
        runCatching {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BoltFetch::DownloadWakeLock")
                    .apply { setReferenceCounted(false) }
            }
            if (wakeLock?.isHeld != true) {
                // Safe 2-hour cap so lock can never leak if killed unexpectedly
                wakeLock?.acquire(2 * 60 * 60 * 1000L)
            }
        }
        runCatching {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                @Suppress("DEPRECATION")
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "BoltFetch::DownloadWifiLock")
                    .apply { setReferenceCounted(false) }
            }
            if (wifiLock?.isHeld != true) {
                wifiLock?.acquire()
            }
        }
    }

    private fun releaseLocks() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as BoltFetchApp
        when (intent?.action) {
            ACTION_PAUSE_ALL -> {
                app.downloadEngine.pauseAll()
                stopSelfSafely()
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                stopSelfSafely()
                return START_NOT_STICKY
            }
        }

        val initial = buildNotification(
            title = "BoltFetch running",
            text = "Preparing multi-chunk download...",
            progress = 0,
            indeterminate = true,
        )
        acquireLocks()
        val started = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, initial, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIFICATION_ID, initial)
            }
        }.isSuccess
        if (!started) {
            releaseLocks()
            stopSelf()
            return START_NOT_STICKY
        }

        if (monitorJob?.isActive != true) {
            monitorJob = scope.launch {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                while (isActive) {
                    val snapshot = app.downloadEngine.getNotificationSnapshot()
                    if (snapshot.activeCount == 0) {
                        stopSelfSafely()
                        break
                    }
                    val laneText = buildString {
                        if (snapshot.wifiBps > 0L) append("Wi-Fi ${Formatters.formatSpeed(snapshot.wifiBps)}")
                        if (snapshot.cellBps > 0L) {
                            if (isNotEmpty()) append(" + ")
                            append("Cell ${Formatters.formatSpeed(snapshot.cellBps)}")
                        }
                        if (isEmpty()) append(Formatters.formatSpeed(snapshot.totalBps))
                    }
                    val title = if (snapshot.activeCount == 1) {
                        snapshot.primaryName
                    } else {
                        "${snapshot.activeCount} downloads active"
                    }
                    nm.notify(
                        NOTIFICATION_ID,
                        buildNotification(
                            title = title,
                            text = "${snapshot.overallPercent}% • $laneText",
                            progress = snapshot.overallPercent,
                            indeterminate = snapshot.overallPercent <= 0,
                        ),
                    )
                    delay(800L)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun stopSelfSafely() {
        monitorJob?.cancel()
        releaseLocks()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.notification_channel_name),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = getString(R.string.notification_channel_desc)
                    setShowBadge(false)
                }
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun buildNotification(
        title: String,
        text: String,
        progress: Int,
        indeterminate: Boolean,
    ): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val pauseIntent = Intent(this, DownloadForegroundService::class.java).apply {
            action = ACTION_PAUSE_ALL
        }
        val pausePending = PendingIntent.getService(
            this, 1, pauseIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progress.coerceIn(0, 100), indeterminate)
            .addAction(android.R.drawable.ic_media_pause, "Pause all", pausePending)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        releaseLocks()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "boltfetch_downloads"
        const val NOTIFICATION_ID = 4401
        const val ACTION_START = "com.example.boltfetch.ACTION_START"
        const val ACTION_PAUSE_ALL = "com.example.boltfetch.ACTION_PAUSE_ALL"
        const val ACTION_STOP = "com.example.boltfetch.ACTION_STOP"

        fun start(context: Context) {
            val intent = Intent(context, DownloadForegroundService::class.java).apply {
                action = ACTION_START
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }
    }
}
