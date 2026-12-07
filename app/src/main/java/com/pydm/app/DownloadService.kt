package com.pydm.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Keeps the process alive (and the CPU awake) while downloads run or are scheduled. */
class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Manager.init(applicationContext)
        val channel = "downloads"
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(channel, "Downloads", NotificationManager.IMPORTANCE_LOW))
        }
        startFg(build(channel, "PyDownloadManager", "در حال آماده‌سازی…"))
        if (wake == null) {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "pydm:download").apply { setReferenceCounted(false); acquire(12 * 60 * 60 * 1000L) }
        }
        job?.cancel()
        job = scope.launch {
            var idle = 0
            while (true) {
                val items = Manager.items.value
                val active = items.filter { it.status == Status.DOWNLOADING || it.status == Status.CONNECTING }
                val queued = items.count { it.status == Status.QUEUED }
                val sched = items.count { it.status == Status.SCHEDULED }
                if (active.isEmpty() && queued == 0 && sched == 0) {
                    if (++idle >= 3) break
                } else idle = 0
                val speed = active.sumOf { it.speed }
                val text = "${active.size} فعال · $queued در صف" + (if (sched > 0) " · $sched زمان‌بندی" else "") +
                    (if (speed > 0) " · ↓ ${fmtSpeed(speed)}" else "")
                val title = active.firstOrNull()?.filename ?: "PyDownloadManager"
                nm.notify(1, build(channel, title, text))
                delay(1000)
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startFg(n: Notification) {
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(1, n)
    }

    private fun build(channel: String, title: String, text: String): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, channel)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title).setContentText(text)
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(pi).build()
    }

    override fun onDestroy() {
        job?.cancel()
        scope.cancel()
        try { wake?.release() } catch (_: Exception) { }
        Manager.shutdownSave()
        super.onDestroy()
    }
}
