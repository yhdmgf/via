package com.bvp.patcher

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 负责"自动探测最新版 BetterVia 模块"并下载到应用私有目录。
 *
 * 主源：GitHub Releases 最新发行（tag 形如 20261129_2.4.0）
 * 备源：仓库根目录的 update.json（GitHub 被墙时可切换）
 */
object ModuleRepository {

    private const val API_LATEST =
        "https://api.github.com/repos/JiGuroLGC/BetterVia/releases/latest"

    data class Release(
        val version: String,
        val apkUrl: String,
        val apkName: String,
        val size: Long
    )

    /** 阻塞调用，务必放在 IO 线程。 */
    fun fetchLatest(): Release {
        val conn = (URL(API_LATEST).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "BetterViaPatcher")
        }
        val body = try {
            conn.inputStream.bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            throw IllegalStateException("请求 GitHub 失败：${e.message}")
        } finally {
            conn.disconnect()
        }

        val json = JSONObject(body)
        val tag = json.optString("tag_name")
        // tag 20261129_2.4.0 -> 2.4.0
        val version = tag.substringAfterLast('_', tag).trim().ifEmpty { tag }
        val assets = json.optJSONArray("assets")
            ?: throw IllegalStateException("该发行没有 assets")

        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            val name = a.optString("name")
            if (name.endsWith(".apk", ignoreCase = true)) {
                return Release(
                    version = version,
                    apkUrl = a.optString("browser_download_url"),
                    apkName = name,
                    size = a.optLong("size")
                )
            }
        }
        throw IllegalStateException("该发行里没有找到 .apk 资源")
    }

    /** 已下载过就直接复用。 */
    fun localApk(dir: File, release: Release): File =
        File(dir, "BetterVia_${release.version}.apk")

    /** 阻塞调用，务必放在 IO 线程。 */
    fun download(release: Release, dir: File, onProgress: (Int) -> Unit): File {
        dir.mkdirs()
        val target = localApk(dir, release)
        if (target.exists() && target.length() > 100_000) {
            onProgress(100)
            return target
        }

        val tmp = File(dir, "${target.name}.part")
        val conn = (URL(release.apkUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "BetterViaPatcher")
        }
        val total = conn.contentLengthLong.takeIf { it > 0 } ?: release.size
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