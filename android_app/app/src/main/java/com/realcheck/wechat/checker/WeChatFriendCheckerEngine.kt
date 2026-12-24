package com.realcheck.wechat.checker

import com.realcheck.wechat.adb.LocalAdbClient
import com.realcheck.wechat.ocr.OnDeviceOcrEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.random.Random

class WeChatFriendCheckerEngine(
    private val config: CheckerConfig,
    private val shell: LocalAdbClient,
    private val ocr: OnDeviceOcrEngine,
    private val repo: ResultRepository,
    private val onProgressNotify: (NotificationProgress) -> Unit = {}
) {
    private val contactsFooterRegex = Regex("""(\d+)\s*[个位個]\s*(朋友|好友|联系人|聯繫人)""")
    private val sectionHeaderRegex = Regex("""^[A-Z#↑☆]$""")

    /**
     * 规范化 ML Kit 中文 OCR 输出：
     * 1. 将 ML Kit 偶发识别出的繁体字统一转为简体（如 發消息->发消息、轉賬->转账、通訊錄->通讯录、微信號->微信号）；
     * 2. 去除按钮左侧图标误识别出的噪声前缀（如 ○发消息、口发消息、|佩佩 等）。
     */
    private fun toSimplified(raw: String): String {
        if (raw.isEmpty()) return raw
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            sb.append(
                when (ch) {
                    '發' -> '发'
                    '轉' -> '转'
                    '賬', '帳' -> '账'
                    '訊' -> '讯'
                    '錄' -> '录'
                    '號' -> '号'
                    '標' -> '标'
                    '籤' -> '签'
                    '權' -> '权'
                    '眾' -> '众'
                    '務' -> '务'
                    '業' -> '业'
                    '聯' -> '联'
                    '繫' -> '系'
                    '確' -> '确'
                    '認' -> '认'
                    '關' -> '关'
                    '閉' -> '闭'
                    '輸' -> '输'
                    '碼' -> '码'
                    '紋' -> '纹'
                    '對' -> '对'
                    '開' -> '开'
                    '啟' -> '启'
                    '實' -> '实'
                    '證' -> '证'
                    '異' -> '异'
                    '風' -> '风'
                    '險' -> '险'
                    '語' -> '语'
                    '視' -> '视'
                    '頻' -> '频'
                    '請' -> '请'
                    '話' -> '话'
                    '說' -> '说'
                    '額' -> '额'
                    '個' -> '个'
                    '備' -> '备'
                    '註' -> '注'
                    '與' -> '与'
                    '僅' -> '仅'
                    '進' -> '进'
                    '還' -> '还'
                    '無' -> '无'
                    '戶' -> '户'
                    '體' -> '体'
                    '檢' -> '检'
                    else -> ch
                }
            )
        }
        return sb.toString()
    }

    private fun normalizeUiLabel(raw: String): String {
        return toSimplified(raw)
            .replace(" ", "")
            .trim('○', '〇', '口', '□', '◇', '•', '·', '|', '｜', '丨', '「', '」', '[', ']')
    }

    private fun cleanContactName(raw: String): String {
        return raw.trim().trimStart('|', '｜', '丨', '[', ']', '•', '·').trim()
    }

    /** 统一姓名去重键：繁转简 + 去首尾噪点 + 去空白 + 小写，防止 ML Kit 翻页前后繁简/空格抖动导致重复执行。 */
    private fun normalizeNameKey(raw: String): String {
        return toSimplified(cleanContactName(raw)).replace(" ", "").lowercase()
    }

    private fun isNameAlreadyProcessed(displayName: String): Boolean {
        val norm = normalizeNameKey(displayName)
        return displayName in repo.processedDisplayNames || norm in repo.processedDisplayNames
    }

    private fun markNameProcessed(displayName: String) {
        repo.processedDisplayNames.add(displayName)
        repo.processedDisplayNames.add(normalizeNameKey(displayName))
    }

    private fun isSimilarName(a: String, b: String): Boolean {
        val na = normalizeNameKey(a)
        val nb = normalizeNameKey(b)
        if (na == nb) return true
        if (na.length >= 2 && nb.length >= 2 && na.length == nb.length) {
            var diff = 0
            for (i in na.indices) if (na[i] != nb[i]) diff++
            if (diff <= 1) return true
        }
        return false
    }

    @Volatile
    private var stopRequested = false

    private var cachedPlusRatio: Pair<Float, Float>? = null

    private fun capW(): Int = if (shell.captureWidth > 0) shell.captureWidth else shell.screenWidth
    private fun capH(): Int = if (shell.captureHeight > 0) shell.captureHeight else shell.screenHeight

    fun requestStop() {
        stopRequested = true
    }

    private suspend fun checkNotStopped() {
        if (stopRequested || !coroutineContext.isActive) {
            throw CancellationException("用户已请求停止检测")
        }
    }

    private var lastActiveNotifyText: String = "正在运行检测..."
    private var activeCheckStartMs: Long = 0L
    private var totalPausedMs: Long = 0L
    private var checkedInSession: Int = 0

    private fun computeEtaText(): String {
        val total = repo.totalContactsCount
        if (total <= 0) return ""
        val current = repo.state.value.totalCount
        val remaining = maxOf(0, total - current)
        if (remaining == 0) return "即将完成"

        val avgSec = if (checkedInSession >= 1 && activeCheckStartMs > 0L) {
            val activeMs = maxOf(1000L, System.currentTimeMillis() - activeCheckStartMs - totalPausedMs)
            ((activeMs / 1000.0) / checkedInSession).coerceIn(4.0, 45.0)
        } else {
            // 首位好友完成前按实测均值 14s/人预估
            14.0
        }
        val etaSec = (remaining * avgSec).toLong().coerceAtLeast(1L)
        return formatDurationSec(etaSec)
    }

    private fun formatDurationSec(totalSec: Long): String {
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return when {
            h > 0 -> "剩余约 ${h}小时${m}分"
            m > 0 -> "剩余约 ${m}分${s}秒"
            else -> "剩余约 ${s}秒"
        }
    }

    private fun buildProgressNotification(detailText: String, paused: Boolean = false): NotificationProgress {
        val st = repo.state.value
        val total = repo.totalContactsCount
        val current = st.totalCount
        val eta = computeEtaText()
        if (!paused) {
            repo.setEtaText(eta)
        }
        val etaSuffix = if (eta.isNotEmpty() && !paused) " · $eta" else ""
        val title = if (total > 0) {
            val pct = ((minOf(current, total) * 100.0) / total).toInt().coerceIn(0, 100)
            if (paused) "真实好友 · 已暂停 $current/$total ($pct%)"
            else "真实好友 · $current/$total ($pct%)$etaSuffix"
        } else {
            if (paused) "真实好友 · 已暂停 (已检 $current 人)"
            else "真实好友 · 已检 $current 人"
        }
        return NotificationProgress(
            title = title,
            text = detailText,
            current = current,
            total = total,
            paused = paused,
            etaText = eta
        )
    }

    private fun notifyProgress(detailText: String, paused: Boolean = false) {
        if (!paused) lastActiveNotifyText = detailText
        onProgressNotify(buildProgressNotification(detailText, paused))
    }

    /**
     * 检测用户是否下拉了通知栏：
     * - 下拉通知栏时立即自动暂停，不执行任何点击/滑动/OCR，并在通知栏显示「已暂停」及当前进度；
     * - 收起通知栏后自动恢复继续检测，返回暂停耗时（毫秒），供等待循环自动顺延超时时间。
     */
    private suspend fun waitIfNotificationShadeExpanded(): Long {
        checkNotStopped()
        if (!shell.isNotificationShadeExpanded()) return 0L

        val pausedAt = System.currentTimeMillis()
        val st = repo.state.value
        val eta = computeEtaText()
        val etaPart = if (eta.isNotEmpty()) " · $eta" else ""
        val pauseDetail = "已暂停（正常 ${st.normalCount} · 单删 ${st.deletedCount}$etaPart），收起通知栏自动继续"
        repo.log("INFO", "检测到下拉通知栏，暂停检测...")
        repo.setPaused(true, pauseDetail)
        notifyProgress(pauseDetail, paused = true)

        while (shell.isNotificationShadeExpanded()) {
            checkNotStopped()
            delay(400L)
        }
        delay(350L) // 等待通知栏收起动画完成
        val elapsed = System.currentTimeMillis() - pausedAt
        totalPausedMs += elapsed
        repo.log("INFO", "通知栏已收起（暂停 ${elapsed / 1000.0}s），自动恢复检测。")
        repo.setPaused(false, lastActiveNotifyText)
        notifyProgress(lastActiveNotifyText, paused = false)
        return elapsed
    }

    private suspend fun capture(cropYRatio: Pair<Float, Float>? = null, respectShadePause: Boolean = true): ScreenSnapshot {
        checkNotStopped()
        if (respectShadePause) {
            waitIfNotificationShadeExpanded()
        }
        val file = shell.captureScreenFile()
        val snap = ocr.analyzeScreenFile(file, cropYRatio)
        shell.syncCaptureSize(snap.width, snap.height)
        return snap
    }

    private suspend fun dumpElements(cropYRatio: Pair<Float, Float>? = null): List<UiElement> =
        capture(cropYRatio).elements

    private fun findExact(
        elements: List<UiElement>,
        texts: Collection<String>,
        minY: Int = 0,
        maxY: Int = capH()
    ): UiElement? {
        val normSet = texts.map { normalizeUiLabel(it) }.toSet()
        return elements.lastOrNull { el ->
            el.centerY in minY..maxY && normalizeUiLabel(el.text) in normSet
        }
    }

    private fun findContains(
        elements: List<UiElement>,
        keywords: Collection<String>,
        minY: Int = 0,
        maxY: Int = capH()
    ): Pair<UiElement, String>? {
        for (kw in keywords) {
            if (kw.isEmpty()) continue
            val normKw = normalizeUiLabel(kw)
            for (el in elements) {
                if (el.centerY in minY..maxY) {
                    val normEl = normalizeUiLabel(el.text)
                    if (normKw in normEl) {
                        return Pair(el, kw)
                    }
                }
            }
        }
        return null
    }

    /** 查找详情页居中的「发消息」按钮（兼容图标前缀、繁体「發消息」、以及下方「音视频通话」锚点反推）。 */
    private fun findSendMessageButton(elements: List<UiElement>): UiElement? {
        val w = capW()
        val h = capH()
        val minX = (w * 0.18f).toInt()
        val maxX = (w * 0.82f).toInt()
        val minY = (h * 0.22f).toInt()
        val maxY = (h * 0.92f).toInt()

        // 1. 直接命中「发消息」
        val direct = elements.lastOrNull { el ->
            val norm = normalizeUiLabel(el.text)
            "发消息" in norm && norm.length <= 6 && el.centerX in minX..maxX && el.centerY in minY..maxY
        }
        if (direct != null) return direct

        // 2. 容错命中仅识别出「消息」且居中短文本（如「发」与气泡图标重叠导致漏字）
        val partial = elements.lastOrNull { el ->
            val norm = normalizeUiLabel(el.text)
            ("消息" in norm || "发消" in norm) &&
                "免打扰" !in norm &&
                "通知" !in norm &&
                norm.length <= 5 &&
                el.centerX in minX..maxX &&
                el.centerY in minY..maxY
        }
        if (partial != null) return partial

        // 3. 锚点反推：真实好友详情页「音视频通话」正上方紧邻的一行固定为「发消息」（间距约 0.056 * 屏高）
        val callBtn = elements.lastOrNull { el ->
            val norm = normalizeUiLabel(el.text)
            ("音视频通话" in norm || "视频通话" in norm) &&
                norm.length <= 7 &&
                el.centerX in minX..maxX &&
                el.centerY in (h * 0.28f).toInt()..maxY
        }
        if (callBtn != null) {
            val estY = (callBtn.centerY - (h * 0.056f).toInt()).coerceIn(minY, maxY)
            val halfW = (w * 0.15f).toInt()
            val halfH = (h * 0.015f).toInt()
            return UiElement(
                text = "发消息(由音视频通话位置推导)",
                bounds = android.graphics.Rect(w / 2 - halfW, estY - halfH, w / 2 + halfW, estY + halfH)
            )
        }
        return null
    }

    /** 查找转账入口或确认「转账」按钮（排除「转账金额」「转账给」「添加转账说明」等标题文案）。 */
    private fun findTransferButton(elements: List<UiElement>, minY: Int, maxY: Int = capH()): UiElement? {
        val exact = findExact(elements, listOf("转账"), minY = minY, maxY = maxY)
        if (exact != null) return exact
        return elements.lastOrNull { el ->
            val norm = normalizeUiLabel(el.text)
            el.centerY in minY..maxY &&
                "转账" in norm &&
                norm.length <= 4 &&
                "金额" !in norm &&
                "说明" !in norm &&
                "给" !in norm &&
                "记录" !in norm
        }
    }

    private fun collectDialogMultilineText(elements: List<UiElement>, anchor: UiElement): String {
        val cw = capW()
        val ch = capH()
        val parts = mutableListOf(Pair(anchor.bounds.top, anchor.text))
        val anchorCx = anchor.centerX
        var curBottom = anchor.bounds.bottom
        val topSlack = maxOf(2, (ch * 0.004f).toInt())
        val maxGap = (ch * 0.035f).toInt()
        val maxDx = (cw * 0.35f).toInt()
        val sorted = elements
            .filter { it !== anchor && it.text.isNotEmpty() && it.bounds.top >= anchor.bounds.top - topSlack }
            .sortedBy { it.bounds.top }
        for (el in sorted) {
            if (el.text in config.dialogDismissTexts) continue
            val gap = el.bounds.top - curBottom
            if (gap in 0..maxGap && abs(el.centerX - anchorCx) <= maxDx) {
                parts.add(Pair(el.bounds.top, el.text))
                curBottom = maxOf(curBottom, el.bounds.bottom)
            }
        }
        parts.sortBy { it.first }
        return parts.joinToString("") { it.second }
    }

    private suspend fun waitIfIncomingCall(elements: List<UiElement>): Boolean {
        val hit = findContains(elements, config.incomingCallKeywords) ?: return false
        repo.log("WARN", "检测到微信通话打断（${hit.first.text}），暂停检测并等待通话结束...")
        notifyProgress("检测到微信来电，已暂停等待通话结束", paused = true)
        val deadline = System.currentTimeMillis() + (config.incomingCallWaitTimeoutSec * 1000).toLong()
        while (System.currentTimeMillis() < deadline) {
            checkNotStopped()
            delay(1500L)
            val cur = dumpElements()
            if (findContains(cur, config.incomingCallKeywords) == null) {
                repo.log("INFO", "微信来电界面已结束，恢复检测。")
                notifyProgress(lastActiveNotifyText, paused = false)
                return true
            }
        }
        throw IllegalStateException("等待微信来电界面结束超时 (${config.incomingCallWaitTimeoutSec.toInt()}s)")
    }

    private suspend fun tapElement(el: UiElement, delayMs: Long = config.actionDelayMs) {
        waitIfNotificationShadeExpanded()
        val (tx, ty) = shell.mapCapturePoint(el.centerX, el.centerY)
        shell.tap(tx, ty)
        delay(delayMs)
    }

    private suspend fun safeTapRatio(rx: Float, ry: Float, delayMs: Long = config.actionDelayMs) {
        waitIfNotificationShadeExpanded()
        shell.tapRatio(rx, ry)
        delay(delayMs)
    }

    private suspend fun safeSwipeRatio(rx1: Float, ry1: Float, rx2: Float, ry2: Float, durationMs: Int, afterDelayMs: Long = 450L) {
        waitIfNotificationShadeExpanded()
        shell.swipeRatio(rx1, ry1, rx2, ry2, durationMs)
        delay(afterDelayMs)
    }

    private fun isOnMainScreen(elements: List<UiElement>): Boolean {
        val bottomMinY = (capH() * 0.80f).toInt()
        val tabs = listOf("微信", "通讯录", "发现", "我")
        var count = 0
        for (t in tabs) {
            if (findExact(elements, listOf(t), minY = bottomMinY) != null) count++
        }
        return count >= 3
    }

    private fun isOnContactsTab(elements: List<UiElement>): Boolean {
        if (!isOnMainScreen(elements)) return false
        val topMaxY = (capH() * 0.18f).toInt()
        return findExact(elements, listOf("通讯录"), minY = 0, maxY = topMaxY) != null
    }

    /**
     * 绝对安全退出支付密码界面：
     * 不触碰任何数字键盘或确认支付按钮，仅发送系统返回键或点弹窗上方关闭按钮。
     */
    private suspend fun dismissPasswordModalSafely(initialSnapshot: ScreenSnapshot? = null) {
        repo.log("INFO", "检测到密码/支付验证界面，立即安全取消转账（不输入密码）...")
        if (initialSnapshot != null && initialSnapshot.isSecureOrBlack) {
            repeat(3) {
                shell.pressBack()
                delay(450L)
                val file = shell.captureScreenFile()
                if (!ocr.isFileSecureOrBlack(file)) return
            }
            return
        }
        repeat(4) { idx ->
            val snap = if (idx == 0 && initialSnapshot != null) initialSnapshot else capture()
            val hasPwd = findContains(snap.elements, config.passwordKeywords) != null
            if (!hasPwd && !snap.isSecureOrBlack) return
            if (snap.isSecureOrBlack) {
                shell.pressBack()
                delay(450L)
            } else {
                val closeBtn = findExact(
                    snap.elements,
                    config.passwordCancelLabels,
                    minY = 0,
                    maxY = (capH() * 0.65f).toInt()
                )
                if (closeBtn != null) {
                    tapElement(closeBtn, 400L)
                } else {
                    shell.pressBack()
                    delay(450L)
                }
            }
        }
    }

    private suspend fun dismissAlertDialog(elements: List<UiElement>) {
        if (findContains(elements, config.passwordKeywords) != null) {
            dismissPasswordModalSafely()
            return
        }
        val btn = findExact(elements, config.dialogDismissTexts)
        if (btn != null) {
            tapElement(btn, 450L)
        } else {
            shell.pressBack()
            delay(450L)
        }
    }

    private suspend fun ensureWeChatForeground() {
        val focus = shell.getCurrentFocus()
        if (config.wechatPackage !in focus) {
            repo.log("INFO", "微信不在前台（当前: ${focus.ifEmpty { "未知" }}），拉起微信...")
            shell.launchWeChat(config.wechatPackage)
            delay(1800L)
        }
    }

    private suspend fun recoverToContacts(maxBackSteps: Int = 8): List<UiElement> {
        ensureWeChatForeground()

        // 阶段 1：非 LauncherUI 时先用轻量 dumpsys 快速返回，不跑全屏 OCR
        for (i in 1..5) {
            checkNotStopped()
            waitIfNotificationShadeExpanded()
            val focus = shell.getCurrentFocus()
            if (config.wechatPackage !in focus) {
                ensureWeChatForeground()
                break
            }
            if ("LauncherUI" in focus) break
            shell.pressBack()
            delay(380L)
        }

        // 阶段 2：在 LauncherUI 内确认进入「通讯录」Tab
        for (step in 1..maxBackSteps) {
            checkNotStopped()
            waitIfNotificationShadeExpanded()
            val focus = shell.getCurrentFocus()
            if (config.wechatPackage !in focus) {
                ensureWeChatForeground()
            }
            val snap = capture()
            val elements = snap.elements

            if (waitIfIncomingCall(elements)) continue

            if (snap.isSecureOrBlack || findContains(elements, config.passwordKeywords) != null) {
                dismissPasswordModalSafely(snap)
                continue
            }

            if (isOnMainScreen(elements)) {
                var cur = elements
                if (!isOnContactsTab(cur)) {
                    val bottomMinY = (capH() * 0.80f).toInt()
                    val tab = findExact(cur, listOf("通讯录"), minY = bottomMinY)
                    if (tab != null) {
                        tapElement(tab, 450L)
                        cur = dumpElements()
                    }
                }
                if (isOnContactsTab(cur)) return cur
            }

            if (findContains(elements, config.deletedKeywords) != null ||
                findContains(elements, config.abnormalKeywords) != null
            ) {
                dismissAlertDialog(elements)
                continue
            }

            shell.pressBack()
            delay(450L)
        }
        throw IllegalStateException("多次返回后仍无法回到微信「通讯录」界面")
    }

    private fun extractContactsTotalFromElements(elements: List<UiElement>): Int {
        for (el in elements) {
            val match = contactsFooterRegex.find(toSimplified(el.text.trim()))
            if (match != null) {
                val count = match.groupValues[1].toIntOrNull() ?: 0
                if (count > 0) return count
            }
        }
        return 0
    }

    /**
     * 首次检测时快速滑到通讯录底部读取联系人总数（用于通知栏精准显示 已检/总数 与百分比进度条）。
     */
    private suspend fun probeTotalContactsCount() {
        val msg = "首次检测：正在滑到底部读取联系人总数..."
        repo.log("INFO", msg)
        repo.updateStatus(msg)
        notifyProgress(msg)

        // 先检查当前屏是否已直接可见底部人数统计（好友较少时）
        val firstEls = dumpElements(Pair(0.45f, 0.96f))
        var total = extractContactsTotalFromElements(firstEls)
        if (total > 0) {
            repo.setTotalContactsCount(total)
            repo.log("INFO", "已读取通讯录联系人总数: $total 人")
            notifyProgress("已读取联系人总数：$total 人，准备从顶部开始检测")
            return
        }

        // 极速直达底部：点击右侧字母索引栏底部的 `#`（约 x=0.965, y=0.82），再快速上滑数次确保见底
        safeTapRatio(0.965f, 0.82f, 450L)
        for (attempt in 1..10) {
            checkNotStopped()
            val els = dumpElements(Pair(0.45f, 0.96f))
            total = extractContactsTotalFromElements(els)
            if (total > 0) {
                repo.setTotalContactsCount(total)
                repo.log("INFO", "已读取通讯录联系人总数: $total 人（第 $attempt 次探测）")
                notifyProgress("已读取联系人总数：$total 人，正在返回通讯录顶部...")
                return
            }
            // 快速大步上滑冲到底部
            safeSwipeRatio(0.5f, 0.82f, 0.5f, 0.18f, 200, 380L)
        }
        repo.log("WARN", "未能识别通讯录底部联系人总数，将直接从顶部开始检测。")
    }

    private suspend fun scrollContactsToTop() {
        repo.log("INFO", "将通讯录快速滚动至顶部...")
        // 优先点击右侧索引栏顶部 `↑`（约 x=0.965, y=0.27）极速回顶
        safeTapRatio(0.965f, 0.27f, 450L)
        repeat(15) {
            val els = dumpElements(Pair(0.08f, 0.50f))
            if (findExact(els, listOf("新的朋友")) != null) return
            safeSwipeRatio(0.5f, 0.22f, 0.5f, 0.86f, 200, 360L)
        }
    }

    private fun isTopActionLabel(txt: String): Boolean {
        val norm = normalizeUiLabel(txt)
        if (txt in config.skipNames || norm in config.skipNames) return true
        return config.topActionKeywords.any { it.isNotEmpty() && normalizeUiLabel(it) in norm }
    }

    private fun extractVisibleContacts(elements: List<UiElement>): Pair<List<Pair<String, UiElement>>, Boolean> {
        val w = capW()
        val h = capH()
        // 按当前屏幕识别到的顶部标题栏和底部导航 Tab 动态推导可视边界，兼容任意分辨率、长宽比与导航栏高度
        val mainTabs = setOf("微信", "通讯录", "发现", "我")
        val topTitle = findExact(elements, listOf("通讯录"), minY = 0, maxY = (h * 0.18f).toInt())
        val bottomTabs = elements.filter { normalizeUiLabel(it.text) in mainTabs && it.centerY >= (h * 0.80f).toInt() }

        val topBound = if (topTitle != null) {
            maxOf((h * 0.09f).toInt(), topTitle.bounds.bottom + (h * 0.012f).toInt())
        } else {
            (h * 0.115f).toInt()
        }
        val bottomBound: Int
        val footerMaxY: Int
        if (bottomTabs.isNotEmpty()) {
            val tabTop = bottomTabs.minOf { it.bounds.top }
            bottomBound = minOf((h * 0.91f).toInt(), tabTop - (h * 0.075f).toInt())
            footerMaxY = minOf((h * 0.95f).toInt(), tabTop - (h * 0.03f).toInt())
        } else {
            bottomBound = (h * 0.89f).toInt()
            footerMaxY = (h * 0.93f).toInt()
        }
        val rightIndexBarX = (w * 0.88f).toInt()
        val sectionHeaderMaxLeft = (w * 0.10f).toInt()
        val nameColMinLeft = (w * 0.10f).toInt()
        val nameColMaxLeft = (w * 0.38f).toInt()

        var reachedBottom = false
        val inView = mutableListOf<UiElement>()
        for (el in elements) {
            val txt = el.text.trim()
            if (txt.isEmpty()) continue
            val cy = el.centerY
            if (contactsFooterRegex.matches(toSimplified(txt)) && cy in topBound..footerMaxY) {
                reachedBottom = true
                continue
            }
            if (cy !in topBound..bottomBound) continue
            if (el.bounds.left >= rightIndexBarX) continue
            inView.add(el)
        }
        inView.sortWith(compareBy<UiElement> { it.centerY }.thenBy { it.bounds.left })

        val hasTopActionRows = inView.any { isTopActionLabel(it.text.trim()) && it.bounds.left >= nameColMinLeft }
        var inNonFriendSection = hasTopActionRows
        val candidates = mutableListOf<Pair<String, UiElement>>()
        var lastFriend: UiElement? = null

        for (el in inView) {
            val rawTxt = el.text.trim()
            val txt = cleanContactName(rawTxt)
            val normTxt = normalizeUiLabel(txt)
            val left = el.bounds.left
            val cy = el.centerY

            if (left < sectionHeaderMaxLeft) {
                if (normTxt == "星标朋友" || sectionHeaderRegex.matches(normTxt)) {
                    inNonFriendSection = false
                    lastFriend = null
                    continue
                }
                if ("企业" in normTxt) {
                    inNonFriendSection = true
                    lastFriend = null
                    continue
                }
                continue
            }

            if (inNonFriendSection) continue
            if (txt.isEmpty() || txt in config.skipNames || normTxt in config.skipNames) continue
            if (left !in nameColMinLeft..nameColMaxLeft) continue
            if (el.height < (h * 0.012f).toInt()) continue

            val prev = lastFriend
            if (prev != null) {
                val vGap = el.bounds.top - prev.bounds.bottom
                val dy = cy - prev.centerY
                if (vGap < (h * 0.018f).toInt() || dy < (h * 0.042f).toInt()) {
                    continue
                }
            }

            candidates.add(Pair(txt, el))
            lastFriend = el
        }
        return Pair(candidates, reachedBottom)
    }

    private fun extractProfileIdentity(fallbackName: String, elements: List<UiElement>): FriendIdentity {
        var wechatId = ""
        var nickname = ""
        for (i in elements.indices) {
            val el = elements[i]
            val t = toSimplified(el.text)
            if ("微信号" in t) {
                val after = t.split(Regex("""微信号[：:\s]*"""), limit = 2).lastOrNull()?.trim().orEmpty()
                if (after.isNotEmpty() && after != t) {
                    wechatId = after.replace(" ", "")
                } else if (i + 1 < elements.size) {
                    val nxt = elements[i + 1]
                    if (abs(nxt.centerY - el.centerY) < (capH() * 0.018f).toInt()) {
                        wechatId = nxt.text.trim().replace(" ", "")
                    }
                }
            } else if (t.startsWith("WeChat ID", ignoreCase = true)) {
                wechatId = t.split(Regex("""WeChat ID[：:\s]*""", RegexOption.IGNORE_CASE), limit = 2)
                    .lastOrNull()?.trim().orEmpty().replace(" ", "")
            } else if (t.startsWith("昵称：") || t.startsWith("昵称:")) {
                nickname = t.split(Regex("""昵称[：:\s]*"""), limit = 2).lastOrNull()?.trim().orEmpty()
            }
        }
        return FriendIdentity(displayName = fallbackName, wechatId = wechatId, nickname = nickname)
    }

    private suspend fun <T> waitForCondition(
        desc: String,
        timeoutSec: Double = config.stepTimeoutSec,
        cropYRatio: Pair<Float, Float>? = null,
        predicate: (List<UiElement>) -> T?
    ): T {
        var deadline = System.currentTimeMillis() + (timeoutSec * 1000).toLong()
        while (System.currentTimeMillis() < deadline) {
            checkNotStopped()
            val pausedMs = waitIfNotificationShadeExpanded()
            if (pausedMs > 0L) {
                deadline += pausedMs
                continue
            }
            val els = dumpElements(cropYRatio)
            if (waitIfIncomingCall(els)) {
                deadline = System.currentTimeMillis() + (timeoutSec * 1000).toLong()
                continue
            }
            val res = predicate(els)
            if (res != null) return res
            delay(config.pollIntervalMs)
        }
        throw IllegalStateException("等待「$desc」超时 (${"%.1f".format(timeoutSec)}s)")
    }

    private suspend fun openChatPlusPanel(): List<UiElement> {
        val panelMinY = (capH() * 0.50f).toInt()
        val ratios = buildList {
            cachedPlusRatio?.let { add(it) }
            config.chatPlusButtonRatios.forEach { if (it !in this) add(it) }
        }
        for ((rx, ry) in ratios) {
            safeTapRatio(rx, ry, 550L)
            val els = dumpElements(Pair(0.50f, 0.98f))
            if (findContains(els, config.chatPanelAnchorTexts, minY = panelMinY) != null) {
                cachedPlusRatio = Pair(rx, ry)
                return els
            }
        }
        throw IllegalStateException("在聊天界面未能打开右下角「+」更多功能面板")
    }

    private suspend fun openTransferFromChat(): Pair<Pair<CheckStatus, String>?, List<UiElement>> {
        var els = openChatPlusPanel()
        val panelMinY = (capH() * 0.50f).toInt()
        var transferEl: UiElement? = null
        for (page in 0..1) {
            if (page > 0) els = dumpElements(Pair(0.50f, 0.98f))
            transferEl = findTransferButton(els, minY = panelMinY)
            if (transferEl != null) break
            if (page == 0) {
                shell.swipeRatio(0.82f, 0.78f, 0.18f, 0.78f, 280)
                delay(450L)
            }
        }
        if (transferEl == null) {
            return Pair(Pair(CheckStatus.SKIPPED, "聊天扩展面板未找到「转账」入口（可能为企业微信/特殊账号）"), emptyList())
        }

        val tapY = maxOf(panelMinY, transferEl.centerY - (capH() * 0.025f).toInt())
        val (tx, ty) = shell.mapCapturePoint(transferEl.centerX, tapY)
        shell.tap(tx, ty)
        delay(650L)

        val (state, text, pageEls) = waitForCondition("转账页面或提示弹窗") { cur ->
            val del = findContains(cur, config.deletedKeywords)
            if (del != null) return@waitForCondition Triple("DELETED", collectDialogMultilineText(cur, del.first), cur)
            val abn = findContains(cur, config.abnormalKeywords)
            if (abn != null) return@waitForCondition Triple("ABNORMAL", collectDialogMultilineText(cur, abn.first), cur)
            if (findContains(cur, config.transferPageKeywords) != null) {
                return@waitForCondition Triple("TRANSFER_PAGE", "", cur)
            }
            null
        }
        return when (state) {
            "DELETED" -> {
                dismissAlertDialog(pageEls)
                Pair(Pair(CheckStatus.DELETED, "进入转账时弹出单删提示: $text"), emptyList())
            }
            "ABNORMAL" -> {
                dismissAlertDialog(pageEls)
                Pair(Pair(CheckStatus.ABNORMAL, "进入转账时弹出异常提示: $text"), emptyList())
            }
            else -> Pair(null, pageEls)
        }
    }

    private suspend fun inputTransferAmountAndSubmit(transferElements: List<UiElement>) {
        if (findContains(transferElements, config.passwordKeywords) != null) {
            throw IllegalStateException("尚未输入金额但已处于支付密码界面，中止以确保安全")
        }

        val amount = config.validateAmount()
        val yenNode = transferElements.firstOrNull {
            (it.text == "¥" || it.text == "￥") && it.centerY < (capH() * 0.55f).toInt()
        }
        if (yenNode != null) {
            val (tx, ty) = shell.mapCapturePoint(yenNode.centerX + (capW() * 0.12f).toInt(), yenNode.centerY)
            shell.tap(tx, ty)
            delay(250L)
        }
        shell.inputText(amount)
        delay(300L)

        var submitBtn = findTransferButton(transferElements, minY = (capH() * 0.45f).toInt())
            ?: findTransferButton(transferElements, minY = (capH() * 0.22f).toInt())

        if (submitBtn == null) {
            val fresh = dumpElements(Pair(0.45f, 0.98f))
            submitBtn = findTransferButton(fresh, minY = (capH() * 0.45f).toInt())
        }
        if (submitBtn == null) {
            throw IllegalStateException("在转账页面未找到「转账」确认按钮")
        }
        tapElement(submitBtn, 650L)
    }

    private suspend fun waitAndJudgeTransferResult(): Pair<CheckStatus, String> {
        var deadline = System.currentTimeMillis() + (config.resultWaitTimeoutSec * 1000).toLong()
        var lastTexts = emptyList<String>()

        while (System.currentTimeMillis() < deadline) {
            checkNotStopped()
            // 先不暂停检查一次截屏，确保若已弹出支付密码框时永远优先安全取消，绝不让密码框悬停
            val snap = capture(respectShadePause = false)
            val elements = snap.elements
            lastTexts = elements.map { it.text }.take(12)

            // 保护性支付密码弹窗防截屏（纯黑画面 + 亮屏 + 焦点仍在微信） -> 立即判定未被删除并取消
            if (snap.isSecureOrBlack) {
                val awake = shell.isScreenAwake()
                val (isSec, focus) = shell.hasSecureWindowInFocus()
                if (awake && (isSec || config.wechatPackage in focus)) {
                    val winDesc = if ("UIPageFragmentActivity" in focus || isSec) "支付安全窗口" else "微信受保护窗口"
                    val evidence = "已到达受保护的支付密码界面（$winDesc，${snap.captureNote.ifEmpty { "FLAG_SECURE" }}），已立即取消转账"
                    dismissPasswordModalSafely(snap)
                    return Pair(CheckStatus.NORMAL, evidence)
                }
            }

            // 若未进入密码框且用户此刻下拉了通知栏，则暂停等待收起并顺延超时
            val pausedMs = waitIfNotificationShadeExpanded()
            if (pausedMs > 0L) {
                deadline += pausedMs
                continue
            }

            if (waitIfIncomingCall(elements)) {
                deadline = System.currentTimeMillis() + (config.resultWaitTimeoutSec * 1000).toLong()
                continue
            }

            // 1. 优先判定单删提示（拼接完整多行文案）
            val hitDel = findContains(elements, config.deletedKeywords)
            if (hitDel != null) {
                val fullMsg = collectDialogMultilineText(elements, hitDel.first)
                val evidence = "命中关键词「${hitDel.second}」，完整提示: $fullMsg"
                dismissAlertDialog(elements)
                return Pair(CheckStatus.DELETED, evidence)
            }

            // 2. 判定关系异常/拉黑/风险
            val hitAbn = findContains(elements, config.abnormalKeywords)
            if (hitAbn != null) {
                val fullMsg = collectDialogMultilineText(elements, hitAbn.first)
                val evidence = "命中异常关键词「${hitAbn.second}」，完整提示: $fullMsg"
                dismissAlertDialog(elements)
                return Pair(CheckStatus.ABNORMAL, evidence)
            }

            // 3. 明文密码/指纹支付界面 -> 未被删除，立即安全取消
            val hitPwd = findContains(elements, config.passwordKeywords)
            if (hitPwd != null) {
                val evidence = "已到达输入密码步骤（命中「${hitPwd.second}」，文本: ${hitPwd.first.text}），已立即取消转账"
                dismissPasswordModalSafely(snap)
                return Pair(CheckStatus.NORMAL, evidence)
            }

            delay(config.pollIntervalMs)
        }

        throw IllegalStateException("点击转账后在 ${config.resultWaitTimeoutSec}s 内未识别到密码输入或非好友提示，可见文本: $lastTexts")
    }

    private suspend fun checkSingleFriendOnce(
        displayName: String,
        rowElement: UiElement
    ): Triple<FriendIdentity, CheckStatus, String> {
        // 点进好友主页等待 profileLoadDelayMs（默认 1.2s），等朋友圈缩略图异步加载完后再识别「发消息」坐标
        tapElement(rowElement, config.profileLoadDelayMs)

        val (pageKind, profileEls) = waitForCondition("好友「$displayName」详情页") { els ->
            if (findSendMessageButton(els) != null) return@waitForCondition Pair("PROFILE", els)
            if (findContains(els, listOf("微信号", "WeChat ID", "添加到通讯录", "音视频通话", "备注和标签")) != null) {
                return@waitForCondition Pair("PROFILE", els)
            }
            if (findContains(els, listOf("未设置标签的朋友", "朋友权限", "发起群聊", "搜索公众号", "添加朋友")) != null) {
                return@waitForCondition Pair("NOT_PROFILE", els)
            }
            null
        }
        if (pageKind == "NOT_PROFILE") {
            return Triple(FriendIdentity(displayName), CheckStatus.SKIPPED, "点击后进入非好友详情页（系统操作行）")
        }

        val identity = extractProfileIdentity(displayName, profileEls)
        if (identity.wechatId.isNotEmpty() && "wxid:${identity.wechatId.lowercase()}" in repo.processedKeys) {
            return Triple(identity, CheckStatus.SKIPPED, "断点中已存在该好友记录，跳过重复检测")
        }
        if (identity.uniqueKey in repo.processedKeys) {
            return Triple(identity, CheckStatus.SKIPPED, "断点中已存在该好友记录，跳过重复检测")
        }

        // 若全屏 OCR 未扫清浅蓝色的「发消息」按钮，再对中下半屏做一次高分辨率局部裁剪 OCR 重扫（防止 ML Kit 压缩长图漏字）
        var sendMsgBtn = findSendMessageButton(profileEls)
        if (sendMsgBtn == null) {
            val croppedEls = dumpElements(Pair(0.32f, 0.92f))
            sendMsgBtn = findSendMessageButton(croppedEls)
        }
        if (sendMsgBtn == null) {
            val preview = profileEls.map { it.text }.take(15)
            repo.log("WARN", "好友 [$displayName] 详情页未找到「发消息」与「音视频通话」，当前识别文本: $preview")
            return Triple(identity, CheckStatus.SKIPPED, "详情页无「发消息」按钮（可能为本人或特殊账号）")
        }

        tapElement(sendMsgBtn, 550L)

        val (earlyRes, transferEls) = openTransferFromChat()
        if (earlyRes != null) {
            return Triple(identity, earlyRes.first, earlyRes.second)
        }

        inputTransferAmountAndSubmit(transferEls)
        val (status, evidence) = waitAndJudgeTransferResult()
        return Triple(identity, status, evidence)
    }

    private suspend fun checkFriendWithRetry(
        displayName: String,
        initialRowEl: UiElement
    ): Pair<CheckRecord, List<UiElement>?> {
        val totalAttempts = 1 + maxOf(0, config.maxRetries)
        var lastError = ""
        var finalIdentity = FriendIdentity(displayName)
        var latestContactsEls: List<UiElement>? = null

        for (attempt in 1..totalAttempts) {
            try {
                val st = repo.state.value
                val statusMsg = "正在检测: $displayName | 正常 ${st.normalCount} | 单删 ${st.deletedCount}"
                repo.log("INFO", "开始检测好友 [$displayName]（第 $attempt/$totalAttempts 次尝试）")
                repo.updateStatus(statusMsg)
                notifyProgress(statusMsg)

                val rowEl = if (attempt == 1) {
                    initialRowEl
                } else {
                    val els = latestContactsEls ?: dumpElements()
                    val (visible, _) = extractVisibleContacts(els)
                    visible.firstOrNull { it.first == displayName }?.second
                        ?: throw IllegalStateException("重试时在通讯录当前页未重新定位到好友「$displayName」")
                }

                val (identity, status, evidence) = checkSingleFriendOnce(displayName, rowEl)
                finalIdentity = identity
                latestContactsEls = recoverToContacts()

                val rec = CheckRecord(
                    friendId = identity.friendId,
                    displayName = identity.displayName,
                    wechatId = identity.wechatId,
                    status = status.label,
                    evidence = evidence,
                    checkedAt = repo.nowStr(),
                    attempts = attempt
                )
                repo.log("INFO", "检测完成 -> 好友: ${rec.friendId} | 状态: ${rec.status} | 依据: ${rec.evidence}")
                return Pair(rec, latestContactsEls)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                lastError = "${t.javaClass.simpleName}: ${t.message}"
                repo.log("WARN", "检测好友 [$displayName] 第 $attempt/$totalAttempts 次失败: $lastError")
                latestContactsEls = runCatching { recoverToContacts() }.getOrNull()
                if (attempt < totalAttempts) {
                    delay(config.retryDelayMs)
                }
            }
        }

        val failed = CheckRecord(
            friendId = finalIdentity.friendId,
            displayName = finalIdentity.displayName,
            wechatId = finalIdentity.wechatId,
            status = CheckStatus.ERROR.label,
            evidence = "连续 $totalAttempts 次检测均失败",
            checkedAt = repo.nowStr(),
            attempts = totalAttempts,
            errorDetail = lastError
        )
        repo.log("ERROR", "好友 [${failed.friendId}] 最终检测失败: $lastError")
        return Pair(failed, latestContactsEls)
    }

    suspend fun run() {
        val amount = config.validateAmount()
        repo.updateStatus("正在检查设备分辨率与微信环境...")
        val env = shell.checkEnvironment(config.wechatPackage)
        repo.setDeviceInfo(env)
        repo.log(
            "INFO",
            "设备就绪: model=${env["model"]}, Android=${env["android_version"]}, 分辨率=${env["resolution"]}, 金额=$amount, 主页等待=${config.profileLoadDelayMs}ms"
        )
        if (env["miui"]?.isNotEmpty() == true && env["adb_input"] != "1") {
            repo.log("WARN", "检测到小米/澎湃 OS 且 persist.security.adbinput=${env["adb_input"]}，若点击无效请开启「USB 调试（安全设置）」")
        }

        repo.updateStatus("正在拉起微信并进入通讯录...")
        notifyProgress("正在拉起微信并进入通讯录...")
        var cachedContactsEls: List<UiElement>? = recoverToContacts()

        // 首次检测（尚未读取过联系人总数）：先极速滑到底部读取联系人总数，再回到顶部开始检测
        if (repo.totalContactsCount <= 0) {
            probeTotalContactsCount()
            scrollContactsToTop()
            cachedContactsEls = null
        } else if (config.scrollToTopOnStart) {
            repo.updateStatus("正在将微信通讯录滑回顶部...")
            scrollContactsToTop()
            cachedContactsEls = null
        }

        var checkedThisRun = 0
        var unchangedScrolls = 0
        var prevSignature = emptyList<String>()
        var prevPageNames = emptyList<String>()
        activeCheckStartMs = System.currentTimeMillis()
        totalPausedMs = 0L
        checkedInSession = 0

        for (pageIdx in 1..config.maxScrollPages) {
            checkNotStopped()
            var elements = cachedContactsEls ?: dumpElements()
            cachedContactsEls = null
            if (!isOnContactsTab(elements)) {
                elements = recoverToContacts()
            }

            val (visibleContacts, reachedBottom) = extractVisibleContacts(elements)
            val signature = visibleContacts.map { normalizeNameKey(it.first) }
            repo.log("INFO", "通讯录第 $pageIdx 页扫描: 可见真实好友 ${visibleContacts.size} 人，见到底部统计=$reachedBottom")

            // 翻页重叠区水位线去重：
            // 若本页前半段与上一页刚扫过的好友重叠，找到最后一个命中上一页的名字索引，其上方全部视为已扫重叠区直接跳过，
            // 彻底杜绝个别重叠好友因 1 字 OCR 抖动（如 佳/住、繁/简）被重复点进去执行！
            var startIndex = 0
            if (prevPageNames.isNotEmpty()) {
                var lastOverlapIdx = -1
                for (idx in visibleContacts.indices) {
                    val curName = visibleContacts[idx].first
                    if (prevPageNames.any { isSimilarName(curName, it) }) {
                        lastOverlapIdx = idx
                    }
                }
                if (lastOverlapIdx >= 0) {
                    startIndex = lastOverlapIdx + 1
                    if (startIndex < visibleContacts.size) {
                        repo.log("INFO", "第 $pageIdx 页重叠水位线跳过前 $startIndex 人（从 [${visibleContacts[startIndex].first}] 继续）")
                    } else {
                        repo.log("INFO", "第 $pageIdx 页全部 ${visibleContacts.size} 人均与上一页重叠，直接跳过。")
                    }
                }
            }

            var visibleMap = visibleContacts.associate { it.first to it.second }

            for (idx in startIndex until visibleContacts.size) {
                val displayName = visibleContacts[idx].first
                checkNotStopped()
                waitIfNotificationShadeExpanded()
                if (config.maxFriends > 0 && checkedThisRun >= config.maxFriends) {
                    repo.log("INFO", "已达到本次最大检测人数限制 (${config.maxFriends})，停止遍历。")
                    return
                }
                if (isNameAlreadyProcessed(displayName)) continue

                if (cachedContactsEls != null) {
                    val (freshVisible, _) = extractVisibleContacts(cachedContactsEls)
                    visibleMap = freshVisible.associate { it.first to it.second }
                    cachedContactsEls = null
                }

                val rowEl = visibleMap[displayName]
                    ?: visibleMap.entries.firstOrNull { isSimilarName(it.key, displayName) }?.value
                    ?: continue
                val (record, nextContactsEls) = checkFriendWithRetry(displayName, rowEl)
                cachedContactsEls = nextContactsEls

                val identity = FriendIdentity(record.displayName, record.wechatId.lowercase())
                if (!(record.status == CheckStatus.SKIPPED.label && "断点中已存在" in record.evidence)) {
                    repo.addRecord(identity, record)
                    markNameProcessed(displayName)
                    checkedThisRun++
                    checkedInSession++
                    val stAfter = repo.state.value
                    notifyProgress("已完成: ${record.displayName}（${record.status}）| 正常 ${stAfter.normalCount} · 单删 ${stAfter.deletedCount}")
                } else {
                    markNameProcessed(displayName)
                }

                if (config.maxFriends == 0 || checkedThisRun < config.maxFriends) {
                    val waitMs = Random.nextLong(
                        config.betweenFriendsDelayMinMs,
                        maxOf(config.betweenFriendsDelayMinMs + 1, config.betweenFriendsDelayMaxMs)
                    )
                    delay(waitMs)
                }
            }

            prevPageNames = visibleContacts.map { it.first }

            if (reachedBottom) {
                repo.log("INFO", "已扫描至通讯录底部，全部好友检测完毕。")
                break
            }

            if (signature.isNotEmpty() && signature == prevSignature) {
                unchangedScrolls++
                if (unchangedScrolls >= 2) {
                    repo.log("INFO", "连续 2 次滑动后通讯录内容无变化，判定已到达底部。")
                    break
                }
            } else {
                unchangedScrolls = 0
                prevSignature = signature
            }

            // 慢速短距离按屏幕尺寸等比例匀速上滑（无惯性飞滑，适配不同分辨率手机）
            safeSwipeRatio(0.5f, config.scrollStartYRatio, 0.5f, config.scrollEndYRatio, config.scrollDurationMs, 550L)
            cachedContactsEls = null
        }
    }
}
