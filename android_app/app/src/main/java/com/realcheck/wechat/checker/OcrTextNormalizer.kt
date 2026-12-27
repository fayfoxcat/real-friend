package com.realcheck.wechat.checker

/**
 * 纯函数 OCR 文本规范化器：
 * 1. 统一将 ML Kit 偶发识别出的繁体字转为简体；
 * 2. 清除按钮左侧图标误识别的噪声符号；
 * 3. 提供统一姓名去重键与单字抖动模糊匹配。
 */
internal object OcrTextNormalizer {

    fun toSimplified(raw: String): String {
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

    fun normalizeUiLabel(raw: String): String {
        return toSimplified(raw)
            .replace(" ", "")
            .trim('○', '〇', '口', '□', '◇', '•', '·', '|', '｜', '丨', '「', '」', '[', ']')
    }

    fun cleanContactName(raw: String): String {
        return raw.trim().trimStart('|', '｜', '丨', '[', ']', '•', '·').trim()
    }

    fun normalizeNameKey(raw: String): String {
        return toSimplified(cleanContactName(raw)).replace(" ", "").lowercase()
    }

    fun isSimilarName(a: String, b: String): Boolean {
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
}
