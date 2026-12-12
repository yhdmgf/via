package com.bvp.patcher

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 负责"列出 BetterVia 模块的历史版本"并下载到应用私有目录。
 *
 * 主源：GitHub Releases API（per_page=100，可分页）
 * 备源：GitHub 网页（API 被限流或被墙时），只给最新一版
 */
object ModuleRepository {

    private const val REPO = "JiGuroLGC/BetterVia"
    private const val UA = "BetterViaPatcher"
    private const val API = "https://api.github.com/repos/$REPO/releases"

    /** 一个可选版本。 */
    data class VersionItem(
        val tag: String,
        val version: String,
        val notes: String,
        val apkUrl: String,
        val apkName: String,
        val size: Long,
        val published: String
    )

    /** 兼容旧调用：只要最新一版。 */
    fun fetchLatest(): VersionItem = fetchReleases(1).firstOrNull()
        ?: throw IllegalStateException("该仓库还没有发行版本")

    /**
     * 拉取一页版本（每页最多 100 个）。
     * 阻塞调用，务必放在 IO 线程。API 失败时退回网页解析（只有第一页）。
     */
    fun fetchReleases(page: Int, perPage: Int = 100): List<VersionItem> {
        val byApi = runCatching { fetchByApi(page, perPage) }.getOrNull()
        if (!byApi.isNullOrEmpty()) return byApi
        if (page > 1) return emptyList()
        return listOf(fetchByWeb())
    }

    private fun fetchByApi(page: Int, perPage: Int): List<VersionItem> {
        val body = getText("$API?per_page=$perPage&page=$page", mapOf("Accept" to "application/vnd.github+json"))
        val arr = JSONArray(body)
        val list = ArrayList<VersionItem>(arr.length())
        for (i in 0 until arr.length()) {
            val item = parse(arr.getJSONObject(i)) ?: continue
            list.add(item)
        }
        if (list.isEmpty()) throw IllegalStateException("这一页没有可用版本")
        return list
    }

    private fun parse(json: JSONObject): VersionItem? {
        val tag = json.optString("tag_name").ifBlank { return null }
        // tag 20261129_2.4.0 -> 2.4.0
        val version = tag.substringAfterLast('_', tag).trim().ifEmpty { tag }
        val assets = json.optJSONArray("assets") ?: return null
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            val name = a.optString("name")
            if (name.endsWith(".apk", ignoreCase = true)) {
                return VersionItem(
                    tag = tag,
                    version = version,
                    notes = json.optString("body").trim(),
                    apkUrl = a.optString("browser_download_url"),
                    apkName = name,
                    size = a.optLong("size"),
                    published = json.optString("published_at")
                )
            }
        }
        return null
    }

    /** 网页兜底：从 releases/latest 的跳转地址拿到 tag，再解析资产列表页。 */
    private fun fetchByWeb(): VersionItem {
        val conn = (URL("https://github.com/$REPO/releases/latest").openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            instanceFollowRedirects = false
            setRequestProperty("User-Agent", UA)
        }
        val location = conn.headerFields["Location"]?.firstOrNull()
            ?: conn.getHeaderField("Location")
            ?: throw IllegalStateException("拿不到最新版本跳转地址")
        conn.disconnect()
        val tag = location.trimEnd('/').substringAfterLast("/tag/", "")
        if (tag.isBlank()) throw IllegalStateException("最新版本标签解析失败：$location")
        val version = tag.substringAfterLast('_', tag).trim().ifEmpty { tag }

        val html = getText("https://github.com/$REPO/releases/expanded_assets/$tag")
        val m = Regex("href=\"([^\"]+\\.apk)\"").find(html)
            ?: throw IllegalStateException("资产列表里没找到 apk")
        val href = m.groupValues[1]
        val url = if (href.startsWith("http")) href else "https://github.com$href"
        return VersionItem(
            tag = tag,
            version = version,
            notes = "",
            apkUrl = url,
            apkName = url.substringAfterLast('/'),
            size = 0,
            published = ""
        )
    }

    private fun getText(url: String, headers: Map<String, String> = emptyMap()): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 25_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", UA)
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    /** 已下载过就直接复用。 */
    fun localApk(dir: File, version: String): File = File(dir, "BetterVia_$version.apk")

    /** 阻塞调用，务必放在 IO 线程。 */
    fun download(item: VersionItem, dir: File, onProgress: (Int) -> Unit): File {
        dir.mkdirs()
        val target = localApk(dir, item.version)
        if (target.exists() && target.length() > 100_000) {
            onProgress(100)
            return target
        }

        val tmp = File(dir, "${target.name}.part")
        val conn = (URL(item.apkUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", UA)
        }
        val total = conn.contentLengthLong.takeIf { it > 0 } ?: item.size.takeIf { it > 0 } ?: 0L
        conn.inputStream.use { input ->
            FileOutputStream(tmp).use { output ->
                val buf = ByteArray(64 * 1024)
                var read: Int
                var written = 0L
                while (input.read(buf).also { read = it } > 0) {
                    output.write(buf, 0, read)
                    written += read
                    if (total > 0) onProgress(((written * 100) / total).toInt())
                }
                output.flush()
            }
        }
        conn.disconnect()
        if (tempIsBroken(tmp)) {
            tmp.delete()
            throw IllegalStateException("模块下载不完整，请重试")
        }
        tmp.renameTo(target)
        onProgress(100)
        return target
    }

    private fun tempIsBroken(f: File) = !f.exists() || f.length() < 100_000
}