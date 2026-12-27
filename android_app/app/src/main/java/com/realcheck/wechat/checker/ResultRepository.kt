package com.realcheck.wechat.checker

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 线程安全、原子落盘的结果与断点仓库：
 * - 所有共享集合私有封装，彻底消除跨线程 ConcurrentModificationException；
 * - 维护增量计数与缓存的单删列表，消除每次日志/状态更新 O(N) 重复遍历；
 * - 全部持久化文件采用 tmp -> rename 原子写入，防止进程被杀时损毁 checkpoint / results；
 * - 日志通过缓冲写入器追加，并节流 UI 日志快照推送，避免高频日志拖慢主线程。
 */
class ResultRepository(val outputDir: File) {

    constructor(context: Context) : this(
        File(context.getExternalFilesDir(null) ?: context.filesDir, "WeChatFriendChecker").apply {
            mkdirs()
        }
    )

    val deletedListFile = File(outputDir, "deleted_friends.txt")
    val resultsCsvFile = File(outputDir, "check_results.csv")
    val resultsJsonFile = File(outputDir, "check_results.json")
    val checkpointFile = File(outputDir, "checkpoint.json")
    val logFile = File(outputDir, "wechat_checker.log")

    private val records = mutableListOf<CheckRecord>()
    private val deletedRecords = mutableListOf<CheckRecord>()
    private val processedKeys = linkedSetOf<String>()
    private val processedDisplayNames = linkedSetOf<String>()
    private val recentLogs = ArrayDeque<String>(LOG_RING_CAPACITY + 1)

    private var normalCount = 0
    private var deletedCount = 0
    private var abnormalCount = 0
    private var skippedCount = 0
    private var errorCount = 0

    private val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
    private var logWriter: BufferedWriter? = null
    private var lastLogPublishMs: Long = 0L

    private var startedAt: String = nowStr()
    private var deviceInfo: Map<String, String> = emptyMap()

    @Volatile
    var totalContactsCount: Int = 0
        private set

    @Volatile
    private var isPaused: Boolean = false

    @Volatile
    private var currentEtaText: String = ""

    private val _state = MutableStateFlow(RuntimeSnapshotState(outputDirPath = outputDir.absolutePath))
    val state: StateFlow<RuntimeSnapshotState> = _state.asStateFlow()

    @Synchronized
    fun nowStr(): String = dateFmt.format(Date())

    @Synchronized
    fun setDeviceInfo(info: Map<String, String>) {
        deviceInfo = info
    }

    @Synchronized
    fun isKeyProcessed(key: String): Boolean = key in processedKeys

    @Synchronized
    fun isNameProcessed(displayName: String, normalizedKey: String): Boolean =
        displayName in processedDisplayNames || normalizedKey in processedDisplayNames

    @Synchronized
    fun markNameProcessed(displayName: String, normalizedKey: String) {
        processedDisplayNames.add(displayName)
        processedDisplayNames.add(normalizedKey)
    }

    @Synchronized
    fun setTotalContactsCount(count: Int) {
        if (count > 0) {
            totalContactsCount = count
            flushCheckpointOnly()
            publishState(running = _state.value.running, statusText = _state.value.statusText)
        }
    }

    @Synchronized
    fun setEtaText(eta: String) {
        if (currentEtaText == eta) return
        currentEtaText = eta
        publishState(running = _state.value.running, statusText = _state.value.statusText)
    }

    @Synchronized
    fun setPaused(paused: Boolean, statusText: String) {
        isPaused = paused
        publishState(running = _state.value.running, statusText = statusText)
    }

    @Synchronized
    fun setRunning(running: Boolean, statusText: String) {
        if (running) {
            startedAt = nowStr()
            isPaused = false
            currentEtaText = ""
        } else {
            isPaused = false
            currentEtaText = ""
            flushLogWriter()
        }
        publishState(running = running, statusText = statusText)
    }

    @Synchronized
    fun updateStatus(statusText: String) {
        publishState(running = _state.value.running, statusText = statusText)
    }

    @Synchronized
    fun log(level: String, message: String) {
        val line = "${nowStr()} [$level] $message"
        runCatching {
            val w = getOrOpenLogWriter()
            w.write(line)
            w.newLine()
            if (level == "ERROR" || level == "WARN") {
                w.flush()
            }
        }
        recentLogs.addLast(line)
        while (recentLogs.size > LOG_RING_CAPACITY) {
            recentLogs.removeFirst()
        }
        val now = System.currentTimeMillis()
        if (level == "ERROR" || now - lastLogPublishMs >= LOG_PUBLISH_THROTTLE_MS) {
            lastLogPublishMs = now
            publishState(running = _state.value.running, statusText = _state.value.statusText)
        }
    }

