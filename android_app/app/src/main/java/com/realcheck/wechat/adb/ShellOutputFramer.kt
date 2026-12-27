package com.realcheck.wechat.adb

import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * 字节级 ADB 持久 Shell 哨兵帧解析器：
 * 1. 先按原始字节累积并在字节层检索 ASCII 结束哨兵，待帧完整后再一次性按 UTF-8 解码，
 *    彻底消除多字节中文字符跨 read() 分片导致的 U+FFFD 乱码；
 * 2. 内置最大缓冲上限（默认 4 MB），防止异常命令无限输出引发 OOM。
 */
internal class ShellOutputFramer(
    nonce: String,
    private val maxBufferBytes: Int = 4 * 1024 * 1024
) {
    private val startMarkerBytes = "__WFC_S_${nonce}__".toByteArray(Charsets.US_ASCII)
    private val endMarkerBytes = "__WFC_E_${nonce}__".toByteArray(Charsets.US_ASCII)
    private val buffer = ByteArrayOutputStream(4096)

    /** 追加一批原始字节；若已匹配到结束哨兵，则返回提取并清洗后的完整 UTF-8 输出，否则返回 null。 */
    fun appendAndTryExtract(chunk: ByteArray, length: Int): String? {
        if (length <= 0) return null
        if (buffer.size() + length > maxBufferBytes) {
            throw IOException("ADB shell 输出超过安全上限 (${maxBufferBytes / 1024} KB)")
        }
        buffer.write(chunk, 0, length)
        val raw = buffer.toByteArray()
        val endIdx = indexOfBytes(raw, endMarkerBytes, maxOf(0, raw.size - length - endMarkerBytes.size))
        if (endIdx == -1) return null

        val startIdx = indexOfBytes(raw, startMarkerBytes, 0)
        val payloadStart = if (startIdx != -1 && startIdx < endIdx) {
            startIdx + startMarkerBytes.size
        } else {
            0
        }
        val decoded = String(raw, payloadStart, endIdx - payloadStart, Charsets.UTF_8)
        return decoded.replace("\r", "").trimStart('\n').trimEnd('\n')
    }

    companion object {
        internal fun indexOfBytes(haystack: ByteArray, needle: ByteArray, fromIndex: Int = 0): Int {
            if (needle.isEmpty()) return 0
            val limit = haystack.size - needle.size
            var i = maxOf(0, fromIndex)
            outer@ while (i <= limit) {
                for (j in needle.indices) {
                    if (haystack[i + j] != needle[j]) {
                        i++
                        continue@outer
                    }
                }
                return i
            }
            return -1
        }
    }
}
