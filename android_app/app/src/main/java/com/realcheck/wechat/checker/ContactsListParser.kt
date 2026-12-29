package com.realcheck.wechat.checker

import kotlin.math.abs

/**
 * 纯函数微信 UI 视觉元素解析器（零 Android 运行时依赖，支持全量 JVM 单测）：
 * 负责通讯录可见好友提取、翻页重叠水位线计算、好友详情微信号提取、关键按钮定位与多行弹窗拼接。
 */
internal object ContactsListParser {

    private val contactsFooterRegex = Regex("""(\d+)\s*[个位個]\s*(朋友|好友|联系人|聯繫人)""")
    private val sectionHeaderRegex = Regex("""^[A-Z#↑☆]$""")
    private val mainTabSet = setOf("微信", "通讯录", "发现", "我")

    fun findExact(
        elements: List<UiElement>,
        texts: Collection<String>,
        minY: Int = 0,
        maxY: Int = Int.MAX_VALUE
    ): UiElement? {
        val normSet = texts.map { OcrTextNormalizer.normalizeUiLabel(it) }.toSet()
        return elements.lastOrNull { el ->
            el.centerY in minY..maxY && OcrTextNormalizer.normalizeUiLabel(el.text) in normSet
        }
    }

    fun findContains(
        elements: List<UiElement>,
        keywords: Collection<String>,
        minY: Int = 0,
        maxY: Int = Int.MAX_VALUE
    ): Pair<UiElement, String>? {
        for (kw in keywords) {
            if (kw.isEmpty()) continue
            val normKw = OcrTextNormalizer.normalizeUiLabel(kw)
            for (el in elements) {
                if (el.centerY in minY..maxY) {
                    val normEl = OcrTextNormalizer.normalizeUiLabel(el.text)
                    if (normKw in normEl) {
                        return Pair(el, kw)
                    }
                }
            }
        }
        return null
    }

    fun isOnMainScreen(elements: List<UiElement>, screenH: Int): Boolean {
        val bottomMinY = (screenH * 0.78f).toInt()
        var count = 0
        for (t in mainTabSet) {
            if (findExact(elements, listOf(t), minY = bottomMinY, maxY = screenH) != null) count++
        }
        if (count >= 2) return true
        // 兜底：若底部出现「通讯录」或「发现」且顶部出现主 Tab 标题之一，也判定处于主界面
        val hasBottomAnchor = findExact(elements, listOf("通讯录", "发现"), minY = bottomMinY, maxY = screenH) != null
        val hasTopMainTitle = findContains(elements, listOf("微信", "通讯录", "发现"), minY = 0, maxY = (screenH * 0.18f).toInt()) != null
        return hasBottomAnchor && hasTopMainTitle
    }

    fun isOnContactsTab(elements: List<UiElement>, screenH: Int): Boolean {
        val topMaxY = (screenH * 0.18f).toInt()
        val topContactsTitle = findExact(elements, listOf("通讯录"), minY = 0, maxY = topMaxY) ?: return false
        return isOnMainScreen(elements, screenH) ||
            findContains(
                elements,
                listOf("新的朋友", "仅聊天的朋友", "群聊", "标签", "公众号", "星标朋友"),
                minY = topContactsTitle.bounds.bottom,
                maxY = screenH
            ) != null
    }

    /** 判断通讯录是否已滚动到顶部（任意顶部功能行命中即视为到顶，兼容红点数字/OCR 轻微抖动）。 */
    fun isAtContactsTop(elements: List<UiElement>, config: CheckerConfig): Boolean {
        if (findExact(elements, listOf("新的朋友", "仅聊天的朋友", "群聊", "标签与朋友权限", "标签", "公众号")) != null) {
            return true
        }
        return findContains(elements, config.topActionKeywords) != null
    }

    fun extractContactsTotal(elements: List<UiElement>): Int {
        for (el in elements) {
            val match = contactsFooterRegex.find(OcrTextNormalizer.toSimplified(el.text.trim()))
            if (match != null) {
                val count = match.groupValues[1].toIntOrNull() ?: 0
                if (count > 0) return count
            }
        }
        return 0
    }