    @Synchronized
    fun loadCheckpoint() {
        resetInMemory()
        if (!checkpointFile.exists()) {
            publishState(running = _state.value.running, statusText = _state.value.statusText)
            return
        }
        runCatching {
            val ckpt = JSONObject(checkpointFile.readText(Charsets.UTF_8))
            totalContactsCount = ckpt.optInt("total_contacts_count", 0)
            val keysArr = ckpt.optJSONArray("processed_keys")
            if (keysArr != null) {
                for (i in 0 until keysArr.length()) processedKeys.add(keysArr.getString(i))
            }
            val namesArr = ckpt.optJSONArray("processed_display_names")
            if (namesArr != null) {
                for (i in 0 until namesArr.length()) processedDisplayNames.add(namesArr.getString(i))
            }
            if (resultsJsonFile.exists()) {
                val root = JSONObject(resultsJsonFile.readText(Charsets.UTF_8))
                val arr = root.optJSONArray("records")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        val rec = CheckRecord(
                            friendId = o.optString("friend_id"),
                            displayName = o.optString("display_name"),
                            wechatId = o.optString("wechat_id"),
                            status = o.optString("status"),
                            evidence = o.optString("evidence"),
                            checkedAt = o.optString("checked_at"),
                            attempts = o.optInt("attempts", 1),
                            errorDetail = o.optString("error_detail")
                        )
                        appendRecordInternal(rec)
                    }
                }
            }
            log("INFO", "已加载断点续检记录: 已处理标识 ${processedKeys.size} 个，历史记录 ${records.size} 条")
        }.onFailure {
            resetInMemory()
            log("WARN", "读取断点文件失败，将从空状态开始: ${it.message}")
        }
        publishState(running = _state.value.running, statusText = _state.value.statusText)
    }

    @Synchronized
    fun clearAllHistory() {
        closeLogWriter()
        resetInMemory()
        recentLogs.clear()
        isPaused = false
        currentEtaText = ""
        listOf(deletedListFile, resultsCsvFile, resultsJsonFile, checkpointFile, logFile).forEach {
            runCatching { if (it.exists()) it.delete() }
        }
        publishState(running = false, statusText = "已清除全部历史缓存与断点")
    }

    @Synchronized
    fun addRecord(identity: FriendIdentity, record: CheckRecord, immediateFlush: Boolean = true) {
        if (record.status != CheckStatus.ERROR.label) {
            val removed = records.removeAll {
                it.displayName == record.displayName && it.status == CheckStatus.ERROR.label
            }
            if (removed) {
                recomputeCounts()
            }
            processedKeys.add(identity.uniqueKey)
            processedDisplayNames.add(identity.displayName)
            processedDisplayNames.add(identity.displayName.lowercase())
        }
        appendRecordInternal(record)
        if (immediateFlush) {
            flush()
        }
        publishState(running = _state.value.running, statusText = _state.value.statusText)
    }

    @Synchronized
    fun flush() {
        outputDir.mkdirs()
        flushLogWriter()

        // 1. 完整 CSV（UTF-8 BOM）
        val csvBuilder = StringBuilder(records.size * 96 + 128)
        csvBuilder.append("\uFEFFfriend_id,display_name,wechat_id,status,evidence,checked_at,attempts,error_detail\n")
        for (r in records) {
            csvBuilder.append(csvEscape(r.friendId)).append(',')
                .append(csvEscape(r.displayName)).append(',')
                .append(csvEscape(r.wechatId)).append(',')
                .append(csvEscape(r.status)).append(',')
                .append(csvEscape(r.evidence)).append(',')
                .append(csvEscape(r.checkedAt)).append(',')
                .append(r.attempts).append(',')
                .append(csvEscape(r.errorDetail)).append('\n')
        }
        atomicWriteText(resultsCsvFile, csvBuilder.toString())

        // 2. 被单删好友名单
        val delBuilder = StringBuilder(deletedRecords.size * 80 + 128)
        delBuilder.append("# 微信被单删好友名单（更新时间: ${nowStr()}，共 ${deletedRecords.size} 人）\n")
        delBuilder.append("# 格式: 好友标识 | 判定状态 | 判定依据 | 检测时间\n\n")
        for (r in deletedRecords) {
            delBuilder.append(r.friendId).append(" | ")
                .append(r.status).append(" | ")
                .append(r.evidence).append(" | ")
                .append(r.checkedAt).append('\n')
        }
        atomicWriteText(deletedListFile, delBuilder.toString())

        // 3. JSON 报告
        val root = JSONObject().apply {
            put("started_at", startedAt)
            put("updated_at", nowStr())
            put("device", JSONObject(deviceInfo))
            put("summary", JSONObject().apply {
                put(CheckStatus.NORMAL.label, normalCount)
                put(CheckStatus.DELETED.label, deletedCount)
                put(CheckStatus.ABNORMAL.label, abnormalCount)
                put(CheckStatus.SKIPPED.label, skippedCount)
                put(CheckStatus.ERROR.label, errorCount)
                put("总计", records.size)
            })
            put("deleted_friends", JSONArray().apply { deletedRecords.forEach { put(recordToJson(it)) } })
            put("records", JSONArray().apply { records.forEach { put(recordToJson(it)) } })
        }
        atomicWriteText(resultsJsonFile, root.toString())

        // 4. 断点文件
        flushCheckpointOnly()
    }

    private fun flushCheckpointOnly() {
        outputDir.mkdirs()
        val ckpt = JSONObject().apply {
            put("updated_at", nowStr())
            put("total_contacts_count", totalContactsCount)
            put("processed_keys", JSONArray(processedKeys.sorted()))
            put("processed_display_names", JSONArray(processedDisplayNames.sorted()))
        }
        atomicWriteText(checkpointFile, ckpt.toString())
    }

    private fun atomicWriteText(target: File, content: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(content, Charsets.UTF_8)
            runCatching { tmp.delete() }
        }
    }

    private fun resetInMemory() {
        records.clear()
        deletedRecords.clear()
        processedKeys.clear()
        processedDisplayNames.clear()
        totalContactsCount = 0
        normalCount = 0
        deletedCount = 0
        abnormalCount = 0
        skippedCount = 0
        errorCount = 0
    }

    private fun appendRecordInternal(rec: CheckRecord) {
        records.add(rec)
        when (rec.status) {
            CheckStatus.NORMAL.label -> normalCount++
            CheckStatus.DELETED.label -> {
                deletedCount++
                deletedRecords.add(rec)
            }
            CheckStatus.ABNORMAL.label -> abnormalCount++
            CheckStatus.SKIPPED.label -> skippedCount++
            CheckStatus.ERROR.label -> errorCount++
        }
    }

    private fun recomputeCounts() {
        normalCount = 0
        deletedCount = 0
        abnormalCount = 0
        skippedCount = 0
        errorCount = 0
        deletedRecords.clear()
        for (rec in records) {
            when (rec.status) {
                CheckStatus.NORMAL.label -> normalCount++
                CheckStatus.DELETED.label -> {
                    deletedCount++
                    deletedRecords.add(rec)
                }
                CheckStatus.ABNORMAL.label -> abnormalCount++
                CheckStatus.SKIPPED.label -> skippedCount++
                CheckStatus.ERROR.label -> errorCount++
            }
        }
    }

    private fun getOrOpenLogWriter(): BufferedWriter {
        logWriter?.let { return it }
        outputDir.mkdirs()
        val writer = BufferedWriter(OutputStreamWriter(FileOutputStream(logFile, true), Charsets.UTF_8), 8192)
        logWriter = writer
        return writer
    }

    private fun flushLogWriter() {
        runCatching { logWriter?.flush() }
    }

    private fun closeLogWriter() {
        runCatching { logWriter?.close() }
        logWriter = null
    }

    private fun recordToJson(r: CheckRecord): JSONObject = JSONObject().apply {
        put("friend_id", r.friendId)
        put("display_name", r.displayName)
        put("wechat_id", r.wechatId)
        put("status", r.status)
        put("evidence", r.evidence)
        put("checked_at", r.checkedAt)
        put("attempts", r.attempts)
        put("error_detail", r.errorDetail)
    }

    private fun csvEscape(value: String): String {
        val escaped = value.replace("\"", "\"\"")
        return if (escaped.contains(',') || escaped.contains('"') || escaped.contains('\n')) "\"$escaped\"" else escaped
    }

    private fun publishState(running: Boolean, statusText: String) {
        _state.value = RuntimeSnapshotState(
            running = running,
            paused = isPaused,
            statusText = statusText,
            etaText = currentEtaText,
            totalContactsCount = totalContactsCount,
            totalCount = records.size,
            normalCount = normalCount,
            deletedCount = deletedCount,
            abnormalCount = abnormalCount,
            skippedCount = skippedCount,
            errorCount = errorCount,
            deletedRecords = deletedRecords.toList(),
            recentLogs = recentLogs.toList(),
            outputDirPath = outputDir.absolutePath
        )
    }

    companion object {
        private const val LOG_RING_CAPACITY = 200
        private const val LOG_PUBLISH_THROTTLE_MS = 250L
    }
}
