package com.realcheck.wechat.adb

import android.content.Context
import android.os.Build
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Security
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.concurrent.TimeUnit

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

        val now = System.currentTimeMillis()
        val notBefore = Date(now - 24L * 60 * 60 * 1000)
        val notAfter = Date(now + 30L * 365 * 24 * 60 * 60 * 1000)
        val subject = X500Name("CN=RealFriendChecker, O=RealCheck, C=CN")
        val serial = BigInteger(64, SecureRandom()).abs().max(BigInteger.ONE)

        val bcProvider = BouncyCastleProvider()
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(bcProvider)
        }
        val signer = JcaContentSignerBuilder("SHA256withRSA")
            .setProvider(bcProvider)
            .build(kp.private)
        val certHolder = JcaX509v3CertificateBuilder(
            subject,
            serial,
            notBefore,
            notAfter,
            subject,
            kp.public
        ).build(signer)
        val cert = JcaX509CertificateConverter()
            .setProvider(bcProvider)
            .getCertificate(certHolder)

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

            // 配对成功后自动通过 mDNS 连接无线调试服务
            val connRes = connectAuto(8000L)
            if (connRes.first) {
                Pair(true, "配对并连接成功！可以开始检测")
            } else {
                // 配对本身已成功，可能无线调试连接端口稍后广播
                val msg = "配对成功，正在等待无线调试连接就绪（${connRes.second}）"
                updateAuthStatus(AdbAuthStatus(stage = AdbAuthStage.DISCONNECTED, message = msg))
                Pair(true, msg)
            }
        }

    suspend fun connectAuto(timeoutMs: Long = 8000L): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        execMutex.withLock {
            updateAuthStatus(AdbAuthStatus(stage = AdbAuthStage.CONNECTING, message = "正在连接无线调试..."))
            if (isConnected()) {
                updateAuthStatus(AdbAuthStatus(stage = AdbAuthStage.CONNECTED, message = "已连接本机无线调试 ADB"))
                return@withContext Pair(true, "已连接本机无线调试 ADB")
            }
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

    private fun closePersistentShell() {
        runCatching { persistentShell?.close() }
        persistentShell = null
    }

    private fun getOrOpenPersistentShell(): AdbStream {
        val cur = persistentShell
        if (cur != null && !cur.isClosed) {
            return cur
        }
        closePersistentShell()
        val stream = manager.openStream("shell:")
        persistentShell = stream
        // 尽量关闭 PTY 回显（即使系统无 stty，下方起止哨兵拼接机制也完全免疫回显）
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
                // 持久 shell 或连接异常时关闭重建并重连一次
                closePersistentShell()
                runCatching { manager.disconnect() }
                val reconnected = runCatching { manager.autoConnect(appContext, 6000L) }.getOrDefault(false)
                if (!reconnected || !isConnected()) {
                    updateAuthStatus(AdbAuthStatus(stage = AdbAuthStage.DISCONNECTED, message = "本机 ADB 连接已断开，请重新开启无线调试并重连"))
                    throw firstErr
                }
                runInPersistentShell(command, timeoutMs)
            }
        }
    }

    /**
     * 通过持久化交互式 `shell:` 会话 + 起止哨兵（printf 拼接免疫 PTY 回显）执行命令：
     * 彻底规避 libadb-android 3.1.1 在单次 `shell:<cmd>` 收到 CLSE 时因 mPendingClose 引发的永久 wait 死锁。
     */
    private fun runInPersistentShell(command: String, timeoutMs: Long): String {
        val stream = getOrOpenPersistentShell()
        val nonce = java.util.UUID.randomUUID().toString().replace("-", "").take(10)
        val startMarker = "__WFC_S_${nonce}__"
        val endMarker = "__WFC_E_${nonce}__"

        // 使用 %s 拼接哨兵，使回显出来的原始命令字符串本身不包含完整哨兵
        val script = "printf '__WFC_S_%s__\\n' '$nonce'; ( $command ) 2>&1; printf '\\n__WFC_E_%s__\\n' '$nonce'\n"
        val out = stream.openOutputStream()
        out.write(script.toByteArray(Charsets.UTF_8))
        out.flush()

        val input = stream.openInputStream()
        val acc = StringBuilder()
        val buf = ByteArray(8192)
        val deadline = System.currentTimeMillis() + timeoutMs

        while (true) {
            if (System.currentTimeMillis() > deadline) {
                closePersistentShell()
                throw IOException("ADB 命令执行超时 (${timeoutMs}ms): $command")
            }
            val avail = runCatching { input.available() }.getOrDefault(0)
            if (avail > 0) {
                val n = input.read(buf, 0, minOf(buf.size, avail))
                if (n > 0) {
                    acc.append(String(buf, 0, n, Charsets.UTF_8))
                    val endIdx = acc.indexOf(endMarker)
                    if (endIdx != -1) {
                        val normalized = acc.substring(0, endIdx).replace("\r", "")
                        val startIdx = normalized.indexOf(startMarker)
                        return if (startIdx != -1) {
                            normalized.substring(startIdx + startMarker.length).trimStart('\n').trimEnd('\n')
                        } else {
                            normalized.trimEnd('\n')
                        }
                    }
                }
            } else {
                if (stream.isClosed) {
                    closePersistentShell()
                    throw IOException("ADB shell 会话意外关闭")
                }
                Thread.sleep(15L)
            }
        }
    }

    suspend fun checkEnvironment(wechatPackage: String = "com.tencent.mm"): Map<String, String> {
        ensureConnected()
        val model = exec("getprop ro.product.model").trim()
        val androidVer = exec("getprop ro.build.version.release").trim()
        val wmOut = exec("wm size")
        val matches = Regex("""(\d+)x(\d+)""").findAll(wmOut).toList()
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

        val pmPath = exec("pm path $wechatPackage").trim()
        if (pmPath.isBlank()) {
            throw IllegalStateException("设备上未检测到微信应用 ($wechatPackage)")
        }

        val miuiVer = exec("getprop ro.miui.ui.version.name").trim()
        val adbInput = if (miuiVer.isNotEmpty()) exec("getprop persist.security.adbinput").trim() else "1"

        return mapOf(
            "model" to model.ifEmpty { Build.MODEL },
            "android_version" to androidVer.ifEmpty { Build.VERSION.RELEASE },
            "resolution" to "${screenWidth}x${screenHeight}",
            "miui" to miuiVer,
            "adb_input" to adbInput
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
    }

    suspend fun tapRatio(rx: Float, ry: Float) {
        tap(pxX(rx), pxY(ry))
    }

    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int = 450) {
        exec("input swipe $x1 $y1 $x2 $y2 $durationMs")
    }

    suspend fun swipeRatio(rx1: Float, ry1: Float, rx2: Float, ry2: Float, durationMs: Int = 450) {
        swipe(pxX(rx1), pxY(ry1), pxX(rx2), pxY(ry2), durationMs)
    }

    suspend fun keyevent(code: Int) {
        exec("input keyevent $code")
    }

    suspend fun pressBack() {
        keyevent(4)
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
    }

    suspend fun getCurrentFocus(): String {
        val out = exec("dumpsys window | grep -E 'mCurrentFocus=|mFocusedApp=' | head -n 4")
        for (line in out.lineSequence()) {
            if ("mCurrentFocus=" in line || "mFocusedApp=" in line) {
                return line.trim()
            }
        }
        return ""
    }

    suspend fun isScreenAwake(): Boolean {
        val out = exec("dumpsys power | grep -m 2 'mWakefulness='")
        if ("mWakefulness=Asleep" in out || "mWakefulness=Dozing" in out) {
            return false
        }
        return true
    }

    /**
     * 检测用户是否下拉了系统通知栏或控制中心：
     * 1. 前台焦点窗口为 NotificationShade / ControlCenter / StatusBar / SystemUI；
     * 2. 或 NotificationShade 窗口处于 isOnScreen=true / isVisible=true 状态（适配小米澎湃 OS 与原生 Android）。
     */
    suspend fun isNotificationShadeExpanded(): Boolean {
        val out = runCatching {
            exec(
                "dumpsys window | grep 'mCurrentFocus='; echo '---SHADE---'; dumpsys window | grep -A 3 'WindowStateAnimator.*NotificationShade'",
                timeoutMs = 5000L
            )
        }.getOrDefault("")
        if (out.isBlank()) return false
        val parts = out.split("---SHADE---", limit = 2)
        val focusPart = parts.getOrElse(0) { "" }
        val shadePart = parts.getOrElse(1) { "" }

        for (line in focusPart.lineSequence()) {
            if ("mCurrentFocus=" in line) {
                if ("NotificationShade" in line || "ControlCenter" in line || "StatusBar" in line || "com.android.systemui" in line) {
                    return true
                }
            }
        }
        if ("isOnScreen=true" in shadePart || "isVisible=true" in shadePart) {
            return true
        }
        return false
    }

    suspend fun hasSecureWindowInFocus(): Pair<Boolean, String> {
        val focus = getCurrentFocus()
        if (focus.isNotEmpty()) {
            val match = Regex("""Window\{([0-9a-fA-F]+)\s""").find(focus)
            if (match != null) {
                val hash = match.groupValues[1]
                val chunk = exec("dumpsys window | grep -A 35 'Window{$hash'")
                if ("FLAG_SECURE" in chunk) {
                    return Pair(true, focus)
                }
            }
        }
        return Pair(false, focus)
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
}
