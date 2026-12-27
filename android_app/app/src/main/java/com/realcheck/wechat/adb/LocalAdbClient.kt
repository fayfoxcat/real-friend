package com.realcheck.wechat.adb

import android.content.Context
import android.os.Build
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

enum class AdbAuthStage {
    DISCONNECTED,
    CONNECTING,
    SEARCHING_PAIRING,
    PAIRING_READY,
    PAIRING_IN_PROGRESS,
    CONNECTED,
    ERROR
}

data class AdbAuthStatus(
    val stage: AdbAuthStage = AdbAuthStage.DISCONNECTED,
    val message: String = "未连接本机 ADB（请先通过通知栏输入无线调试配对码）",
    val pairingHost: String = "",
    val pairingPort: Int = -1
)

/** 单次轻量 dumpsys 复合快照，避免重复多次全量 dumpsys window。 */
data class WindowStateSnapshot(
    val currentFocus: String = "",
    val shadeExpanded: Boolean = false,
    val hasSecureFlag: Boolean = false,
    val capturedAtMs: Long = 0L
)

private class AppAdbConnectionManager(context: Context) : AbsAdbConnectionManager() {

    private val appContext = context.applicationContext
    private val keyFile = File(appContext.filesDir, "adb_client_key.pk8")
    private val certFile = File(appContext.filesDir, "adb_client_cert.der")

    private val cachedPrivateKey: PrivateKey
    private val cachedCertificate: Certificate

    init {
        api = Build.VERSION.SDK_INT
        setTimeout(12, TimeUnit.SECONDS)
        val (pk, cert) = loadOrCreateKeyPair()
        cachedPrivateKey = pk
        cachedCertificate = cert
    }

    override fun getPrivateKey(): PrivateKey = cachedPrivateKey

    override fun getCertificate(): Certificate = cachedCertificate

    override fun getDeviceName(): String = "RealFriendChecker"

    private fun loadOrCreateKeyPair(): Pair<PrivateKey, Certificate> {
        if (keyFile.exists() && certFile.exists()) {
            val loaded = runCatching {
                val keySpec = PKCS8EncodedKeySpec(keyFile.readBytes())
                val pk = KeyFactory.getInstance("RSA").generatePrivate(keySpec)
                val cf = CertificateFactory.getInstance("X.509")
                val cert = certFile.inputStream().use { cf.generateCertificate(it) }
                Pair(pk, cert)
            }.getOrNull()
            if (loaded != null) return loaded
        }

        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048, SecureRandom())
        val kp = kpg.generateKeyPair()
        val cert = SelfSignedX509Generator.generate(kp)

        keyFile.writeBytes(kp.private.encoded)
        certFile.writeBytes(cert.encoded)
        return Pair(kp.private, cert)
    }
}

class LocalAdbClient(context: Context) {

    private val appContext = context.applicationContext
    private val manager by lazy { AppAdbConnectionManager(appContext) }
    private val execMutex = Mutex()

    @Volatile
    private var persistentShell: AdbStream? = null

    @Volatile
    private var cachedWindowState: WindowStateSnapshot? = null

    private val _authStatus = MutableStateFlow(AdbAuthStatus())
    val authStatus: StateFlow<AdbAuthStatus> = _authStatus.asStateFlow()

    var screenWidth: Int = 1080
        private set
    var screenHeight: Int = 2400
        private set
    var captureWidth: Int = 1080
        private set
    var captureHeight: Int = 2400
        private set

    fun updateAuthStatus(status: AdbAuthStatus) {
        _authStatus.value = status
    }

    fun isConnected(): Boolean = runCatching { manager.isConnected }.getOrDefault(false)

    fun invalidateWindowCache() {
        cachedWindowState = null
    }