    fun extractVisibleContacts(
        elements: List<UiElement>,
        screenW: Int,
        screenH: Int,
        config: CheckerConfig
    ): Pair<List<Pair<String, UiElement>>, Boolean> {
        val topTitle = findExact(elements, listOf("通讯录"), minY = 0, maxY = (screenH * 0.18f).toInt())
        val bottomTabs = elements.filter {
            OcrTextNormalizer.normalizeUiLabel(it.text) in mainTabSet && it.centerY >= (screenH * 0.80f).toInt()
        }

        val topBound = if (topTitle != null) {
            maxOf((screenH * 0.09f).toInt(), topTitle.bounds.bottom + (screenH * 0.012f).toInt())
        } else {
            (screenH * 0.115f).toInt()
        }
        val bottomBound: Int
        val footerMaxY: Int
        if (bottomTabs.isNotEmpty()) {
            val tabTop = bottomTabs.minOf { it.bounds.top }
            bottomBound = minOf((screenH * 0.91f).toInt(), tabTop - (screenH * 0.075f).toInt())
            footerMaxY = minOf((screenH * 0.95f).toInt(), tabTop - (screenH * 0.03f).toInt())
        } else {
            bottomBound = (screenH * 0.89f).toInt()
            footerMaxY = (screenH * 0.93f).toInt()
        }
        val rightIndexBarX = (screenW * 0.88f).toInt()
        val sectionHeaderMaxLeft = (screenW * 0.10f).toInt()
        val nameColMinLeft = (screenW * 0.10f).toInt()
        val nameColMaxLeft = (screenW * 0.38f).toInt()

        var reachedBottom = false
        val inView = ArrayList<UiElement>(elements.size)
        for (el in elements) {
            val txt = el.text.trim()
            if (txt.isEmpty()) continue
            val cy = el.centerY
            if (contactsFooterRegex.matches(OcrTextNormalizer.toSimplified(txt)) && cy in topBound..footerMaxY) {
                reachedBottom = true
                continue
            }
            if (cy !in topBound..bottomBound) continue
            if (el.bounds.left >= rightIndexBarX) continue
            inView.add(el)
        }
        inView.sortWith(compareBy<UiElement> { it.centerY }.thenBy { it.bounds.left })

        val hasTopActionRows = inView.any {
            isTopActionLabel(it.text.trim(), config) && it.bounds.left >= nameColMinLeft
        }
        var inNonFriendSection = hasTopActionRows
        val candidates = ArrayList<Pair<String, UiElement>>(12)
        var lastFriend: UiElement? = null

        for (el in inView) {
            val txt = OcrTextNormalizer.cleanContactName(el.text.trim())
            val normTxt = OcrTextNormalizer.normalizeUiLabel(txt)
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
            if (el.height < (screenH * 0.012f).toInt()) continue

            val prev = lastFriend
            if (prev != null) {
                val vGap = el.bounds.top - prev.bounds.bottom
                val dy = cy - prev.centerY
                if (vGap < (screenH * 0.018f).toInt() || dy < (screenH * 0.042f).toInt()) {
                    continue
                }
            }

            candidates.add(Pair(txt, el))
            lastFriend = el
        }
        return Pair(candidates, reachedBottom)
    }

    /** 翻页重叠区水位线去重：定位本页最后一个命中上一页好友的索引并跳过其上方重叠区。 */
    fun computeOverlapStartIndex(
        visibleNames: List<String>,
        prevPageNames: List<String>
    ): Int {
        if (prevPageNames.isEmpty() || visibleNames.isEmpty()) return 0
        var lastOverlapIdx = -1
        for (idx in visibleNames.indices) {
            val curName = visibleNames[idx]
            if (prevPageNames.any { OcrTextNormalizer.isSimilarName(curName, it) }) {
                lastOverlapIdx = idx
            }
        }
        return if (lastOverlapIdx >= 0) lastOverlapIdx + 1 else 0
    }

