package com.realcheck.wechat

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.realcheck.wechat.adb.AdbAuthStage
import com.realcheck.wechat.adb.AdbPairingService
import com.realcheck.wechat.checker.CheckRecord
import com.realcheck.wechat.checker.CheckerConfig
import com.realcheck.wechat.checker.CheckerController
import com.realcheck.wechat.service.CheckerForegroundService
import com.realcheck.wechat.update.AppUpdateChecker
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var cardAdbStatus: MaterialCardView
    private lateinit var viewAdbDot: View
    private lateinit var tvAdbTitle: TextView
    private lateinit var tvAdbStatus: TextView
    private lateinit var btnStartPairing: Button
    private lateinit var btnReconnectAdb: Button

    private lateinit var btnStartStop: Button
    private lateinit var btnClearHistory: Button
    private lateinit var tvEtaBadge: TextView
    private lateinit var tvRunStatus: TextView
    private lateinit var progressCheck: LinearProgressIndicator
    private lateinit var tvMetricTotal: TextView
    private lateinit var tvMetricNormal: TextView
    private lateinit var tvMetricDeleted: TextView
    private lateinit var tvMetricError: TextView

    private lateinit var tvDeletedHeader: TextView
    private lateinit var btnCopyDeletedNames: Button
    private lateinit var etSearchDeleted: EditText
    private lateinit var tvDeletedEmpty: TextView
    private lateinit var rvDeletedList: RecyclerView
    private lateinit var deletedAdapter: DeletedFriendAdapter

    private lateinit var rowToggleLogs: View
    private lateinit var tvToggleLogsHint: TextView
    private lateinit var tvLiveLogs: TextView

    private lateinit var tvVersion: TextView
    private lateinit var btnCheckUpdate: Button
    private lateinit var btnOpenGithub: Button

    private var pendingStartPairingAfterPerm = false
    private var isConnectingInFlight = false
    private var logsExpanded = false
    private var allDeletedRecords: List<CheckRecord> = emptyList()
    private var searchQuery: String = ""
    private var dotPulseAnimator: ObjectAnimator? = null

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

    override fun onStop() {
        super.onStop()
        stopDotPulse()
    }

    private fun bindViews() {
        cardAdbStatus = findViewById(R.id.cardAdbStatus)
        viewAdbDot = findViewById(R.id.viewAdbDot)
        tvAdbTitle = findViewById(R.id.tvAdbTitle)
        tvAdbStatus = findViewById(R.id.tvAdbStatus)
        btnStartPairing = findViewById(R.id.btnStartPairing)
        btnReconnectAdb = findViewById(R.id.btnReconnectAdb)

        btnStartStop = findViewById(R.id.btnStartStop)
        btnClearHistory = findViewById(R.id.btnClearHistory)
        tvEtaBadge = findViewById(R.id.tvEtaBadge)
        tvRunStatus = findViewById(R.id.tvRunStatus)
        progressCheck = findViewById(R.id.progressCheck)
        tvMetricTotal = findViewById(R.id.tvMetricTotal)
        tvMetricNormal = findViewById(R.id.tvMetricNormal)
        tvMetricDeleted = findViewById(R.id.tvMetricDeleted)
        tvMetricError = findViewById(R.id.tvMetricError)

        tvDeletedHeader = findViewById(R.id.tvDeletedHeader)
        btnCopyDeletedNames = findViewById(R.id.btnCopyDeletedNames)
        etSearchDeleted = findViewById(R.id.etSearchDeleted)
        tvDeletedEmpty = findViewById(R.id.tvDeletedEmpty)
        rvDeletedList = findViewById(R.id.rvDeletedList)

        deletedAdapter = DeletedFriendAdapter { rec ->
            copyToClipboard("好友名称", rec.displayName)
            toast("已复制：${rec.displayName}")
        }
        rvDeletedList.layoutManager = LinearLayoutManager(this)
        rvDeletedList.adapter = deletedAdapter

        rowToggleLogs = findViewById(R.id.rowToggleLogs)
        tvToggleLogsHint = findViewById(R.id.tvToggleLogsHint)
        tvLiveLogs = findViewById(R.id.tvLiveLogs)

        tvVersion = findViewById(R.id.tvVersion)
        btnCheckUpdate = findViewById(R.id.btnCheckUpdate)
        btnOpenGithub = findViewById(R.id.btnOpenGithub)
        tvVersion.text = "v${BuildConfig.VERSION_NAME}"
    }

    private fun setupListeners() {
        btnStartPairing.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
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

        btnReconnectAdb.setOnClickListener { v ->
            if (isConnectingInFlight) return@setOnClickListener
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            isConnectingInFlight = true
            btnReconnectAdb.isEnabled = false
            lifecycleScope.launch {
                try {
                    val (ok, msg) = CheckerController.adbClient.connectAuto(6000L)
                    toast(if (ok) "无线调试已连接" else msg)
                } finally {
                    isConnectingInFlight = false
                    btnReconnectAdb.isEnabled = true
                }
            }
        }

        btnStartStop.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            if (CheckerController.isRunning()) {
                val stopIntent = Intent(this, CheckerForegroundService::class.java).apply {
                    action = CheckerForegroundService.ACTION_STOP
                }
                startService(stopIntent)
                return@setOnClickListener
            }
            if (isConnectingInFlight) return@setOnClickListener

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }

            isConnectingInFlight = true
            btnStartStop.isEnabled = false
            lifecycleScope.launch {
                try {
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
                } finally {
                    isConnectingInFlight = false
                    btnStartStop.isEnabled = true
                }
            }
        }

        btnClearHistory.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            if (CheckerController.isRunning()) {
                toast("请先停止检测")
                return@setOnClickListener
            }
            if (CheckerController.state.value.totalCount == 0) {
                CheckerController.repo.clearAllHistory()
                toast("已清除记录")
                return@setOnClickListener
            }
            AlertDialog.Builder(this)
                .setTitle("清除全部检测记录？")
                .setMessage("将清空已保存的断点续检进度与被单删好友名单，此操作不可撤销。")
                .setPositiveButton("清除") { _, _ ->
                    CheckerController.repo.clearAllHistory()
                    toast("已清除记录")
                }
                .setNegativeButton("取消", null)
                .show()
        }

        btnCopyDeletedNames.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            val deleted = CheckerController.state.value.deletedRecords
            if (deleted.isEmpty()) {
                toast("暂无被单删好友")
                return@setOnClickListener
            }
            val names = deleted.joinToString("\n") { it.displayName }
            copyToClipboard("被单删好友名称", names)
            toast("已复制 ${deleted.size} 位好友名称")
        }

        etSearchDeleted.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString()?.trim().orEmpty()
                applyDeletedFilter()
            }
        })

        rowToggleLogs.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            logsExpanded = !logsExpanded
            tvLiveLogs.visibility = if (logsExpanded) View.VISIBLE else View.GONE
            tvToggleLogsHint.text = if (logsExpanded) "收起日志" else "展开日志"
        }

        val triggerUpdateCheck = View.OnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            if (!btnCheckUpdate.isEnabled) return@OnClickListener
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
        btnCheckUpdate.setOnClickListener(triggerUpdateCheck)
        tvVersion.setOnClickListener(triggerUpdateCheck)

        btnOpenGithub.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            openUrl(AppUpdateChecker.REPO_URL)
        }
    }

    private fun applyDeletedFilter() {
        val filtered = if (searchQuery.isEmpty()) {
            allDeletedRecords
        } else {
            val q = searchQuery.lowercase()
            allDeletedRecords.filter {
                it.displayName.lowercase().contains(q) || it.wechatId.lowercase().contains(q)
            }
        }
        deletedAdapter.submitList(filtered)
        val hasAny = allDeletedRecords.isNotEmpty()
        etSearchDeleted.visibility = if (hasAny) View.VISIBLE else View.GONE
        rvDeletedList.visibility = if (filtered.isNotEmpty()) View.VISIBLE else View.GONE
        tvDeletedEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        tvDeletedEmpty.text = if (!hasAny) "暂无被单删好友记录" else "无匹配搜索结果"
    }

    private fun startDotPulse() {
        if (dotPulseAnimator?.isRunning == true) return
        dotPulseAnimator = ObjectAnimator.ofFloat(viewAdbDot, View.ALPHA, 1f, 0.25f).apply {
            duration = 900L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            start()
        }
    }

    private fun stopDotPulse() {
        dotPulseAnimator?.cancel()
        dotPulseAnimator = null
        viewAdbDot.alpha = 1f
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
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
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    CheckerController.adbAuthStatus.collect { auth ->
                        tvAdbStatus.text = auth.message
                        when (auth.stage) {
                            AdbAuthStage.CONNECTED -> {
                                cardAdbStatus.setCardBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.rf_ok_container))
                                val c = ContextCompat.getColor(this@MainActivity, R.color.rf_ok_text)
                                tvAdbTitle.setTextColor(c)
                                tvAdbStatus.setTextColor(c)
                                viewAdbDot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this@MainActivity, R.color.rf_ok))
                                stopDotPulse()
                                tvAdbTitle.text = "无线调试已连接"
                                btnStartPairing.text = "重新配对"
                            }
                            AdbAuthStage.CONNECTING -> {
                                cardAdbStatus.setCardBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.rf_primary_container))
                                val c = ContextCompat.getColor(this@MainActivity, R.color.rf_on_primary_container)
                                tvAdbTitle.setTextColor(c)
                                tvAdbStatus.setTextColor(c)
                                viewAdbDot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this@MainActivity, R.color.rf_primary))
                                startDotPulse()
                                tvAdbTitle.text = "正在连接无线调试"
                                btnStartPairing.text = "通知栏配对"
                            }
                            AdbAuthStage.SEARCHING_PAIRING, AdbAuthStage.PAIRING_READY, AdbAuthStage.PAIRING_IN_PROGRESS -> {
                                cardAdbStatus.setCardBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.rf_warn_container))
                                val c = ContextCompat.getColor(this@MainActivity, R.color.rf_warn_text)
                                tvAdbTitle.setTextColor(c)
                                tvAdbStatus.setTextColor(c)
                                viewAdbDot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this@MainActivity, R.color.rf_warn))
                                startDotPulse()
                                tvAdbTitle.text = if (auth.stage == AdbAuthStage.PAIRING_READY) "已发现配对端口" else "等待无线调试配对"
                                btnStartPairing.text = "前往无线调试"
                            }
                            else -> {
                                cardAdbStatus.setCardBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.rf_primary_container))
                                val c = ContextCompat.getColor(this@MainActivity, R.color.rf_on_primary_container)
                                tvAdbTitle.setTextColor(c)
                                tvAdbStatus.setTextColor(c)
                                viewAdbDot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this@MainActivity, R.color.rf_text_tertiary))
                                stopDotPulse()
                                tvAdbTitle.text = "无线调试未连接"
                                btnStartPairing.text = "通知栏配对"
                            }
                        }
                    }
                }

                launch {
                    CheckerController.state.collect { st ->
                        btnStartStop.text = if (st.running) "停止检测" else "开始检测"
                        tvRunStatus.text = if (st.paused) "已暂停 · ${st.statusText}" else st.statusText

                        val showEta = st.running && st.etaText.isNotEmpty()
                        tvEtaBadge.visibility = if (showEta) View.VISIBLE else View.GONE
                        if (showEta) tvEtaBadge.text = st.etaText

                        if (st.totalContactsCount > 0) {
                            progressCheck.visibility = View.VISIBLE
                            progressCheck.max = st.totalContactsCount
                            progressCheck.setProgressCompat(st.totalCount.coerceIn(0, st.totalContactsCount), true)
                            val pct = ((minOf(st.totalCount, st.totalContactsCount) * 100.0) / st.totalContactsCount).toInt().coerceIn(0, 100)
                            tvMetricTotal.text = "${st.totalCount}/${st.totalContactsCount}"
                            if (!showEta && st.running) {
                                tvEtaBadge.visibility = View.VISIBLE
                                tvEtaBadge.text = "$pct%"
                            }
                        } else {
                            progressCheck.visibility = View.GONE
                            tvMetricTotal.text = st.totalCount.toString()
                        }

                        tvMetricNormal.text = st.normalCount.toString()
                        tvMetricDeleted.text = st.deletedCount.toString()
                        tvMetricError.text = st.errorCount.toString()

                        tvDeletedHeader.text = "被单删好友 (${st.deletedCount})"
                        allDeletedRecords = st.deletedRecords
                        applyDeletedFilter()

                        if (logsExpanded) {
                            tvLiveLogs.text = if (st.recentLogs.isEmpty()) "暂无日志" else st.recentLogs.takeLast(14).joinToString("\n")
                        }
                    }
                }
            }
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
