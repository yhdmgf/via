package com.bvp.patcher

import java.io.File
import java.io.OutputStream
import java.util.Calendar
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * 自己写 zip（保留原压缩方式 + zipalign 对齐 + 可替换某个条目）。
 *
 * 为什么不能用 java.util.zip.ZipOutputStream：它不做对齐。
 * targetSdk >= 30 的包，resources.arsc 必须 **未压缩且 4 字节对齐**，
 * 否则安装直接失败（小米/HyperOS 报「安装失败(-124) 该安装包与您的系统不兼容」）。
 * 我们改名时重写了 zip，对齐一下全丢；LSPatch 又会把这种没对齐的条目原样搬进成品，
 * 所以改名版装不上、按原包名出包却能装。这里按 zipalign 规则补 extra 字段把它对齐。
 */
/** 记录已写字节数的输出流。 */
class CountingOutputStream(private val inner: OutputStream) : OutputStream() {
    var count: Long = 0L
        private set

    override fun write(b: Int) {
        inner.write(b); count++
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        inner.write(b, off, len); count += len
    }

    override fun flush() = inner.flush()
    override fun close() = inner.close()
}

object ApkZip {

    private const val ALIGN_DEFAULT = 4
    private const val ALIGN_LIB = 16384          // Android 15 的 16KB page size
    private const val EXTRA_ID = 0xD935          // zipalign 用的对齐 extra 字段 id

    private class Record(
        val name: String,
        val method: Int,
        val crc: Long,
        val csize: Long,
        val usize: Long,
        val dosTime: Int,
        val dosDate: Int,
        val offset: Long
    )

    /**
     * 把 src 重写成 dst：逐条搬运（保持压缩方式），replace 里的条目用新内容，drop 里的条目丢掉。
     * 返回 dst。
     */
    fun rewrite(
        src: File,
        dst: File,
        replace: Map<String, ByteArray> = emptyMap(),
        drop: Set<String> = emptySet()
    ): File {
        dst.parentFile?.mkdirs()
        dst.delete()

        val pending = LinkedHashMap<String, ByteArray?>()   // null = 原样搬运
        val methods = HashMap<String, Int>()
        ZipFile(src).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                if (e.isDirectory) continue
                if (e.name in drop) continue
                val replacement = replace[e.name]
                pending[e.name] = replacement
                methods[e.name] = if (replacement != null) ZipEntry.DEFLATED else e.method
            }
            for ((name, data) in replace) {
                if (!pending.containsKey(name)) {
                    pending[name] = data
                    methods[name] = ZipEntry.DEFLATED
                }
            }

