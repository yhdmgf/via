package com.bvp.patcher

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * 改包名（共存版）。
 *
 * 只动二进制 AndroidManifest.xml 里的三处字符串：
 *   1. manifest 的 package 属性
 *   2. provider 的 authorities（不以旧包名开头会和原版撞车，装不上）
 *   3. <permission> 的 name
 * 组件名（android:name="mark.via.Shell" 这种）**绝对不能改**，
 * 它们是 dex 里真实存在的类名，改了就会 ClassNotFound。
 *
 * 实现方式是重写字符串池：所有属性索引保持不变，只替换池里的文本，
 * 因此不会破坏 AXML 的其它结构。Via 清单里组件名都是全限定名，
 * 所以只改 package 属性是安全的。
 */
object ManifestRenamer {

    private const val ATTR_NONE = 0xFFFFFFFF.toInt()

    /** 把 apk 里的包名换成 newPkg，输出到 out。 */
    fun rename(apk: File, newPkg: String, out: File, log: (String) -> Unit): File? {
        val manifestBytes = runCatching { readEntry(apk, "AndroidManifest.xml") }.getOrNull()
        if (manifestBytes == null || manifestBytes.isEmpty()) {
            log("改包名失败：apk 里没有 AndroidManifest.xml")
            return null
        }
        val oldPkg = runCatching { packageOf(manifestBytes) }.getOrNull()
        if (oldPkg == null) {
            log("改包名失败：读不到原始 package 属性")
            return null
        }
        if (oldPkg == newPkg) {
            log("包名没有变化，跳过改写")
            return apk
        }
        val renamed = runCatching { rewrite(manifestBytes, oldPkg, newPkg) }.getOrElse { e ->
            log("改包名失败：${e.javaClass.simpleName} ${e.message}")
            return null
        } ?: return null

        log("包名：$oldPkg → $newPkg（改写 ${renamed.second.size} 处）")
        renamed.second.forEach { log("  · $it") }

        return runCatching {
            out.parentFile?.mkdirs()
            writeApk(apk, out, renamed.first)
            out
        }.getOrElse { e ->
            log("写出改名后的 apk 失败：${e.javaClass.simpleName} ${e.message}")
            null
        }
    }

    // ---------------- AXML ----------------

    private class Pool(
        val start: Int,
        val end: Int,
        val count: Int,
        val styleCount: Int,
        val utf8: Boolean,
        val strings: List<String>
    )

    private data class Attr(
        val elem: Int,
        val name: Int,
        val valueIndex: Int
    )

    private fun u8(b: ByteArray, p: Int) = b[p].toInt() and 0xff

    /** 小端 16 位：AXML 的块头（type/headerSize）和元素属性区（attributeStart/Size/Count）都是小端。 */
    private fun u16(b: ByteArray, p: Int) = (b[p].toInt() and 0xff) or ((b[p + 1].toInt() and 0xff) shl 8)

    private fun u32(b: ByteArray, p: Int) = ByteBuffer.wrap(b, p, 4).order(ByteOrder.LITTLE_ENDIAN).int

    private fun packageOf(manifest: ByteArray): String? {
        val pool = parsePool(manifest) ?: return null
        val attrs = walk(manifest, pool)
        for (a in attrs) {
            if (nameOf(pool, a.name) == "package") return valueOf(pool, a)
        }
        return null
    }

    private fun nameOf(pool: Pool, idx: Int) = pool.strings.getOrNull(idx) ?: ""
    private fun valueOf(pool: Pool, a: Attr) = pool.strings.getOrNull(a.valueIndex) ?: ""

