package com.realcheck.wechat.adb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import com.realcheck.wechat.MainActivity
import com.realcheck.wechat.R
import com.realcheck.wechat.checker.CheckerController
import io.github.muntashirakon.adb.android.AdbMdns
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 本机无线调试 ADB 配对前台服务：
 * 1. 通过 mDNS (_adb-tls-pairing._tcp.) 自动发现系统「使用配对码配对设备」广播的端口；
 * 2. 在系统通知栏提供 RemoteInput 输入框，用户无需离开配对码弹窗即可下拉输入 6 位配对码完成授权；
 * 3. 内置 10 分钟空闲超时与并发防重入，避免服务与 MulticastLock 长期残留。
 */
class AdbPairingService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var adbMdns: AdbMdns? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var idleTimeoutJob: Job? = null
    private val pairingInFlight = AtomicBoolean(false)

    @Volatile
    private var discoveredHost: String = "127.0.0.1"

    @Volatile
    private var discoveredPort: Int = -1

    override fun onCreate() {
        super.onCreate()
        CheckerController.init(this)
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopPairingDiscovery()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SUBMIT_CODE -> {
                val input = RemoteInput.getResultsFromIntent(intent)
                    ?.getCharSequence(KEY_PAIRING_CODE)
                    ?.toString()
                    ?.trim()
                    .orEmpty()
                handlePairingCodeSubmit(input)
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                startForeground(
                    NOTIF_ID,
                    buildSearchingNotification("请打开「开发者选项 → 无线调试 → 使用配对码配对设备」")
                )
                startPairingDiscovery()
            }
        }
        return START_NOT_STICKY
    }

    private fun startPairingDiscovery() {
        stopPairingDiscovery()
        discoveredPort = -1
        CheckerController.adbClient.updateAuthStatus(
            AdbAuthStatus(
                stage = AdbAuthStage.SEARCHING_PAIRING,
                message = "正在监听无线调试配对服务…请进入「无线调试 → 使用配对码配对设备」"
            )
        )

        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wm.createMulticastLock("RealFriend_AdbMdns").apply {
                setReferenceCounted(false)
                acquire()
            }
        }

        adbMdns = AdbMdns(this, AdbMdns.SERVICE_TYPE_TLS_PAIRING) { hostAddress, port ->
            if (port <= 0) return@AdbMdns
            val host = hostAddress?.hostAddress?.takeIf { it.isNotBlank() } ?: "127.0.0.1"
            discoveredHost = host
            discoveredPort = port
            CheckerController.adbClient.updateAuthStatus(
                AdbAuthStatus(
                    stage = AdbAuthStage.PAIRING_READY,
                    message = "已发现配对服务 ($host:$port)，请下拉通知栏输入 6 位配对码",
                    pairingHost = host,
                    pairingPort = port
                )
            )
            updateNotification(buildInputCodeNotification("已发现配对服务（端口 $port），点下方直接输入 6 位配对码"))
        }
        runCatching { adbMdns?.start() }

        idleTimeoutJob = scope.launch {
            delay(PAIRING_IDLE_TIMEOUT_MS)
            stopPairingDiscovery()
            CheckerController.adbClient.updateAuthStatus(
                AdbAuthStatus(
                    stage = AdbAuthStage.DISCONNECTED,
                    message = "配对监听已超时自动关闭，如需配对请重新点击「通知栏配对」"
                )
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun handlePairingCodeSubmit(code: String) {
        val port = discoveredPort
        val host = discoveredHost
        if (port <= 0) {
            updateNotification(buildSearchingNotification("尚未发现配对端口，请保持「使用配对码配对设备」弹窗打开"))
            return
        }
        if (code.filter { it.isDigit() }.length != 6) {
            updateNotification(buildInputCodeNotification("请输入 6 位数字配对码（端口 $port）"))
            return
        }
        if (!pairingInFlight.compareAndSet(false, true)) {
            return
        }

        updateNotification(buildSearchingNotification("正在配对端口 $port，请稍候..."))
        scope.launch {
            try {
                val (ok, msg) = CheckerController.adbClient.pairAndConnect(host, port, code)
                if (ok) {
                    stopPairingDiscovery()
                    val mgr = getSystemService(NotificationManager::class.java)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    mgr.notify(RESULT_NOTIF_ID, buildResultNotification("配对成功", msg))
                    stopSelf()
                } else {
                    updateNotification(buildInputCodeNotification("$msg，请重新输入 6 位配对码（端口 $port）"))
                }
            } finally {
                pairingInFlight.set(false)
            }
        }
    }

    private fun stopPairingDiscovery() {
        idleTimeoutJob?.cancel()
        idleTimeoutJob = null
        runCatching { adbMdns?.stop() }
        adbMdns = null
        runCatching {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        }
        multicastLock = null
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(
                CHANNEL_ID,
                "无线调试配对码输入",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "用于在通知栏下拉直接输入无线调试 6 位配对码完成本机 ADB 授权"
            }
            mgr.createNotificationChannel(ch)
        }
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        10,
        Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun stopIntent(): PendingIntent = PendingIntent.getService(
        this,
        11,
        Intent(this, AdbPairingService::class.java).apply { action = ACTION_STOP },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun buildSearchingNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("真实好友 · 无线调试配对")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openAppIntent())
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "取消配对", stopIntent())
            .build()
    }

    private fun buildInputCodeNotification(text: String): Notification {
        val remoteInput = RemoteInput.Builder(KEY_PAIRING_CODE)
            .setLabel("输入 6 位配对码")
            .build()

        val replyFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val replyPendingIntent = PendingIntent.getService(
            this,
            12,
            Intent(this, AdbPairingService::class.java).apply { action = ACTION_SUBMIT_CODE },
            replyFlags
        )

        val replyAction = NotificationCompat.Action.Builder(
            R.drawable.ic_launcher,
            "输入配对码",
            replyPendingIntent
        )
            .addRemoteInput(remoteInput)
            .setAllowGeneratedReplies(false)
            .build()

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("真实好友 · 已发现配对服务")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openAppIntent())
            .addAction(replyAction)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "取消", stopIntent())
            .build()
    }

    private fun buildResultNotification(title: String, text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("真实好友 · $title")
            .setContentText(text)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openAppIntent())
            .build()
    }

    private fun updateNotification(notification: Notification) {
        val mgr = getSystemService(NotificationManager::class.java)
        mgr.notify(NOTIF_ID, notification)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopPairingDiscovery()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.realcheck.wechat.adb.ACTION_START_PAIRING"
        const val ACTION_STOP = "com.realcheck.wechat.adb.ACTION_STOP_PAIRING"
        const val ACTION_SUBMIT_CODE = "com.realcheck.wechat.adb.ACTION_SUBMIT_CODE"
        const val KEY_PAIRING_CODE = "key_pairing_code"

        private const val CHANNEL_ID = "real_friend_adb_pairing"
        private const val NOTIF_ID = 20011
        private const val RESULT_NOTIF_ID = 20012
        private const val PAIRING_IDLE_TIMEOUT_MS = 10 * 60 * 1000L
    }
}