    fun findSendMessageButton(elements: List<UiElement>, screenW: Int, screenH: Int): UiElement? {
        val minX = (screenW * 0.18f).toInt()
        val maxX = (screenW * 0.82f).toInt()
        val minY = (screenH * 0.22f).toInt()
        val maxY = (screenH * 0.92f).toInt()

        val direct = elements.lastOrNull { el ->
            val norm = OcrTextNormalizer.normalizeUiLabel(el.text)
            "发消息" in norm && norm.length <= 6 && el.centerX in minX..maxX && el.centerY in minY..maxY
        }
        if (direct != null) return direct

        val partial = elements.lastOrNull { el ->
            val norm = OcrTextNormalizer.normalizeUiLabel(el.text)
            ("消息" in norm || "发消" in norm) &&
                "免打扰" !in norm &&
                "通知" !in norm &&
                norm.length <= 5 &&
                el.centerX in minX..maxX &&
                el.centerY in minY..maxY
        }
        if (partial != null) return partial

        val callBtn = elements.lastOrNull { el ->
            val norm = OcrTextNormalizer.normalizeUiLabel(el.text)
            ("音视频通话" in norm || "视频通话" in norm) &&
                norm.length <= 7 &&
                el.centerX in minX..maxX &&
                el.centerY in (screenH * 0.28f).toInt()..maxY
        }
        if (callBtn != null) {
            val estY = (callBtn.centerY - (screenH * 0.056f).toInt()).coerceIn(minY, maxY)
            val halfW = (screenW * 0.15f).toInt()
            val halfH = (screenH * 0.015f).toInt()
            return UiElement(
                text = "发消息(由音视频通话位置推导)",
                bounds = UiBounds(screenW / 2 - halfW, estY - halfH, screenW / 2 + halfW, estY + halfH)
            )
        }
        return null
    }

    fun findTransferButton(elements: List<UiElement>, minY: Int, maxY: Int): UiElement? {
        val exact = findExact(elements, listOf("转账"), minY = minY, maxY = maxY)
        if (exact != null) return exact
        return elements.lastOrNull { el ->
            val norm = OcrTextNormalizer.normalizeUiLabel(el.text)
            el.centerY in minY..maxY &&
                "转账" in norm &&
                norm.length <= 4 &&
                "金额" !in norm &&
                "说明" !in norm &&
                "给" !in norm &&
                "记录" !in norm
        }
    }

    fun collectDialogMultilineText(
        elements: List<UiElement>,
        anchor: UiElement,
        screenW: Int,
        screenH: Int,
        dismissTexts: Collection<String>
    ): String {
        val parts = mutableListOf(Pair(anchor.bounds.top, anchor.text))
        val anchorCx = anchor.centerX
        var curBottom = anchor.bounds.bottom
        val topSlack = maxOf(2, (screenH * 0.004f).toInt())
        val maxGap = (screenH * 0.035f).toInt()
        val maxDx = (screenW * 0.35f).toInt()
        val sorted = elements
            .filter { it !== anchor && it.text.isNotEmpty() && it.bounds.top >= anchor.bounds.top - topSlack }
            .sortedBy { it.bounds.top }
        for (el in sorted) {
            if (el.text in dismissTexts) continue
            val gap = el.bounds.top - curBottom
            if (gap in 0..maxGap && abs(el.centerX - anchorCx) <= maxDx) {
                parts.add(Pair(el.bounds.top, el.text))
                curBottom = maxOf(curBottom, el.bounds.bottom)
            }
        }
        parts.sortBy { it.first }
        return parts.joinToString("") { it.second }
    }

    fun extractProfileIdentity(fallbackName: String, elements: List<UiElement>, screenH: Int): FriendIdentity {
        var wechatId = ""
        var nickname = ""
        for (i in elements.indices) {
            val el = elements[i]
            val t = OcrTextNormalizer.toSimplified(el.text)
            if ("微信号" in t) {
                val after = t.split(Regex("""微信号[：:\s]*"""), limit = 2).lastOrNull()?.trim().orEmpty()
                if (after.isNotEmpty() && after != t) {
                    wechatId = after.replace(" ", "")
                } else if (i + 1 < elements.size) {
                    val nxt = elements[i + 1]
                    if (abs(nxt.centerY - el.centerY) < (screenH * 0.018f).toInt()) {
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

    private fun isTopActionLabel(txt: String, config: CheckerConfig): Boolean {
        val norm = OcrTextNormalizer.normalizeUiLabel(txt)
        if (txt in config.skipNames || norm in config.skipNames) return true
        return config.topActionKeywords.any { it.isNotEmpty() && OcrTextNormalizer.normalizeUiLabel(it) in norm }
    }
}
