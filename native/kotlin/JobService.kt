package com.carlospeter.ytdrive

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

/** Keeps a long conversion alive with the screen off. */
class JobService : Service() {
    private var worker: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "jobs")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("YouTube Drive")
            .setContentText(Jobs.stage)
            .setProgress(100, (Jobs.progress * 100).toInt(), false)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("jobs", "Conversions", NotificationManager.IMPORTANCE_LOW))
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        startForeground(1, notification(), type)
        if (worker?.isAlive == true) return START_NOT_STICKY
        val lock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ytdrive:job")
        lock.acquire(24 * 3600_000L)
        worker = Thread {
            // Slightly below the UI so scrolling stays smooth during a conversion.
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT + 2)
            val ticker = Thread {
                try {
                    while (true) {
                        Thread.sleep(1500)
                        manager.notify(1, notification())
                    }
                } catch (_: InterruptedException) {
                }
            }
            ticker.start()
            try {
                Jobs.run(applicationContext)
            } finally {
                ticker.interrupt()
                ticker.join()
                if (lock.isHeld) lock.release()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
        }.also { it.start() }
        return START_NOT_STICKY
    }
}