    suspend fun pairAndConnect(host: String, port: Int, pairingCode: String): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            val cleanCode = pairingCode.filter { it.isDigit() }
            if (cleanCode.length != 6) {
                return@withContext Pair(false, "配对码必须为 6 位数字")
            }
            updateAuthStatus(
                AdbAuthStatus(
                    stage = AdbAuthStage.PAIRING_IN_PROGRESS,
                    message = "正在配对本机无线调试 ($host:$port)...",
                    pairingHost = host,
                    pairingPort = port
                )
            )
            val hostsToTry = linkedSetOf<String>().apply {
                if (host.isNotBlank()) add(host)
                add("127.0.0.1")
            }
            var paired = false
            var lastErr = ""
            for (h in hostsToTry) {
                val res = runCatching { manager.pair(h, port, cleanCode) }
                if (res.getOrDefault(false)) {
                    paired = true
                    break
                } else {
                    lastErr = res.exceptionOrNull()?.message ?: "配对码错误或端口已失效"
                }
            }
            if (!paired) {
                val errMsg = "配对失败：$lastErr"
                updateAuthStatus(
                    AdbAuthStatus(
                        stage = AdbAuthStage.PAIRING_READY,
                        message = errMsg,
                        pairingHost = host,
                        pairingPort = port
                    )
                )
                return@withContext Pair(false, errMsg)
            }