    private fun parsePool(b: ByteArray): Pool? {
        if (b.size < 8) return null
        var off = 8
        while (off + 8 <= b.size) {
            val type = u16(b, off)
            val headerSize = u16(b, off + 2)
            val size = u32(b, off + 4)
            if (size <= 0) return null
            if (type == 0x0001) {
                val count = u32(b, off + 8)
                val styleCount = u32(b, off + 12)
                val flags = u32(b, off + 16)
                val stringsStart = u32(b, off + 20)
                val utf8 = (flags and 0x100) != 0
                val base = off + stringsStart
                val strings = ArrayList<String>(count)
                for (i in 0 until count) {
                    val rel = u32(b, off + headerSize + 4 * i)
                    var p = base + rel
                    if (p >= b.size) { strings.add(""); continue }
                    if (utf8) {
                        var c = u8(b, p); p += 1
                        if (c and 0x80 != 0) { c = ((c and 0x7f) shl 8) or u8(b, p); p += 1 }
                        var n = u8(b, p); p += 1
                        if (n and 0x80 != 0) { n = ((n and 0x7f) shl 8) or u8(b, p); p += 1 }
                        val end = minOf(p + n, b.size)
                        strings.add(String(b, p, end - p, Charsets.UTF_8))
                    } else {
                        var n = u16(b, p); p += 2
                        if (n and 0x8000 != 0) { n = ((n and 0x7fff) shl 16) or u16(b, p); p += 2 }
                        val end = minOf(p + n * 2, b.size)
                        strings.add(String(b, p, end - p, Charsets.UTF_16LE))
                    }
                }
                return Pool(off, off + size, count, styleCount, utf8, strings)
            }
            off += size
        }
        return null
    }

    private fun walk(b: ByteArray, pool: Pool): List<Attr> {
        val out = ArrayList<Attr>(256)
        var off = 8
        while (off + 8 <= b.size) {
            val type = u16(b, off)
            val headerSize = u16(b, off + 2)
            val size = u32(b, off + 4)
            if (size <= 0) break
            if (type == 0x0102) {
                val e = off + headerSize
                if (e + 20 > b.size) break
                val name = u32(b, e + 4)
                val attrStart = u16(b, e + 8)
                val attrSize = u16(b, e + 10)
                val attrCount = u16(b, e + 12)
                for (i in 0 until attrCount) {
                    val p = e + attrStart + i * attrSize
                    if (p + 20 > b.size) break
                    val ans = u32(b, p + 4)
                    val raw = u32(b, p + 8)
                    val dtype = u8(b, p + 15)
                    val data = u32(b, p + 16)
                    val valueIndex = if (raw != ATTR_NONE) raw else if (dtype == 0x03) data else ATTR_NONE
                    if (valueIndex != ATTR_NONE) {
                        out.add(Attr(name, ans, valueIndex))
                    }
                }
            }
            off += size
        }
        return out
    }

