package com.realcheck.wechat.checker

import com.realcheck.wechat.adb.LocalAdbClient
import com.realcheck.wechat.ocr.OnDeviceOcrEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.coroutines.coroutineContext
import kotlin.random.Random

/**
 * 微信单删好友检测主状态机（高内聚精简版）：
 * - 文本规范化与 UI 元素解析全部下沉至 OcrTextNormalizer / ContactsListParser；
 * - 复合 WindowState + 智能批量返回大幅压缩 result_to_done 与 dumpsys 开销；
 * - 绝对安全红线：绝不配置或触碰任何支付密码键盘，识别到密码/防截屏窗口即刻取消。
 */
class WeChatFriendCheckerEngine(
    private val config: CheckerConfig,
    private val shell: LocalAdbClient,
    private val ocr: OnDeviceOcrEngine,
    private val repo: ResultRepository,
    private val onProgressNotify: (NotificationProgress) -> Unit = {}
) {
    @Volatile
    private var stopRequested = false

    private var cachedPlusRatio: Pair<Float, Float>? = null
    private var lastActiveNotifyText: String = "正在运行检测..."
    private var activeCheckStartMs: Long = 0L
    private var totalPausedMs: Long = 0L
    private var checkedInSession: Int = 0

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

    private fun isNameAlreadyProcessed(displayName: String): Boolean =
        repo.isNameProcessed(displayName, OcrTextNormalizer.normalizeNameKey(displayName))

    private fun markNameProcessed(displayName: String) {
        repo.markNameProcessed(displayName, OcrTextNormalizer.normalizeNameKey(displayName))
    }

    private fun computeEtaText(): String {
        val total = repo.totalContactsCount
        if (total <= 0) return ""
        val current = repo.state.value.totalCount
        val remaining = maxOf(0, total - current)
        if (remaining == 0) return "即将完成"

        val avgSec = if (checkedInSession >= 1 && activeCheckStartMs > 0L) {
            val activeMs = maxOf(1000L, System.currentTimeMillis() - activeCheckStartMs - totalPausedMs)
            ((activeMs / 1000.0) / checkedInSession).coerceIn(3.5, 45.0)
        } else {
            8.5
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

    private fun notifyProgress(detailText: String, paused: Boolean = false) {
        if (!paused) lastActiveNotifyText = detailText
        val st = repo.state.value
        val total = repo.totalContactsCount
        val current = st.totalCount
        val eta = computeEtaText()
        if (!paused) repo.setEtaText(eta)
        val etaSuffix = if (eta.isNotEmpty() && !paused) " · $eta" else ""
        val title = if (total > 0) {
            val pct = ((minOf(current, total) * 100.0) / total).toInt().coerceIn(0, 100)
            if (paused) "真实好友 · 已暂停 $current/$total ($pct%)"
            else "真实好友 · $current/$total ($pct%)$etaSuffix"
        } else {
            if (paused) "真实好友 · 已暂停 (已检 $current 人)"
            else "真实好友 · 已检 $current 人"
        }
        onProgressNotify(NotificationProgress(title, detailText, current, total, paused, eta))
    }

    private suspend fun waitIfNotificationShadeExpanded(): Long {
        checkNotStopped()
        if (!shell.isNotificationShadeExpanded(useCache = true)) return 0L

        val pausedAt = System.currentTimeMillis()
        val st = repo.state.value
        val eta = computeEtaText()
        val etaPart = if (eta.isNotEmpty()) " · $eta" else ""
        val pauseDetail = "已暂停（正常 ${st.normalCount} · 单删 ${st.deletedCount}$etaPart），收起通知栏自动继续"
        repo.log("INFO", "检测到下拉通知栏，暂停检测...")
        repo.setPaused(true, pauseDetail)
        notifyProgress(pauseDetail, paused = true)

        while (shell.isNotificationShadeExpanded(useCache = false)) {
            checkNotStopped()
            delay(400L)
        }
        delay(350L)
        val elapsed = System.currentTimeMillis() - pausedAt
        totalPausedMs += elapsed
        repo.log("INFO", "通知栏已收起（暂停 ${elapsed / 1000.0}s），自动恢复检测。")
        repo.setPaused(false, lastActiveNotifyText)
        notifyProgress(lastActiveNotifyText, paused = false)
        return elapsed
    }

    private suspend fun capture(
        cropYRatio: Pair<Float, Float>? = null,
        respectShadePause: Boolean = true
    ): ScreenSnapshot {
        checkNotStopped()
        if (respectShadePause) waitIfNotificationShadeExpanded()
        val file = shell.captureScreenFile()
        val snap = ocr.analyzeScreenFile(file, cropYRatio)
        shell.syncCaptureSize(snap.width, snap.height)
        return snap
    }

    private suspend fun dumpElements(cropYRatio: Pair<Float, Float>? = null): List<UiElement> =
        capture(cropYRatio).elements

    private suspend fun waitIfIncomingCall(elements: List<UiElement>): Boolean {
        val hit = ContactsListParser.findContains(elements, config.incomingCallKeywords) ?: return false
        repo.log("WARN", "检测到微信通话打断（${hit.first.text}），暂停检测并等待通话结束...")
        notifyProgress("检测到微信来电，已暂停等待通话结束", paused = true)
        val deadline = System.currentTimeMillis() + (config.incomingCallWaitTimeoutSec * 1000).toLong()
        while (System.currentTimeMillis() < deadline) {
            checkNotStopped()
            delay(1500L)
            val cur = dumpElements()
            if (ContactsListParser.findContains(cur, config.incomingCallKeywords) == null) {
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

    private suspend fun safeSwipeRatio(
        rx1: Float,
        ry1: Float,
        rx2: Float,
        ry2: Float,
        durationMs: Int,
        afterDelayMs: Long = 450L
    ) {
        waitIfNotificationShadeExpanded()
        shell.swipeRatio(rx1, ry1, rx2, ry2, durationMs)
        delay(afterDelayMs)
    }

    /** 绝对安全退出支付密码界面：仅发送返回键或点击弹窗上方关闭按钮，绝不触碰数字键盘。 */
    private suspend fun dismissPasswordModalSafely(initialSnapshot: ScreenSnapshot? = null) {
        repo.log("INFO", "检测到密码/支付验证界面，立即安全取消转账（不输入密码）...")
        if (initialSnapshot != null && initialSnapshot.isSecureOrBlack) {
            repeat(3) {
                shell.pressBack()
                delay(160L)
                val file = shell.captureScreenFile()
                if (!ocr.isFileSecureOrBlack(file)) return
            }
            return
        }
        repeat(4) { idx ->
            val snap = if (idx == 0 && initialSnapshot != null) initialSnapshot else capture()
            val hasPwd = ContactsListParser.findContains(snap.elements, config.passwordKeywords) != null
            if (!hasPwd && !snap.isSecureOrBlack) return
            if (snap.isSecureOrBlack) {
                shell.pressBack()
                delay(160L)
            } else {
                val closeBtn = ContactsListParser.findExact(
                    snap.elements,
                    config.passwordCancelLabels,
                    minY = 0,
                    maxY = (capH() * 0.65f).toInt()
                )
                if (closeBtn != null) tapElement(closeBtn, 160L)
                else {
                    shell.pressBack()
                    delay(160L)
                }
            }
        }
    }

    private suspend fun dismissAlertDialog(elements: List<UiElement>) {
        if (ContactsListParser.findContains(elements, config.passwordKeywords) != null) {
            dismissPasswordModalSafely()
            return
        }
        val btn = ContactsListParser.findExact(elements, config.dialogDismissTexts)
        if (btn != null) tapElement(btn, 180L)
        else {
            shell.pressBack()
            delay(180L)
        }
    }

    private suspend fun waitForFocusContains(keyword: String, timeoutMs: Long = 2500L): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            checkNotStopped()
            val focus = shell.getCurrentFocus()
            if (keyword in focus) return true
            delay(100L)
        }
        return false
    }

    private suspend fun ensureWeChatForeground() {
        val focus = shell.getCurrentFocus()
        if (config.wechatPackage !in focus) {
            repo.log("INFO", "微信不在前台（当前: ${focus.ifEmpty { "未知" }}），拉起微信...")
            shell.launchWeChat(config.wechatPackage)
            // 焦点驱动：微信一进入前台立刻继续，不再固定死等 1.5s
            waitForFocusContains(config.wechatPackage, timeoutMs = 3000L)
        }
    }

    /**
     * 智能层级返回微信「通讯录」：
     * 根据当前焦点 Activity 精确连发返回键（单次 ADB 往返替代原先 5 轮串行 dumpsys+sleep），
     * 到达 LauncherUI 后再做一次截屏确认并直接复用该帧作为下一页通讯录扫描结果。
     */
    private suspend fun recoverToContacts(maxBackSteps: Int = 8): List<UiElement> {
        ensureWeChatForeground()

        // 阶段 1：按 Activity 深度智能批量回退至 LauncherUI
        for (round in 1..4) {
            checkNotStopped()
            val win = shell.queryWindowState(maxAgeMs = 0L)
            if (win.shadeExpanded) {
                waitIfNotificationShadeExpanded()
                continue
            }
            val focus = win.currentFocus
            if (config.wechatPackage !in focus) {
                ensureWeChatForeground()
                break
            }
            if ("LauncherUI" in focus) break

            val batchCount = when {
                "RemittanceUI" in focus -> 4 // 关键盘/转账页 -> 关聊天+面板 -> 退聊天 -> 退详情
                "ChattingUI" in focus -> 2   // 关+面板或退聊天 -> 退详情
                "ContactInfoUI" in focus -> 1
                else -> 1
            }
            shell.pressBackBatch(batchCount, intervalMs = 135L)
            waitForFocusContains("LauncherUI", timeoutMs = 600L)
        }

        // 阶段 2：在 LauncherUI 内确认进入「通讯录」Tab（绝不在主界面盲目按 Back 导致退出微信）
        var triedFallbackContactsTab = false
        for (step in 1..maxBackSteps) {
            checkNotStopped()
            waitIfNotificationShadeExpanded()
            val focus = shell.getCurrentFocus()
            if (config.wechatPackage !in focus) ensureWeChatForeground()

            val snap = capture()
            val elements = snap.elements
            if (waitIfIncomingCall(elements)) continue

            if (snap.isSecureOrBlack || ContactsListParser.findContains(elements, config.passwordKeywords) != null) {
                dismissPasswordModalSafely(snap)
                continue
            }

            if (ContactsListParser.isOnContactsTab(elements, capH())) {
                return elements
            }

            val bottomMinY = (capH() * 0.78f).toInt()
            val contactsTabEl = ContactsListParser.findExact(elements, listOf("通讯录"), minY = bottomMinY, maxY = capH())
            if (contactsTabEl != null) {
                tapElement(contactsTabEl, 180L)
                val cur = dumpElements()
                if (ContactsListParser.isOnContactsTab(cur, capH())) return cur
                continue
            }

            if (ContactsListParser.isOnMainScreen(elements, capH())) {
                // 主界面底栏已识别但未精确扫出「通讯录」字样时，按微信固定四等分底栏点击第 2 个 Tab（x=0.375, y=0.95）
                safeTapRatio(0.375f, 0.95f, 180L)
                val cur = dumpElements()
                if (ContactsListParser.isOnContactsTab(cur, capH())) return cur
                continue
            }

            if (ContactsListParser.findContains(elements, config.deletedKeywords) != null ||
                ContactsListParser.findContains(elements, config.abnormalKeywords) != null
            ) {
                dismissAlertDialog(elements)
                continue
            }

            // 当前焦点已是 LauncherUI 但暂未识别到底部 Tab 时，先尝试点击通讯录 Tab 位置而非直接按 Back 退出微信
            if ("LauncherUI" in focus && !triedFallbackContactsTab) {
                triedFallbackContactsTab = true
                repo.log("INFO", "处于微信主界面，尝试点击底部「通讯录」标签页...")
                safeTapRatio(0.375f, 0.95f, 200L)
                val cur = dumpElements()
                if (ContactsListParser.isOnContactsTab(cur, capH())) return cur
                continue
            }

            shell.pressBack()
            delay(200L)
        }
        throw IllegalStateException("多次返回后仍无法回到微信「通讯录」界面")
    }

    private suspend fun probeTotalContactsCount() {
        val msg = "首次检测：正在滑到底部读取联系人总数..."
        repo.log("INFO", msg)
        repo.updateStatus(msg)
        notifyProgress(msg)

        val firstEls = dumpElements(Pair(0.45f, 0.96f))
        var total = ContactsListParser.extractContactsTotal(firstEls)
        if (total > 0) {
            repo.setTotalContactsCount(total)
            repo.log("INFO", "已读取通讯录联系人总数: $total 人")
            notifyProgress("已读取联系人总数：$total 人，准备从顶部开始检测")
            return
        }

        safeTapRatio(0.965f, 0.82f, 400L)
        for (attempt in 1..10) {
            checkNotStopped()
            val els = dumpElements(Pair(0.45f, 0.96f))
            total = ContactsListParser.extractContactsTotal(els)
            if (total > 0) {
                repo.setTotalContactsCount(total)
                repo.log("INFO", "已读取通讯录联系人总数: $total 人（第 $attempt 次探测）")
                notifyProgress("已读取联系人总数：$total 人，正在返回通讯录顶部...")
                return
            }
            safeSwipeRatio(0.5f, 0.82f, 0.5f, 0.18f, 200, 340L)
        }
        repo.log("WARN", "未能识别通讯录底部联系人总数，将直接从顶部开始检测。")
    }

    private suspend fun scrollContactsToTop() {
        repo.log("INFO", "将通讯录快速滚动至顶部...")
        safeTapRatio(0.965f, 0.27f, 420L)
        var prevTopSig = emptyList<String>()
        var unchangedCount = 0
        repeat(15) {
            checkNotStopped()
            val els = dumpElements(Pair(0.08f, 0.58f))
            if (ContactsListParser.isAtContactsTop(els, config)) {
                repo.log("INFO", "已确认到达通讯录顶部。")
                return
            }
            val sig = els.map { OcrTextNormalizer.normalizeUiLabel(it.text) }
                .filter { it.isNotEmpty() }
                .take(6)
            if (sig.isNotEmpty() && sig == prevTopSig) {
                unchangedCount++
                if (unchangedCount >= 2) {
                    repo.log("INFO", "通讯录顶部内容连续 2 次无变化，判定已到达顶部。")
                    return
                }
            } else {
                unchangedCount = 0
                prevTopSig = sig
            }
            safeSwipeRatio(0.5f, 0.22f, 0.5f, 0.86f, 200, 340L)
        }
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
            safeTapRatio(rx, ry, 140L)
            // 关键词驱动轮询面板锚点（最多快速检 2 帧），命中立即返回，不再盲等 450ms
            repeat(2) { attempt ->
                if (attempt > 0) delay(120L)
                val els = dumpElements(Pair(0.50f, 0.98f))
                if (ContactsListParser.findContains(els, config.chatPanelAnchorTexts, minY = panelMinY) != null) {
                    cachedPlusRatio = Pair(rx, ry)
                    return els
                }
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
            transferEl = ContactsListParser.findTransferButton(els, minY = panelMinY, maxY = capH())
            if (transferEl != null) break
            if (page == 0) {
                shell.swipeRatio(0.82f, 0.78f, 0.18f, 0.78f, 220)
                delay(180L)
            }
        }
        if (transferEl == null) {
            return Pair(Pair(CheckStatus.SKIPPED, "聊天扩展面板未找到「转账」入口（可能为企业微信/特殊账号）"), emptyList())
        }

        val tapY = maxOf(panelMinY, transferEl.centerY - (capH() * 0.025f).toInt())
        val (tx, ty) = shell.mapCapturePoint(transferEl.centerX, tapY)
        shell.tap(tx, ty)
        // 极短过渡后立即进入关键词轮询（转账金额 / 转账给 / 单删弹窗）
        delay(140L)

        val (state, text, pageEls) = waitForCondition("转账页面或提示弹窗") { cur ->
            val del = ContactsListParser.findContains(cur, config.deletedKeywords)
            if (del != null) {
                return@waitForCondition Triple(
                    "DELETED",
                    ContactsListParser.collectDialogMultilineText(cur, del.first, capW(), capH(), config.dialogDismissTexts),
                    cur
                )
            }
            val abn = ContactsListParser.findContains(cur, config.abnormalKeywords)
            if (abn != null) {
                return@waitForCondition Triple(
                    "ABNORMAL",
                    ContactsListParser.collectDialogMultilineText(cur, abn.first, capW(), capH(), config.dialogDismissTexts),
                    cur
                )
            }
            if (ContactsListParser.findContains(cur, config.transferPageKeywords) != null) {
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
        if (ContactsListParser.findContains(transferElements, config.passwordKeywords) != null) {
            throw IllegalStateException("尚未输入金额但已处于支付密码界面，中止以确保安全")
        }

        val amount = config.validateAmount()
        val yenNode = transferElements.firstOrNull {
            (it.text == "¥" || it.text == "￥") && it.centerY < (capH() * 0.55f).toInt()
        }
        if (yenNode != null) {
            val (tx, ty) = shell.mapCapturePoint(yenNode.centerX + (capW() * 0.12f).toInt(), yenNode.centerY)
            shell.tap(tx, ty)
            delay(80L)
        }
        shell.inputText(amount)
        delay(100L)

        var submitBtn = ContactsListParser.findTransferButton(transferElements, minY = (capH() * 0.45f).toInt(), maxY = capH())
            ?: ContactsListParser.findTransferButton(transferElements, minY = (capH() * 0.22f).toInt(), maxY = capH())

        if (submitBtn == null) {
            val fresh = dumpElements(Pair(0.45f, 0.98f))
            submitBtn = ContactsListParser.findTransferButton(fresh, minY = (capH() * 0.45f).toInt(), maxY = capH())
        }
        if (submitBtn == null) {
            throw IllegalStateException("在转账页面未找到「转账」确认按钮")
        }
        // 点完确认转账仅短过渡 150ms 即进入密码/非好友关键词轮询，不再死等 550ms
        tapElement(submitBtn, 150L)
    }

    private suspend fun waitAndJudgeTransferResult(): Pair<CheckStatus, String> {
        var deadline = System.currentTimeMillis() + (config.resultWaitTimeoutSec * 1000).toLong()
        var lastTexts = emptyList<String>()

        while (System.currentTimeMillis() < deadline) {
            checkNotStopped()
            val snap = capture(respectShadePause = false)
            val elements = snap.elements
            lastTexts = elements.map { it.text }.take(12)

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

            val pausedMs = waitIfNotificationShadeExpanded()
            if (pausedMs > 0L) {
                deadline += pausedMs
                continue
            }
            if (waitIfIncomingCall(elements)) {
                deadline = System.currentTimeMillis() + (config.resultWaitTimeoutSec * 1000).toLong()
                continue
            }

            val hitDel = ContactsListParser.findContains(elements, config.deletedKeywords)
            if (hitDel != null) {
                val fullMsg = ContactsListParser.collectDialogMultilineText(elements, hitDel.first, capW(), capH(), config.dialogDismissTexts)
                dismissAlertDialog(elements)
                return Pair(CheckStatus.DELETED, "命中关键词「${hitDel.second}」，完整提示: $fullMsg")
            }

            val hitAbn = ContactsListParser.findContains(elements, config.abnormalKeywords)
            if (hitAbn != null) {
                val fullMsg = ContactsListParser.collectDialogMultilineText(elements, hitAbn.first, capW(), capH(), config.dialogDismissTexts)
                dismissAlertDialog(elements)
                return Pair(CheckStatus.ABNORMAL, "命中异常关键词「${hitAbn.second}」，完整提示: $fullMsg")
            }

            val hitPwd = ContactsListParser.findContains(elements, config.passwordKeywords)
            if (hitPwd != null) {
                dismissPasswordModalSafely(snap)
                return Pair(CheckStatus.NORMAL, "已到达输入密码步骤（命中「${hitPwd.second}」，文本: ${hitPwd.first.text}），已立即取消转账")
            }

            delay(config.pollIntervalMs)
        }

        throw IllegalStateException("点击转账后在 ${config.resultWaitTimeoutSec}s 内未识别到密码输入或非好友提示，可见文本: $lastTexts")
    }

    private suspend fun checkSingleFriendOnce(
        displayName: String,
        rowElement: UiElement
    ): Triple<FriendIdentity, CheckStatus, String> {
        // 关键词驱动进入详情页（不再固定死等 1.2s）
        val tappedAtMs = System.currentTimeMillis()
        tapElement(rowElement, config.profileLoadDelayMs)

        val (pageKind, profileEls) = waitForCondition("好友「$displayName」详情页") { els ->
            if (ContactsListParser.findSendMessageButton(els, capW(), capH()) != null) return@waitForCondition Pair("PROFILE", els)
            if (ContactsListParser.findContains(els, listOf("微信号", "WeChat ID", "添加到通讯录", "音视频通话", "备注和标签")) != null) {
                return@waitForCondition Pair("PROFILE", els)
            }
            if (ContactsListParser.findContains(els, listOf("未设置标签的朋友", "朋友权限", "发起群聊", "搜索公众号", "添加朋友")) != null) {
                return@waitForCondition Pair("NOT_PROFILE", els)
            }
            null
        }
        if (pageKind == "NOT_PROFILE") {
            return Triple(FriendIdentity(displayName), CheckStatus.SKIPPED, "点击后进入非好友详情页（系统操作行）")
        }

        val identity = ContactsListParser.extractProfileIdentity(displayName, profileEls, capH())
        if ((identity.wechatId.isNotEmpty() && repo.isKeyProcessed("wxid:${identity.wechatId.lowercase()}")) ||
            repo.isKeyProcessed(identity.uniqueKey)
        ) {
            return Triple(identity, CheckStatus.SKIPPED, "断点中已存在该好友记录，跳过重复检测")
        }

        var sendMsgBtn = ContactsListParser.findSendMessageButton(profileEls, capW(), capH())
        if (sendMsgBtn == null) {
            val croppedEls = dumpElements(Pair(0.32f, 0.92f))
            sendMsgBtn = ContactsListParser.findSendMessageButton(croppedEls, capW(), capH())
        }
        if (sendMsgBtn == null) {
            val preview = profileEls.map { it.text }.take(15)
            repo.log("WARN", "好友 [$displayName] 详情页未找到「发消息」与「音视频通话」，当前识别文本: $preview")
            return Triple(identity, CheckStatus.SKIPPED, "详情页无「发消息」按钮（可能为本人或特殊账号）")
        }

        // 若页面含「朋友圈」且距点击尚不足 550ms，做一次轻量中下区域复核，防止朋友圈缩略图晚到导致「发消息」下移点歪
        var targetSendBtn: UiElement = sendMsgBtn
        val hasMomentsRow = ContactsListParser.findContains(profileEls, listOf("朋友圈")) != null
        val elapsedMs = System.currentTimeMillis() - tappedAtMs
        if (hasMomentsRow && elapsedMs < 550L) {
            delay((550L - elapsedMs).coerceIn(80L, 260L))
            val settledEls = dumpElements(Pair(0.32f, 0.92f))
            val refreshed = ContactsListParser.findSendMessageButton(settledEls, capW(), capH())
            if (refreshed != null) targetSendBtn = refreshed
        }

        // 点击「发消息」后等待 ChattingUI 焦点就绪即刻操作，不再固定死等 480ms
        tapElement(targetSendBtn, 120L)
        waitForFocusContains("ChattingUI", timeoutMs = 1800L)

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
                    val (visible, _) = ContactsListParser.extractVisibleContacts(els, capW(), capH(), config)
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
                if (attempt < totalAttempts) delay(config.retryDelayMs)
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
            if (!ContactsListParser.isOnContactsTab(elements, capH())) {
                elements = recoverToContacts()
            }

            val (visibleContacts, reachedBottom) = ContactsListParser.extractVisibleContacts(elements, capW(), capH(), config)
            val signature = visibleContacts.map { OcrTextNormalizer.normalizeNameKey(it.first) }
            repo.log("INFO", "通讯录第 $pageIdx 页扫描: 可见真实好友 ${visibleContacts.size} 人，见到底部统计=$reachedBottom")

            val startIndex = ContactsListParser.computeOverlapStartIndex(
                visibleNames = visibleContacts.map { it.first },
                prevPageNames = prevPageNames
            )
            if (startIndex > 0) {
                if (startIndex < visibleContacts.size) {
                    repo.log("INFO", "第 $pageIdx 页重叠水位线跳过前 $startIndex 人（从 [${visibleContacts[startIndex].first}] 继续）")
                } else {
                    repo.log("INFO", "第 $pageIdx 页全部 ${visibleContacts.size} 人均与上一页重叠，直接跳过。")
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
                    val (freshVisible, _) = ContactsListParser.extractVisibleContacts(cachedContactsEls, capW(), capH(), config)
                    visibleMap = freshVisible.associate { it.first to it.second }
                    cachedContactsEls = null
                }

                val rowEl = visibleMap[displayName]
                    ?: visibleMap.entries.firstOrNull { OcrTextNormalizer.isSimilarName(it.key, displayName) }?.value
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

            safeSwipeRatio(0.5f, config.scrollStartYRatio, 0.5f, config.scrollEndYRatio, config.scrollDurationMs, 480L)
            cachedContactsEls = null
        }
    }
}