            val out = CountingOutputStream(dst.outputStream().buffered(1 shl 16))
            val records = ArrayList<Record>(pending.size)
            val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
            try {
                for ((name, replacement) in pending) {
                    val raw = replacement ?: zip.getInputStream(zip.getEntry(name)).use { it.readBytes() }
                    val entry = zip.getEntry(name)
                    // resources.arsc 必须未压缩（targetSdk >= 30 的硬性要求），其余按原压缩方式
                    val method = if (name == "resources.arsc") ZipEntry.STORED
                    else (methods[name] ?: ZipEntry.DEFLATED)
                    val alignment = if (name.endsWith(".so")) ALIGN_LIB else ALIGN_DEFAULT
                    records.add(
                        writeEntry(
                            out, name, raw, method, alignment,
                            entry?.time ?: 0L, deflater
                        )
                    )
                }
            } finally {
                deflater.end()
            }
            writeCentralDirectory(out, records)
            out.flush()
            out.close()
        }
        return dst
    }

    private fun writeEntry(
        out: CountingOutputStream,
        name: String,
        data: ByteArray,
        method: Int,
        alignment: Int,
        time: Long,
        deflater: Deflater
    ): Record {
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        val crc = CRC32().apply { update(data) }.value
        val payload: ByteArray
        if (method == ZipEntry.STORED) {
            payload = data
        } else {
            deflater.reset()
            deflater.setInput(data)
            deflater.finish()
            val buf = java.io.ByteArrayOutputStream(data.size / 2 + 64)
            val chunk = ByteArray(1 shl 16)
            while (!deflater.finished()) {
                val n = deflater.deflate(chunk)
                if (n > 0) buf.write(chunk, 0, n)
            }
            payload = buf.toByteArray()
        }

        val (dosTime, dosDate) = dosDateTime(time)
        // 头部 30 + 文件名 + extra，让数据区起点按 alignment 对齐
        val base = out.count + 30 + nameBytes.size
        var extraLen = 0
        var pad = ((alignment - (base % alignment)) % alignment).toInt()
        if (pad in 1..3) pad += alignment      // extra 字段至少 4 字节
        if (pad > 0) extraLen = pad
        val extra = ByteArray(extraLen)
        if (extraLen >= 4) {
            extra[0] = (EXTRA_ID and 0xff).toByte()
            extra[1] = ((EXTRA_ID shr 8) and 0xff).toByte()
            val dlen = extraLen - 4
            extra[2] = (dlen and 0xff).toByte()
            extra[3] = ((dlen shr 8) and 0xff).toByte()
        }

        val offset = out.count
        val h = ByteArray(30)
        h[0] = 'P'.code.toByte(); h[1] = 'K'.code.toByte(); h[2] = 3; h[3] = 4
        putShort(h, 4, 20)                       // version needed
        putShort(h, 6, 0x0800)                   // flags: UTF-8 文件名
        putShort(h, 8, method)
        putShort(h, 10, dosTime)
        putShort(h, 12, dosDate)
        putInt(h, 14, crc)
        putInt(h, 18, payload.size.toLong())
        putInt(h, 22, data.size.toLong())
        putShort(h, 26, nameBytes.size)
        putShort(h, 28, extraLen)
        out.write(h)
        out.write(nameBytes)
        out.write(extra)
        out.write(payload)

        return Record(name, method, crc, payload.size.toLong(), data.size.toLong(), dosTime, dosDate, offset)
    }

    private fun writeCentralDirectory(out: CountingOutputStream, records: List<Record>) {
        val start = out.count
        for (r in records) {
            val nameBytes = r.name.toByteArray(Charsets.UTF_8)
            val h = ByteArray(46)
            h[0] = 'P'.code.toByte(); h[1] = 'K'.code.toByte(); h[2] = 1; h[3] = 2
            putShort(h, 4, 20)                    // version made by
            putShort(h, 6, 20)                    // version needed
            putShort(h, 8, 0x0800)
            putShort(h, 10, r.method)
            putShort(h, 12, r.dosTime)
            putShort(h, 14, r.dosDate)
            putInt(h, 16, r.crc)
            putInt(h, 20, r.csize)
            putInt(h, 24, r.usize)
            putShort(h, 28, nameBytes.size)
            putShort(h, 30, 0)
            putShort(h, 32, 0)
            putShort(h, 34, 0)
            putShort(h, 36, 0)
            putInt(h, 38, 0)
            putInt(h, 42, r.offset)
            out.write(h)
            out.write(nameBytes)
        }
        val end = out.count
        val e = ByteArray(22)
        e[0] = 'P'.code.toByte(); e[1] = 'K'.code.toByte(); e[2] = 5; e[3] = 6
        putShort(e, 8, records.size)
        putShort(e, 10, records.size)
        putInt(e, 12, (end - start))
        putInt(e, 16, start)
        out.write(e)
    }

    private fun dosDateTime(time: Long): Pair<Int, Int> {
        val cal = Calendar.getInstance()
        if (time > 0) cal.timeInMillis = time
        val year = if (time > 0) cal.get(Calendar.YEAR) else 1981
        val month = if (time > 0) cal.get(Calendar.MONTH) + 1 else 1
        val day = if (time > 0) cal.get(Calendar.DAY_OF_MONTH) else 1
        val hour = if (time > 0) cal.get(Calendar.HOUR_OF_DAY) else 0
        val minute = if (time > 0) cal.get(Calendar.MINUTE) else 0
        val second = if (time > 0) cal.get(Calendar.SECOND) else 0
        val t = (hour shl 11) or (minute shl 5) or (second / 2)
        val d = (((year - 1980).coerceIn(0, 127)) shl 9) or (month shl 5) or day
        return t to d
    }

    private fun putShort(b: ByteArray, at: Int, v: Int) {
        b[at] = (v and 0xff).toByte()
        b[at + 1] = ((v shr 8) and 0xff).toByte()
    }

    private fun putInt(b: ByteArray, at: Int, v: Long) {
        b[at] = (v and 0xff).toByte()
        b[at + 1] = ((v shr 8) and 0xff).toByte()
        b[at + 2] = ((v shr 16) and 0xff).toByte()
        b[at + 3] = ((v shr 24) and 0xff).toByte()
    }

    /** 列出 APK 里现有的 v1 签名文件（META-INF 下的签名块与 MANIFEST.MF）。 */
    fun signatureEntries(apk: File): Set<String> = runCatching {
        ZipFile(apk).use { zip ->
            zip.entries().asSequence().map { it.name }.filter { name ->
                name == "META-INF/MANIFEST.MF" ||
                    (name.startsWith("META-INF/") &&
                        name.substringAfterLast('.', "").uppercase() in setOf("SF", "RSA", "DSA", "EC"))
            }.toSet()
        }
    }.getOrDefault(emptySet())

    /** 检查成品：resources.arsc 是否未压缩且 4 字节对齐，.so 是否 16KB 对齐。 */
    fun inspect(apk: File): String {
        val problems = ArrayList<String>()
        val infos = ArrayList<String>()
        java.util.zip.ZipFile(apk).use { zip ->
            zip.entries().asSequence().filter { !it.isDirectory }.forEach { e ->
                when {
                    e.name == "resources.arsc" -> {
                        val aligned = isAligned(apk, e.name, ALIGN_DEFAULT)
                        if (e.method != ZipEntry.STORED) problems.add("resources.arsc 被压缩了")
                        if (!aligned) problems.add("resources.arsc 未 4 字节对齐")
                        infos.add("resources.arsc stored=${e.method == ZipEntry.STORED} aligned=$aligned")
                    }
                    e.name.endsWith(".so") && e.method == ZipEntry.STORED -> {
                        if (!isAligned(apk, e.name, ALIGN_LIB)) problems.add("${e.name} 未按 16KB 对齐")
                    }
                }
            }
        }
        return if (problems.isEmpty()) infos.joinToString("；") else problems.joinToString("；")
    }

    private fun isAligned(apk: File, name: String, alignment: Int): Boolean = runCatching {
        java.io.RandomAccessFile(apk, "r").use { raf ->
            val len = raf.length()
            var off = 0L
            val buf = ByteArray(30)
            while (off + 30 < len) {
                raf.seek(off)
                raf.readFully(buf)
                if (buf[0] != 'P'.code.toByte() || buf[1] != 'K'.code.toByte()) return@use false
                val nlen = u16(buf, 26)
                val elen = u16(buf, 28)
                val nameBytes = ByteArray(nlen)
                raf.seek(off + 30)
                raf.readFully(nameBytes)
                val entryName = String(nameBytes, Charsets.UTF_8)
                if (entryName == name) {
                    val dataOff = off + 30 + nlen + elen
                    return@use dataOff % alignment == 0L
                }
                val csize = u32(buf, 18)
                off += 30 + nlen + elen + csize
            }
            false
        }
    }.getOrDefault(false)

    private fun u16(b: ByteArray, at: Int) = (b[at].toInt() and 0xff) or ((b[at + 1].toInt() and 0xff) shl 8)
    private fun u32(b: ByteArray, at: Int): Long =
        (b[at].toLong() and 0xff) or ((b[at + 1].toLong() and 0xff) shl 8) or
            ((b[at + 2].toLong() and 0xff) shl 16) or ((b[at + 3].toLong() and 0xff) shl 24)
}