    /** 返回改好的清单字节 + 改动条数说明。 */
    private fun rewrite(manifest: ByteArray, oldPkg: String, newPkg: String): Pair<ByteArray, List<String>>? {
        val pool = parsePool(manifest) ?: return null
        val attrs = walk(manifest, pool)
        val strings = pool.strings.toMutableList()
        val notes = ArrayList<String>()

        for (a in attrs) {
            val attrName = nameOf(pool, a.name)
            val elemName = nameOf(pool, a.elem)
            val current = strings.getOrNull(a.valueIndex) ?: continue
            val replaced = when {
                attrName == "package" && current == oldPkg -> current
                attrName == "authorities" && (current == oldPkg || current.startsWith("$oldPkg.")) -> current
                attrName == "name" && elemName == "permission" &&
                    (current == oldPkg || current.startsWith("$oldPkg.")) -> current
                else -> continue
            }
            if (replaced.isNotEmpty()) {
                val next = current.replaceFirst(oldPkg, newPkg)
                if (next != current) {
                    strings[a.valueIndex] = next
                    notes.add("$attrName: $current → $next")
                }
            }
        }

        val newPool = buildPool(strings, pool.utf8, pool.styleCount)
        val out = ByteArrayOutputStream(manifest.size + 256)
        out.write(manifest, 0, 8)                    // 文件头（大小稍后回填）
        out.write(newPool)
        out.write(manifest, pool.end, manifest.size - pool.end)

        val bytes = out.toByteArray()
        if (bytes.size < 8) return null
        ByteBuffer.wrap(bytes, 4, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(bytes.size)
        return bytes to notes
    }

    private fun buildPool(strings: List<String>, utf8: Boolean, styleCount: Int): ByteArray {
        val data = ByteArrayOutputStream()
        val offsets = IntArray(strings.size)
        for ((i, s) in strings.withIndex()) {
            offsets[i] = data.size()
            if (utf8) {
                val raw = s.toByteArray(Charsets.UTF_8)
                val chars = s.toByteArray(Charsets.UTF_16LE).size / 2
                if (chars > 0x7f) {
                    data.write((((chars shr 8) and 0x7f) or 0x80)); data.write(chars and 0xff)
                } else {
                    data.write(chars)
                }
                if (raw.size > 0x7f) {
                    data.write((((raw.size shr 8) and 0x7f) or 0x80)); data.write(raw.size and 0xff)
                } else {
                    data.write(raw.size)
                }
                data.write(raw)
                data.write(0)
            } else {
                val raw = s.toByteArray(Charsets.UTF_16LE)
                val n = raw.size / 2
                if (n > 0x7fff) {
                    val hi = 0x8000 or ((n shr 16) and 0x7fff)
                    data.write(hi and 0xff); data.write((hi shr 8) and 0xff)
                    data.write(n and 0xff); data.write((n shr 8) and 0xff)
                } else {
                    data.write(n and 0xff); data.write((n shr 8) and 0xff)
                }
                data.write(raw)
                data.write(0); data.write(0)
            }
        }
        while (data.size() % 4 != 0) data.write(0)

        val dataBytes = data.toByteArray()
        val stringsStart = 28 + 4 * strings.size + 4 * styleCount
        val size = stringsStart + dataBytes.size
        val buf = ByteArrayOutputStream(size)
        fun w16(v: Int) { buf.write(v and 0xff); buf.write((v shr 8) and 0xff) }
        fun w32(v: Int) { buf.write(v and 0xff); buf.write((v shr 8) and 0xff); buf.write((v shr 16) and 0xff); buf.write((v shr 24) and 0xff) }
        w16(0x0001); w16(28); w32(size)
        w32(strings.size); w32(styleCount); w32(if (utf8) 0x100 else 0)
        w32(stringsStart); w32(if (styleCount == 0) 0 else stringsStart + dataBytes.size)
        for (o in offsets) w32(o)
        buf.write(dataBytes)
        return buf.toByteArray()
    }

    // ---------------- zip ----------------

    private fun readEntry(apk: File, name: String): ByteArray? = ZipFile(apk).use { zip ->
        val e = zip.getEntry(name) ?: return null
        zip.getInputStream(e).use { it.readBytes() }
    }

    /** 原样搬运所有条目（保持压缩方式），只替换清单，并丢掉旧签名。 */
    private fun writeApk(src: File, dst: File, newManifest: ByteArray) {
        dst.delete()
        ZipFile(src).use { zip ->
            ZipOutputStream(dst.outputStream().buffered()).use { out ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement()
                    if (e.isDirectory) continue
                    val n = e.name
                    if (n.startsWith("META-INF/") &&
                        (n.endsWith(".SF") || n.endsWith(".RSA") || n.endsWith(".DSA") || n.endsWith(".EC"))
                    ) continue
                    if (n == "AndroidManifest.xml") continue

                    val bytes = zip.getInputStream(e).use { it.readBytes() }
                    val ne = ZipEntry(n)
                    ne.time = e.time
                    if (e.method == ZipEntry.STORED) {
                        val crc = CRC32().apply { update(bytes) }
                        ne.method = ZipEntry.STORED
                        ne.size = bytes.size.toLong()
                        ne.compressedSize = bytes.size.toLong()
                        ne.crc = crc.value
                    } else {
                        ne.method = ZipEntry.DEFLATED
                    }
                    out.putNextEntry(ne)
                    out.write(bytes)
                    out.closeEntry()
                }
                val me = ZipEntry("AndroidManifest.xml")
                me.method = ZipEntry.DEFLATED
                me.time = 0L
                out.putNextEntry(me)
                out.write(newManifest)
                out.closeEntry()
            }
        }
    }
}