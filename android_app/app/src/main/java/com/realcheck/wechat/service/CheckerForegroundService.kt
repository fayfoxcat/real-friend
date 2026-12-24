package com.realcheck.wechat.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.realcheck.wechat.MainActivity
import com.realcheck.wechat.R
import com.realcheck.wechat.checker.CheckerController
import com.realcheck.wechat.checker.NotificationProgress

class CheckerForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        CheckerController.init(this)
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                CheckerController.stopCheck()
                stopSelfClean()
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                acquireWakeLock()
                startForeground(
                    NOTIFICATION_ID,
                    buildNotification(
                        NotificationProgress(
                            title = "真实好友 · 正在启动",
                            text = "正在启动微信单删好友检测..."
                        )
                    )
                )
                CheckerController.startCheck(
                    config = CheckerController.currentConfig,
                    onProgressNotify = { prog -> updateNotification(prog) },
                    onFinished = { stopSelfClean() }
                )
            }
        }
        return START_NOT_STICKY
    }

    private fun acquireWakeLock() {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (wakeLock?.isHeld != true) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RealFriend::RunLock")
                wakeLock?.acquire(4 * 60 * 60 * 1000L)
            }
        }
    }

    private fun stopSelfClean() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(
                CHANNEL_ID,
                "真实好友检测进度",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "显示微信单删好友检测进度并提供一键停止按钮"
            }
            mgr.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(progress: NotificationProgress): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, CheckerForegroundService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(progress.title)
            .setContentText(progress.text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(progress.text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_media_pause, "停止检测", stopIntent)

        if (progress.total > 0) {
            builder.setProgress(progress.total, progress.current.coerceIn(0, progress.total), false)
        }
        return builder.build()
    }

    private fun updateNotification(progress: NotificationProgress) {
        val mgr = getSystemService(NotificationManager::class.java)
        mgr.notify(NOTIFICATION_ID, buildNotification(progress))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.realcheck.wechat.action.START"
        const val ACTION_STOP = "com.realcheck.wechat.action.STOP"
        private const val CHANNEL_ID = "real_friend_checker_channel"
        private const val NOTIFICATION_ID = 10086
    }
}
