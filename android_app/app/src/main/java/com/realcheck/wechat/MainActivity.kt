package com.realcheck.wechat

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.card.MaterialCardView
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.realcheck.wechat.adb.AdbAuthStage
import com.realcheck.wechat.adb.AdbPairingService
import com.realcheck.wechat.checker.CheckerConfig
import com.realcheck.wechat.checker.CheckerController
import com.realcheck.wechat.service.CheckerForegroundService
import com.realcheck.wechat.update.AppUpdateChecker
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var cardAdbStatus: MaterialCardView
    private lateinit var tvAdbTitle: TextView
    private lateinit var tvAdbStatus: TextView
    private lateinit var btnStartPairing: Button
    private lateinit var btnReconnectAdb: Button

    private lateinit var btnStartStop: Button
    private lateinit var btnClearHistory: Button
    private lateinit var tvEtaBadge: TextView
    private lateinit var tvRunStatus: TextView
    private lateinit var progressCheck: LinearProgressIndicator
    private lateinit var tvStats: TextView

    private lateinit var tvDeletedHeader: TextView
    private lateinit var btnCopyDeletedNames: Button
    private lateinit var tvDeletedList: TextView

    private lateinit var tvVersion: TextView
    private lateinit var btnCheckUpdate: Button
    private lateinit var btnOpenGithub: Button

    private var pendingStartPairingAfterPerm = false

    private val notifPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (pendingStartPairingAfterPerm) {
            pendingStartPairingAfterPerm = false
            if (granted) {
                launchPairingAndOpenDevOptions()
            } else {
                toast("需要通知权限以在通知栏输入配对码")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        CheckerController.init(this)
        bindViews()
        setupListeners()
        observeStates()

        lifecycleScope.launch {
            CheckerController.adbClient.connectAuto(3500L)
        }
    }

    private fun bindViews() {
        cardAdbStatus = findViewById(R.id.cardAdbStatus)
        tvAdbTitle = findViewById(R.id.tvAdbTitle)
        tvAdbStatus = findViewById(R.id.tvAdbStatus)
        btnStartPairing = findViewById(R.id.btnStartPairing)
        btnReconnectAdb = findViewById(R.id.btnReconnectAdb)

        btnStartStop = findViewById(R.id.btnStartStop)
        btnClearHistory = findViewById(R.id.btnClearHistory)
        tvEtaBadge = findViewById(R.id.tvEtaBadge)
        tvRunStatus = findViewById(R.id.tvRunStatus)
        progressCheck = findViewById(R.id.progressCheck)
        tvStats = findViewById(R.id.tvStats)

        tvDeletedHeader = findViewById(R.id.tvDeletedHeader)
        btnCopyDeletedNames = findViewById(R.id.btnCopyDeletedNames)
        tvDeletedList = findViewById(R.id.tvDeletedList)

        tvVersion = findViewById(R.id.tvVersion)
        btnCheckUpdate = findViewById(R.id.btnCheckUpdate)
        btnOpenGithub = findViewById(R.id.btnOpenGithub)
        tvVersion.text = "v${BuildConfig.VERSION_NAME}"
    }

    private fun setupListeners() {
        btnStartPairing.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                pendingStartPairingAfterPerm = true
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return@setOnClickListener
            }
            launchPairingAndOpenDevOptions()
        }

        btnReconnectAdb.setOnClickListener {
            lifecycleScope.launch {
                val (ok, msg) = CheckerController.adbClient.connectAuto(6000L)
                toast(if (ok) "无线调试已连接" else msg)
            }
        }

        btnStartStop.setOnClickListener {
            if (CheckerController.isRunning()) {
                val stopIntent = Intent(this, CheckerForegroundService::class.java).apply {
                    action = CheckerForegroundService.ACTION_STOP
                }
                startService(stopIntent)
                return@setOnClickListener
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }

            lifecycleScope.launch {
                if (!CheckerController.adbClient.isConnected()) {
                    val (ok, msg) = CheckerController.adbClient.connectAuto(6000L)
                    if (!ok) {
                        toast("请先配对无线调试：$msg")
                        return@launch
                    }
                }

                CheckerController.currentConfig = CheckerConfig()
                val startIntent = Intent(this@MainActivity, CheckerForegroundService::class.java).apply {
                    action = CheckerForegroundService.ACTION_START
                }
                ContextCompat.startForegroundService(this@MainActivity, startIntent)
            }
        }

        btnClearHistory.setOnClickListener {
            if (CheckerController.isRunning()) {
                toast("请先停止检测")
                return@setOnClickListener
            }
            CheckerController.repo.clearAllHistory()
            toast("已清除记录")
        }

        btnCopyDeletedNames.setOnClickListener {
            val deleted = CheckerController.state.value.deletedRecords
            if (deleted.isEmpty()) {
                toast("暂无被单删好友")
                return@setOnClickListener
            }
            val names = deleted.joinToString("\n") { it.displayName }
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("被单删好友名称", names))
            toast("已复制 ${deleted.size} 位好友名称")
        }

        btnCheckUpdate.setOnClickListener {
            btnCheckUpdate.isEnabled = false
            btnCheckUpdate.text = "检查中..."
            lifecycleScope.launch {
                val res = AppUpdateChecker.checkLatest()
                btnCheckUpdate.isEnabled = true
                btnCheckUpdate.text = "检查更新"
                res.onSuccess { info ->
                    if (info.hasUpdate) {
                        val notes = info.releaseNotes.ifBlank { "发现新版本 v${info.latestVersion}" }
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("发现新版本 v${info.latestVersion}")
                            .setMessage("当前版本：v${info.currentVersion}\n最新版本：v${info.latestVersion}\n\n$notes")
                            .setPositiveButton("下载更新") { _, _ -> openUrl(info.downloadUrl) }
                            .setNegativeButton("暂不更新", null)
                            .show()
                    } else {
                        toast("当前已是最新版本 (v${info.currentVersion})")
                    }
                }.onFailure { err ->
                    toast("检查更新失败：${err.message ?: "网络异常"}")
                }
            }
        }

        btnOpenGithub.setOnClickListener {
            openUrl(AppUpdateChecker.REPO_URL)
        }
    }

    private fun openUrl(url: String) {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure {
            toast("无法打开链接：$url")
        }
    }

    private fun launchPairingAndOpenDevOptions() {
        val intent = Intent(this, AdbPairingService::class.java).apply {
            action = AdbPairingService.ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
        toast("请在无线调试点击「使用配对码配对设备」后下拉通知栏输入")

        runCatching {
            startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
        }
    }

    private fun observeStates() {
        lifecycleScope.launch {
            CheckerController.adbAuthStatus.collect { auth ->
                tvAdbStatus.text = auth.message
                when (auth.stage) {
                    AdbAuthStage.CONNECTED -> {
                        cardAdbStatus.setCardBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.shizuku_ok_container))
                        val c = ContextCompat.getColor(this@MainActivity, R.color.shizuku_ok_text)
                        tvAdbTitle.setTextColor(c)
                        tvAdbStatus.setTextColor(c)
                        tvAdbTitle.text = "无线调试已连接"
                        btnStartPairing.text = "重新配对"
                    }
                    AdbAuthStage.CONNECTING -> {
                        cardAdbStatus.setCardBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.shizuku_primary_container))
                        val c = ContextCompat.getColor(this@MainActivity, R.color.shizuku_on_primary_container)
                        tvAdbTitle.setTextColor(c)
                        tvAdbStatus.setTextColor(c)
                        tvAdbTitle.text = "正在连接无线调试"
                        btnStartPairing.text = "通知栏配对"
                    }
                    AdbAuthStage.SEARCHING_PAIRING, AdbAuthStage.PAIRING_READY, AdbAuthStage.PAIRING_IN_PROGRESS -> {
                        cardAdbStatus.setCardBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.shizuku_warn_container))
                        val c = ContextCompat.getColor(this@MainActivity, R.color.shizuku_warn_text)
                        tvAdbTitle.setTextColor(c)
                        tvAdbStatus.setTextColor(c)
                        tvAdbTitle.text = if (auth.stage == AdbAuthStage.PAIRING_READY) "已发现配对端口" else "等待无线调试配对"
                        btnStartPairing.text = "前往无线调试"
                    }
                    else -> {
                        cardAdbStatus.setCardBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.shizuku_primary_container))
                        val c = ContextCompat.getColor(this@MainActivity, R.color.shizuku_on_primary_container)
                        tvAdbTitle.setTextColor(c)
                        tvAdbStatus.setTextColor(c)
                        tvAdbTitle.text = "无线调试未连接"
                        btnStartPairing.text = "通知栏配对"
                    }
                }
            }
        }

        lifecycleScope.launch {
            CheckerController.state.collect { st ->
                btnStartStop.text = if (st.running) "停止检测" else "开始检测"
                tvRunStatus.text = if (st.paused) "已暂停 · ${st.statusText}" else st.statusText
                tvEtaBadge.text = if (st.running && st.etaText.isNotEmpty()) st.etaText else ""

                if (st.totalContactsCount > 0) {
                    progressCheck.visibility = View.VISIBLE
                    progressCheck.max = st.totalContactsCount
                    progressCheck.progress = st.totalCount.coerceIn(0, st.totalContactsCount)
                    val pct = ((minOf(st.totalCount, st.totalContactsCount) * 100.0) / st.totalContactsCount).toInt().coerceIn(0, 100)
                    tvStats.text = "${st.totalCount}/${st.totalContactsCount} ($pct%)  ·  正常 ${st.normalCount}  ·  单删 ${st.deletedCount}  ·  失败 ${st.errorCount}"
                } else {
                    progressCheck.visibility = View.GONE
                    tvStats.text = "已检测 ${st.totalCount} 人  ·  正常 ${st.normalCount}  ·  单删 ${st.deletedCount}  ·  失败 ${st.errorCount}"
                }

                tvDeletedHeader.text = "被单删好友 (${st.deletedCount})"
                tvDeletedList.text = if (st.deletedRecords.isEmpty()) {
                    "暂无记录"
                } else {
                    st.deletedRecords.joinToString("\n") { rec -> "• ${rec.friendId}" }
                }
            }
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
