package com.realcheck.wechat.update

import com.realcheck.wechat.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class UpdateInfo(
    val hasUpdate: Boolean,
    val latestVersion: String,
    val currentVersion: String,
    val releaseNotes: String,
    val downloadUrl: String,
    val releasePageUrl: String
)

object AppUpdateChecker {

    const val REPO_OWNER = "fayfoxcat"
    const val REPO_NAME = "real-friend"
    const val REPO_URL = "https://github.com/$REPO_OWNER/$REPO_NAME"
    private const val LATEST_RELEASE_API = "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/latest"

    suspend fun checkLatest(): Result<UpdateInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val current = BuildConfig.VERSION_NAME
            val conn = (URL(LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "RealFriend/$current")
            }
            try {
                val code = conn.responseCode
                if (code == 404) {
                    return@runCatching UpdateInfo(
                        hasUpdate = false,
                        latestVersion = current,
                        currentVersion = current,
                        releaseNotes = "",
                        downloadUrl = REPO_URL,
                        releasePageUrl = REPO_URL
                    )
                }
                if (code !in 200..299) {
                    throw IllegalStateException("GitHub API 返回状态码 $code")
                }
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val json = JSONObject(body)
                val tagName = json.optString("tag_name", current).trim()
                val latest = tagName.removePrefix("v").removePrefix("V")
                val htmlUrl = json.optString("html_url", REPO_URL).ifBlank { REPO_URL }
                val notes = json.optString("body", "").trim()

                var apkUrl = htmlUrl
                val assets = json.optJSONArray("assets")
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val asset = assets.getJSONObject(i)
                        val name = asset.optString("name", "")
                        val url = asset.optString("browser_download_url", "")
                        if (name.endsWith(".apk", ignoreCase = true) && url.isNotBlank()) {
                            apkUrl = url
                            break
                        }
                    }
                }

                UpdateInfo(
                    hasUpdate = compareSemver(latest, current) > 0,
                    latestVersion = latest,
                    currentVersion = current,
                    releaseNotes = notes,
                    downloadUrl = apkUrl,
                    releasePageUrl = htmlUrl
                )
            } finally {
                conn.disconnect()
            }
        }
    }

    internal fun compareSemver(remote: String, local: String): Int {
        val rParts = remote.split(".").map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val lParts = local.split(".").map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val maxLen = maxOf(rParts.size, lParts.size)
        for (i in 0 until maxLen) {
            val rv = rParts.getOrElse(i) { 0 }
            val lv = lParts.getOrElse(i) { 0 }
            if (rv != lv) return rv.compareTo(lv)
        }
        return 0
    }
}
