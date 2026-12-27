package com.realcheck.wechat.checker

import android.content.Context
import com.realcheck.wechat.adb.AdbAuthStatus
import com.realcheck.wechat.adb.LocalAdbClient
import com.realcheck.wechat.ocr.OnDeviceOcrEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

object CheckerController {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val runLock = Any()

    @Volatile
    private var initialized = false

    @Volatile
    private var checkpointLoaded = false

    lateinit var repo: ResultRepository
        private set

    lateinit var adbClient: LocalAdbClient
        private set

    private val ocrEngine = OnDeviceOcrEngine()

    @Volatile
    private var currentJob: Job? = null

    @Volatile
    private var activeEngine: WeChatFriendCheckerEngine? = null

    @Volatile
    var currentConfig: CheckerConfig = CheckerConfig()

    /** 轻量初始化：主线程零阻塞，断点异步加载。 */
    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val appCtx = context.applicationContext
            repo = ResultRepository(appCtx)
            adbClient = LocalAdbClient(appCtx)
            initialized = true
        }
        scope.launch {
            ensureCheckpointLoaded()
        }
    }

    private fun ensureCheckpointLoaded() {
        if (checkpointLoaded) return
        synchronized(this) {
            if (checkpointLoaded) return
            repo.loadCheckpoint()
            checkpointLoaded = true
        }
    }

    val state: StateFlow<RuntimeSnapshotState>
        get() = repo.state

    val adbAuthStatus: StateFlow<AdbAuthStatus>
        get() = adbClient.authStatus

    fun isRunning(): Boolean = currentJob?.isActive == true

    fun startCheck(
        config: CheckerConfig,
        onProgressNotify: (NotificationProgress) -> Unit,
        onFinished: () -> Unit
    ) {
        synchronized(runLock) {
            if (isRunning()) return
            currentConfig = config
            currentJob = scope.launch {
                if (config.resumeFromCheckpoint) {
                    repo.loadCheckpoint()
                    checkpointLoaded = true
                } else {
                    repo.clearAllHistory()
                    checkpointLoaded = true
                }
                repo.setRunning(true, "正在连接本机无线调试 ADB 并启动检测...")
                onProgressNotify(
                    NotificationProgress(
                        title = "真实好友 · 正在启动",
                        text = "正在连接本机无线调试 ADB...",
                        current = repo.state.value.totalCount,
                        total = repo.totalContactsCount
                    )
                )

                val engine = WeChatFriendCheckerEngine(
                    config = config,
                    shell = adbClient,
                    ocr = ocrEngine,
                    repo = repo,
                    onProgressNotify = onProgressNotify
                )
                activeEngine = engine
                try {
                    engine.run()
                    val s = repo.state.value
                    val totalStr = if (s.totalContactsCount > 0) "${s.totalCount}/${s.totalContactsCount}" else "${s.totalCount}"
                    val doneMsg = "检测完成：$totalStr 人（正常 ${s.normalCount}，单删 ${s.deletedCount}，失败 ${s.errorCount}）"
                    repo.log("INFO", doneMsg)
                    repo.setRunning(false, doneMsg)
                    onProgressNotify(
                        NotificationProgress(
                            title = "真实好友 · 检测完成",
                            text = doneMsg,
                            current = s.totalCount,
                            total = maxOf(s.totalContactsCount, s.totalCount)
                        )
                    )
                } catch (_: CancellationException) {
                    val msg = "已手动停止检测（结果与断点已保存）"
                    repo.log("WARN", msg)
                    repo.setRunning(false, msg)
                    onProgressNotify(
                        NotificationProgress(
                            title = "真实好友 · 已停止",
                            text = msg,
                            current = repo.state.value.totalCount,
                            total = repo.totalContactsCount
                        )
                    )
                } catch (t: Throwable) {
                    val msg = "检测中止：${t.message ?: t.javaClass.simpleName}"
                    repo.log("ERROR", "$msg\n${t.stackTraceToString()}")
                    repo.setRunning(false, msg)
                    onProgressNotify(
                        NotificationProgress(
                            title = "真实好友 · 检测中止",
                            text = msg,
                            current = repo.state.value.totalCount,
                            total = repo.totalContactsCount
                        )
                    )
                } finally {
                    repo.flush()
                    // 检测结束后立即释放 ML Kit Native OCR 模型内存（~60~120MB），闲置零常驻
                    ocrEngine.close()
                    activeEngine = null
                    onFinished()
                }
            }
        }
    }

    fun stopCheck() {
        activeEngine?.requestStop()
        currentJob?.cancel()
        repo.updateStatus("正在停止并保存结果...")
    }
}