            val connRes = connectAuto(8000L)
            if (connRes.first) {
                Pair(true, "配对并连接成功！可以开始检测")
            } else {
                val msg = "配对成功，正在等待无线调试连接就绪（${connRes.second}）"
                updateAuthStatus(AdbAuthStatus(stage = AdbAuthStage.DISCONNECTED, message = msg))
                Pair(true, msg)
            }
        }

    suspend fun connectAuto(timeoutMs: Long = 8000L): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        execMutex.withLock {
            if (isConnected()) {
                updateAuthStatus(AdbAuthStatus(stage = AdbAuthStage.CONNECTED, message = "已连接本机无线调试 ADB"))
                return@withContext Pair(true, "已连接本机无线调试 ADB")
            }
            updateAuthStatus(AdbAuthStatus(stage = AdbAuthStage.CONNECTING, message = "正在连接无线调试..."))
            return@withContext try {
                val ok = manager.autoConnect(appContext, timeoutMs)
                if (ok && isConnected()) {
                    updateAuthStatus(AdbAuthStatus(stage = AdbAuthStage.CONNECTED, message = "已连接本机无线调试 ADB"))
                    Pair(true, "已连接本机无线调试 ADB")
                } else {
                    val msg = "未发现无线调试连接端口，请确认已开启「无线调试」并完成配对"
                    updateAuthStatus(AdbAuthStatus(stage = AdbAuthStage.DISCONNECTED, message = msg))
                    Pair(false, msg)
                }
            } catch (t: Throwable) {
                val msg = "连接本机 ADB 失败：${t.message ?: t.javaClass.simpleName}"
                updateAuthStatus(AdbAuthStatus(stage = AdbAuthStage.ERROR, message = msg))
                Pair(false, msg)
            }
        }
    }

    suspend fun ensureConnected(timeoutMs: Long = 8000L) {
        if (isConnected()) return
        val (ok, msg) = connectAuto(timeoutMs)
        if (!ok) {
            throw IllegalStateException(msg)
        }
    }

    fun closePersistentShell() {
        runCatching { persistentShell?.close() }
        persistentShell = null
        cachedWindowState = null
    }

    private fun getOrOpenPersistentShell(): AdbStream {
        val cur = persistentShell
        if (cur != null && !cur.isClosed) {
            return cur
        }
        closePersistentShell()
        val stream = manager.openStream("shell:")
        persistentShell = stream
        runCatching {
            val out = stream.openOutputStream()
            out.write("stty -echo 2>/dev/null\n".toByteArray(Charsets.UTF_8))
            out.flush()
        }
        return stream
    }

    suspend fun exec(command: String, timeoutMs: Long = 15000L): String = withContext(Dispatchers.IO) {
        ensureConnected()
        execMutex.withLock {
            try {
                runInPersistentShell(command, timeoutMs)
            } catch (firstErr: Throwable) {
                coroutineContext.ensureActive()
                closePersistentShell()
                runCatching { manager.disconnect() }
                val reconnected = runCatching { manager.autoConnect(appContext, 6000L) }.getOrDefault(false)
                if (!reconnected || !isConnected()) {
                    updateAuthStatus(
                        AdbAuthStatus(
                            stage = AdbAuthStage.DISCONNECTED,
                            message = "本机 ADB 连接已断开，请重新开启无线调试并重连"
                        )
                    )
                    throw firstErr
                }
                runInPersistentShell(command, timeoutMs)
            }
        }
    }

    /**
     * 通过持久化交互式 `shell:` 会话 + 字节级起止哨兵执行命令：
     * - 规避 libadb-android 3.1.1 单次 `shell:<cmd>` 的 mPendingClose 死锁；
     * - 使用 ShellOutputFramer 字节累积，彻底修复多字节 UTF-8 分片乱码；
     * - 使用可取消协程退避（2ms -> 4ms -> 8ms），停止检测立即响应，不再阻塞 IO 线程。
     */
    private suspend fun runInPersistentShell(command: String, timeoutMs: Long): String {
        val stream = getOrOpenPersistentShell()
        val nonce = UUID.randomUUID().toString().replace("-", "").take(10)
        val framer = ShellOutputFramer(nonce)

        val script = "printf '__WFC_S_%s__\\n' '$nonce'; ( $command ) 2>&1; printf '\\n__WFC_E_%s__\\n' '$nonce'\n"
        val out = stream.openOutputStream()
        out.write(script.toByteArray(Charsets.UTF_8))
        out.flush()

        val input = stream.openInputStream()
        val buf = ByteArray(8192)
        val deadline = System.currentTimeMillis() + timeoutMs
        var backoffMs = 2L

        while (true) {
            coroutineContext.ensureActive()
            if (System.currentTimeMillis() > deadline) {
                closePersistentShell()
                throw IOException("ADB 命令执行超时 (${timeoutMs}ms): $command")
            }
            val avail = runCatching { input.available() }.getOrDefault(0)
            if (avail > 0) {
                val n = input.read(buf, 0, minOf(buf.size, avail))
                if (n > 0) {
                    backoffMs = 2L
                    val extracted = framer.appendAndTryExtract(buf, n)
                    if (extracted != null) return extracted
                }
            } else {
                if (stream.isClosed) {
                    closePersistentShell()
                    throw IOException("ADB shell 会话意外关闭")
                }
                delay(backoffMs)
                if (backoffMs < 10L) backoffMs = minOf(10L, backoffMs * 2)
            }
        }
    }

    suspend fun checkEnvironment(wechatPackage: String = "com.tencent.mm"): Map<String, String> {
        ensureConnected()
        // 单次复合 shell 命令读取全部设备环境属性，将 5 次往返合并为 1 次
        val out = exec(
            "printf 'MODEL=%s\\nVER=%s\\nMIUI=%s\\nADBIN=%s\\nPM=%s\\nWM=' " +
                "\"\$(getprop ro.product.model)\" " +
                "\"\$(getprop ro.build.version.release)\" " +
                "\"\$(getprop ro.miui.ui.version.name)\" " +
                "\"\$(getprop persist.security.adbinput)\" " +
                "\"\$(pm path $wechatPackage | head -n 1)\"; " +
                "wm size"
        )
        var model = ""
        var androidVer = ""
        var miuiVer = ""
        var adbInput = ""
        var pmPath = ""
        for (line in out.lineSequence()) {
            when {
                line.startsWith("MODEL=") -> model = line.removePrefix("MODEL=").trim()
                line.startsWith("VER=") -> androidVer = line.removePrefix("VER=").trim()
                line.startsWith("MIUI=") -> miuiVer = line.removePrefix("MIUI=").trim()
                line.startsWith("ADBIN=") -> adbInput = line.removePrefix("ADBIN=").trim()
                line.startsWith("PM=") -> pmPath = line.removePrefix("PM=").trim()
            }
        }
        val matches = Regex("""(\d+)x(\d+)""").findAll(out).toList()
        if (matches.isNotEmpty()) {
            val last = matches.last()
            screenWidth = last.groupValues[1].toInt()
            screenHeight = last.groupValues[2].toInt()
        } else {
            val dm = appContext.resources.displayMetrics
            screenWidth = dm.widthPixels
            screenHeight = dm.heightPixels
        }
        captureWidth = screenWidth
        captureHeight = screenHeight

        if (pmPath.isBlank()) {
            throw IllegalStateException("设备上未检测到微信应用 ($wechatPackage)")
        }

        return mapOf(
            "model" to model.ifEmpty { Build.MODEL },
            "android_version" to androidVer.ifEmpty { Build.VERSION.RELEASE },
            "resolution" to "${screenWidth}x${screenHeight}",
            "miui" to miuiVer,
            "adb_input" to if (miuiVer.isNotEmpty()) adbInput else "1"
        )
    }

    fun syncCaptureSize(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            captureWidth = width
            captureHeight = height
            if (screenWidth <= 0 || screenHeight <= 0) {
                screenWidth = width
                screenHeight = height
            }
        }
    }

    fun pxX(ratio: Float): Int = (screenWidth * ratio).toInt().coerceIn(0, maxOf(0, screenWidth - 1))

    fun pxY(ratio: Float): Int = (screenHeight * ratio).toInt().coerceIn(0, maxOf(0, screenHeight - 1))

    fun mapCapturePoint(x: Int, y: Int): Pair<Int, Int> {
        val cw = if (captureWidth > 0) captureWidth else screenWidth
        val ch = if (captureHeight > 0) captureHeight else screenHeight
        if (cw == screenWidth && ch == screenHeight) return Pair(x, y)
        val mx = ((x.toDouble() / cw.toDouble()) * screenWidth).toInt().coerceIn(0, maxOf(0, screenWidth - 1))
        val my = ((y.toDouble() / ch.toDouble()) * screenHeight).toInt().coerceIn(0, maxOf(0, screenHeight - 1))
        return Pair(mx, my)
    }

    suspend fun tap(x: Int, y: Int) {
        exec("input tap $x $y")
        invalidateWindowCache()
    }

    suspend fun tapRatio(rx: Float, ry: Float) {
        tap(pxX(rx), pxY(ry))
    }

    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int = 450) {
        exec("input swipe $x1 $y1 $x2 $y2 $durationMs")
        invalidateWindowCache()
    }

    suspend fun swipeRatio(rx1: Float, ry1: Float, rx2: Float, ry2: Float, durationMs: Int = 450) {
        swipe(pxX(rx1), pxY(ry1), pxX(rx2), pxY(ry2), durationMs)
    }

    suspend fun keyevent(code: Int) {
        exec("input keyevent $code")
        invalidateWindowCache()
    }

    suspend fun pressBack() {
        keyevent(4)
    }

    /** 在单次 ADB Shell 往返内按指定间隔连发多次返回键，大幅压缩多层级页面回退耗时。 */
    suspend fun pressBackBatch(count: Int, intervalMs: Long = 180L) {
        if (count <= 0) return
        if (count == 1) {
            pressBack()
            return
        }
        val sleepSec = "%.2f".format(intervalMs / 1000.0)
        val cmd = (1..count).joinToString("; ") { idx ->
            if (idx < count) "input keyevent 4; sleep $sleepSec" else "input keyevent 4"
        }
        exec(cmd)
        invalidateWindowCache()
    }

    suspend fun inputText(text: String) {
        val safe = text.filter { it.isDigit() || it == '.' }
        if (safe.isNotEmpty()) {
            exec("input text $safe")
        }
    }

    suspend fun launchWeChat(wechatPackage: String = "com.tencent.mm") {
        val out = exec("am start -n $wechatPackage/.ui.LauncherUI")
        if ("Error" in out || "Exception" in out) {
            exec("monkey -p $wechatPackage -c android.intent.category.LAUNCHER 1")
        }
        invalidateWindowCache()
    }

    /**
     * 单次轻量命令获取窗口焦点、通知栏展开状态与 FLAG_SECURE（替代原先 2~4 遍全量 dumpsys window），
     * 并支持 TTL 缓存消除同一帧操作期间的重复查询。
     */
    suspend fun queryWindowState(maxAgeMs: Long = 0L, includeSecureCheck: Boolean = false): WindowStateSnapshot {
        val now = System.currentTimeMillis()
        val cached = cachedWindowState
        if (!includeSecureCheck && maxAgeMs > 0L && cached != null && (now - cached.capturedAtMs) <= maxAgeMs) {
            return cached
        }

        // 单遍扫描 dumpsys window displays / windows：聚焦窗口 + NotificationShade 可见性 + 可选 FLAG_SECURE
        val cmd = if (includeSecureCheck) {
            "dumpsys window | awk '" +
                "/mCurrentFocus=|mFocusedApp=/{print \"F:\" \$0} " +
                "/WindowStateAnimator.*NotificationShade/{s=4} s>0{print \"S:\" \$0; s--} " +
                "/FLAG_SECURE/{print \"SEC:\" \$0}'"
        } else {
            "dumpsys window | awk '" +
                "/mCurrentFocus=|mFocusedApp=/{print \"F:\" \$0} " +
                "/WindowStateAnimator.*NotificationShade/{s=4} s>0{print \"S:\" \$0; s--}'"
        }
        val out = runCatching { exec(cmd, timeoutMs = 5000L) }.getOrDefault("")
        val parsed = parseWindowStateOutput(out, now)
        cachedWindowState = parsed
        return parsed
    }

    suspend fun getCurrentFocus(): String = queryWindowState(maxAgeMs = 0L).currentFocus

    suspend fun isScreenAwake(): Boolean {
        val out = exec("dumpsys power | grep -m 2 'mWakefulness='")
        return "mWakefulness=Asleep" !in out && "mWakefulness=Dozing" !in out
    }

    suspend fun isNotificationShadeExpanded(useCache: Boolean = true): Boolean {
        val snap = queryWindowState(maxAgeMs = if (useCache) 320L else 0L)
        return snap.shadeExpanded
    }

    suspend fun hasSecureWindowInFocus(): Pair<Boolean, String> {
        val snap = queryWindowState(maxAgeMs = 0L, includeSecureCheck = true)
        return Pair(snap.hasSecureFlag, snap.currentFocus)
    }

    fun getTempCaptureFile(): File {
        val base = appContext.externalCacheDir ?: appContext.cacheDir
        base.mkdirs()
        return File(base, "wfc_screen.png")
    }

    suspend fun captureScreenFile(): File? = withContext(Dispatchers.IO) {
        ensureConnected()
        val file = getTempCaptureFile()
        if (file.exists()) file.delete()

        val safePath = file.absolutePath.replace("'", "'\\''")
        exec("screencap -p '$safePath' && chmod 644 '$safePath'", timeoutMs = 10000L)
        if (file.exists() && file.length() > 16) file else null
    }

    companion object {
        internal fun parseWindowStateOutput(output: String, nowMs: Long = System.currentTimeMillis()): WindowStateSnapshot {
            if (output.isBlank()) return WindowStateSnapshot(capturedAtMs = nowMs)
            var currentFocus = ""
            var focusedApp = ""
            var shadeExpanded = false
            var hasSecure = false
            for (line in output.lineSequence()) {
                when {
                    line.startsWith("F:") -> {
                        val content = line.removePrefix("F:").trim()
                        if ("mCurrentFocus=" in content && currentFocus.isEmpty()) {
                            currentFocus = content
                        } else if ("mFocusedApp=" in content && focusedApp.isEmpty()) {
                            focusedApp = content
                        }
                        if ("mCurrentFocus=" in content && (
                                "NotificationShade" in content ||
                                    "ControlCenter" in content ||
                                    "StatusBar" in content ||
                                    "com.android.systemui" in content
                                )
                        ) {
                            shadeExpanded = true
                        }
                    }
                    line.startsWith("S:") -> {
                        if ("isOnScreen=true" in line || "isVisible=true" in line) {
                            shadeExpanded = true
                        }
                    }
                    line.startsWith("SEC:") -> {
                        if ("FLAG_SECURE" in line) {
                            hasSecure = true
                        }
                    }
                }
            }
            return WindowStateSnapshot(
                currentFocus = currentFocus.ifEmpty { focusedApp },
                shadeExpanded = shadeExpanded,
                hasSecureFlag = hasSecure,
                capturedAtMs = nowMs
            )
        }
    }
}
