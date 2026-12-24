package com.realcheck.wechat.checker

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ResultRepository(context: Context) {

    val outputDir: File = File(context.getExternalFilesDir(null) ?: context.filesDir, "WeChatFriendChecker").apply {
        mkdirs()
    }
    val deletedListFile = File(outputDir, "deleted_friends.txt")
    val resultsCsvFile = File(outputDir, "check_results.csv")
    val resultsJsonFile = File(outputDir, "check_results.json")
    val checkpointFile = File(outputDir, "checkpoint.json")
    val logFile = File(outputDir, "wechat_checker.log")

    private val records = mutableListOf<CheckRecord>()
    val processedKeys = linkedSetOf<String>()
    val processedDisplayNames = linkedSetOf<String>()
    private val recentLogs = ArrayDeque<String>()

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
    fun nowStr(): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())

    @Synchronized
    fun setDeviceInfo(info: Map<String, String>) {
        deviceInfo = info
    }

    @Synchronized
    fun setTotalContactsCount(count: Int) {
        if (count > 0) {
            totalContactsCount = count
            flush()
            publishState(running = _state.value.running, statusText = _state.value.statusText)
        }
    }

    @Synchronized
    fun setEtaText(eta: String) {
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
            outputDir.mkdirs()
            logFile.appendText(line + "\n", Charsets.UTF_8)
        }
        recentLogs.addLast(line)
        while (recentLogs.size > 300) {
            recentLogs.removeFirst()
        }
        publishState(running = _state.value.running, statusText = _state.value.statusText)
    }

    @Synchronized
    fun loadCheckpoint() {
        records.clear()
        processedKeys.clear()
        processedDisplayNames.clear()
        totalContactsCount = 0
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
                        records.add(
                            CheckRecord(
                                friendId = o.optString("friend_id"),
                                displayName = o.optString("display_name"),
                                wechatId = o.optString("wechat_id"),
                                status = o.optString("status"),
                                evidence = o.optString("evidence"),
                                checkedAt = o.optString("checked_at"),
                                attempts = o.optInt("attempts", 1),
                                errorDetail = o.optString("error_detail")
                            )
                        )
                    }
                }
            }
            log("INFO", "已加载断点续检记录: 已处理标识 ${processedKeys.size} 个，历史记录 ${records.size} 条")
        }.onFailure {
            log("WARN", "读取断点文件失败，将从空状态开始: ${it.message}")
        }
        publishState(running = _state.value.running, statusText = _state.value.statusText)
    }

    @Synchronized
    fun clearAllHistory() {
        records.clear()
        processedKeys.clear()
        processedDisplayNames.clear()
        recentLogs.clear()
        totalContactsCount = 0
        isPaused = false
        currentEtaText = ""
        listOf(deletedListFile, resultsCsvFile, resultsJsonFile, checkpointFile, logFile).forEach {
            runCatching { if (it.exists()) it.delete() }
        }
        publishState(running = false, statusText = "已清除全部历史缓存与断点")
    }

    @Synchronized
    fun addRecord(identity: FriendIdentity, record: CheckRecord) {
        if (record.status != CheckStatus.ERROR.label) {
            records.removeAll { it.displayName == record.displayName && it.status == CheckStatus.ERROR.label }
            processedKeys.add(identity.uniqueKey)
            processedDisplayNames.add(identity.displayName)
            processedDisplayNames.add(identity.displayName.lowercase())
        }
        records.add(record)
        flush()
        publishState(running = _state.value.running, statusText = _state.value.statusText)
    }

    @Synchronized
    fun flush() {
        outputDir.mkdirs()

        // 1. 保存完整 CSV（UTF-8 BOM）
        val csvBuilder = StringBuilder()
        csvBuilder.append("\uFEFFfriend_id,display_name,wechat_id,status,evidence,checked_at,attempts,error_detail\n")
        for (r in records) {
            csvBuilder.append(
                listOf(
                    r.friendId, r.displayName, r.wechatId, r.status,
                    r.evidence, r.checkedAt, r.attempts.toString(), r.errorDetail
                ).joinToString(",") { csvEscape(it) }
            ).append('\n')
        }
        resultsCsvFile.writeText(csvBuilder.toString(), Charsets.UTF_8)

        // 2. 保存被单删好友名单
        val deleted = records.filter { it.status == CheckStatus.DELETED.label }
        val delBuilder = StringBuilder()
        delBuilder.append("# 微信被单删好友名单（更新时间: ${nowStr()}，共 ${deleted.size} 人）\n")
        delBuilder.append("# 格式: 好友标识 | 判定状态 | 判定依据 | 检测时间\n\n")
        for (r in deleted) {
            delBuilder.append("${r.friendId} | ${r.status} | ${r.evidence} | ${r.checkedAt}\n")
        }
        deletedListFile.writeText(delBuilder.toString(), Charsets.UTF_8)

        // 3. 保存 JSON 报告
        val root = JSONObject().apply {
            put("started_at", startedAt)
            put("updated_at", nowStr())
            put("device", JSONObject(deviceInfo))
            put("summary", JSONObject().apply {
                put(CheckStatus.NORMAL.label, records.count { it.status == CheckStatus.NORMAL.label })
                put(CheckStatus.DELETED.label, deleted.size)
                put(CheckStatus.ABNORMAL.label, records.count { it.status == CheckStatus.ABNORMAL.label })
                put(CheckStatus.SKIPPED.label, records.count { it.status == CheckStatus.SKIPPED.label })
                put(CheckStatus.ERROR.label, records.count { it.status == CheckStatus.ERROR.label })
                put("总计", records.size)
            })
            put("deleted_friends", JSONArray().apply { deleted.forEach { put(recordToJson(it)) } })
            put("records", JSONArray().apply { records.forEach { put(recordToJson(it)) } })
        }
        resultsJsonFile.writeText(root.toString(2), Charsets.UTF_8)

        // 4. 保存断点文件
        val ckpt = JSONObject().apply {
            put("updated_at", nowStr())
            put("total_contacts_count", totalContactsCount)
            put("processed_keys", JSONArray(processedKeys.sorted()))
            put("processed_display_names", JSONArray(processedDisplayNames.sorted()))
        }
        checkpointFile.writeText(ckpt.toString(2), Charsets.UTF_8)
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
        val deleted = records.filter { it.status == CheckStatus.DELETED.label }
        _state.value = RuntimeSnapshotState(
            running = running,
            paused = isPaused,
            statusText = statusText,
            etaText = currentEtaText,
            totalContactsCount = totalContactsCount,
            totalCount = records.size,
            normalCount = records.count { it.status == CheckStatus.NORMAL.label },
            deletedCount = deleted.size,
            abnormalCount = records.count { it.status == CheckStatus.ABNORMAL.label },
            skippedCount = records.count { it.status == CheckStatus.SKIPPED.label },
            errorCount = records.count { it.status == CheckStatus.ERROR.label },
            deletedRecords = deleted,
            recentLogs = recentLogs.toList(),
            outputDirPath = outputDir.absolutePath
        )
    }
}
