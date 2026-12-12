package com.bvp.patcher

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 检查本工具自身是否有新版本：读 yhdmgf/via 的 Releases，
 * 取 tag、更新日志（release body）与 APK 资产地址。
 */
object UpdateChecker {

    private const val API_LATEST = "https://api.github.com/repos/yhdmgf/via/releases/latest"
    private const val UA = "BetterViaPatcher"

    data class Info(
        val version: String,
        val notes: String,
        val apkUrl: String?,
        val apkName: String?
    )

    /** 阻塞调用，放 IO 线程。取不到就返回 null。 */
    fun latest(): Info? = runCatching {
        val conn = (URL(API_LATEST).openConnection() as HttpURLConnection).apply {
            connectTimeout = 12_000
            readTimeout = 15_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", UA)
        }
        val body = try {
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
        val json = JSONObject(body)
        val tag = json.optString("tag_name").trim()
        val version = tag.removePrefix("v").removePrefix("V").ifEmpty { tag }
        val notes = json.optString("body").trim()
        var url: String? = null
        var name: String? = null
        json.optJSONArray("assets")?.let { assets ->
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                val n = a.optString("name")
                if (n.endsWith(".apk", ignoreCase = true)) {
                    url = a.optString("browser_download_url")
                    name = n
                    break
                }
            }
        }
        Info(version, notes, url, name)
    }.getOrNull()

    /** 版本号比较：a 比 b 新返回 true。 */
    fun isNewer(a: String, b: String): Boolean {
        val pa = a.split('.', '-', '+').mapNotNull { it.toIntOrNull() }
        val pb = b.split('.', '-', '+').mapNotNull { it.toIntOrNull() }
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrElse(i) { 0 }
            val y = pb.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }
}