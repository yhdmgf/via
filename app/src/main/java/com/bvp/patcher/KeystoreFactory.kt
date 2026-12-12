package com.bvp.patcher

import android.content.Context
import java.io.File
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec

/**
 * Android 系统的 KeyStore 默认类型是 BKS，而且只认 **BKS v1**；
 * LSPatch 内置的 assets/keystore 是 BKS v2，直接 load 会抛
 * `java.io.IOException: Wrong version of key store.`
 * （这就是 "Failed to register signer" 的真正原因）。
 *
 * 这里用内置的证书 + 私钥，在设备上现场写出一份 BKS v1，
 * 写完立刻用系统默认类型复读一遍做自检，只有能读出来的才交给 LSPatch。
 *
 * 用户自选的 keystore 同理：先尽量把它读出来，再转写成 BKS v1。
 * 安卓端能读的只有 PKCS12 和 BKS v1；BKS v2 / 老式 JKS 读不出来时，
 * 把每一类型的失败原因回传给界面，方便判断文件到底是什么格式。
 */
object KeystoreFactory {

    const val DEMO_ALIAS = "key0"
    const val DEMO_PASS = "123456"

    /** 内置测试签名：证书/私钥来自 assets，输出系统可读的 keystore。 */
    fun builtin(ctx: Context, outFile: File): KeystoreSpec? = runCatching {
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ctx.assets.open("sign_cert.der")) as Certificate
        val keyBytes = ctx.assets.open("sign_key.pk8").use { it.readBytes() }
        val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyBytes))
        writeReadable(key, arrayOf(cert), DEMO_ALIAS, DEMO_PASS, outFile)
    }.getOrNull()

    /** 用户自选的 keystore（p12 / jks / bks 都试一遍）转成系统可读格式。 */
    fun fromUserFile(
        src: File,
        storePass: String,
        alias: String,
        keyPass: String,
        outFile: File,
        onDetail: (String) -> Unit = {}
    ): KeystoreSpec? {
        onDetail("keystore 格式探测：${describeHeader(src)}")
        val pair = readAny(src, storePass, keyPass, alias, onDetail) ?: return null
        val useAlias = if (alias.isBlank()) DEMO_ALIAS else alias
        val usePass = keyPass.ifBlank { storePass }
        return writeReadable(pair.first, pair.second, useAlias, usePass, outFile)
            ?: run {
                onDetail("转换失败：私钥/证书无法写成系统可读的 BKS v1")
                null
            }
    }

    /** 文件头识别，纯提示用途。 */
    private fun describeHeader(src: File): String = runCatching {
        val head = ByteArray(12)
        val n = src.inputStream().use { it.read(head) }
        if (n < 8) return@runCatching "文件过小（$n 字节）"
        val magic = (0..3).joinToString("") { "%02x".format(head[it]) }
        val ver = ((head[4].toInt() and 0xff) shl 24) or ((head[5].toInt() and 0xff) shl 16) or
            ((head[6].toInt() and 0xff) shl 8) or (head[7].toInt() and 0xff)
        when (magic) {
            "feedfeed" -> "magic=feedfeed 版本=$ver（feedfeed+v1 是 BKS v1，版本 2 通常是 BKS v2 或 JKS v2）"
            "3082", "3081", "3080" -> "DER/ASN.1 结构，常见于 PKCS12（.p12/.pfx）"
            else -> "magic=$magic 版本=$ver"
        }
    }.getOrElse { "读取文件头失败：${it.message}" }

    private fun readAny(
        src: File,
        storePass: String,
        keyPass: String,
        alias: String,
        onDetail: (String) -> Unit
    ): Pair<PrivateKey, Array<Certificate>>? {
        val types = listOf("PKCS12", "BKS-V1", "BKS", "BKS-V2", "JKS", "UBER")
        val passes = listOf(storePass, storePass.ifBlank { DEMO_PASS }, keyPass).distinct()
        for (type in types) {
            val available = runCatching { KeyStore.getInstance(type) }.isSuccess
            if (!available) {
                onDetail("$type：本机不支持该 keystore 类型")
                continue
            }
            for (pass in passes) {
                val attempt = runCatching {
                    val ks = KeyStore.getInstance(type)
                    src.inputStream().use { ks.load(it, pass.toCharArray()) }
                    val a = when {
                        alias.isNotBlank() && ks.containsAlias(alias) -> alias
                        else -> ks.aliases().toList().firstOrNull()
                    } ?: throw IllegalStateException("库是空的，没有条目")
                    val key = (ks.getKey(a, pass.toCharArray()) ?: ks.getKey(a, keyPass.ifBlank { pass }.toCharArray()))
                        as? PrivateKey ?: throw IllegalStateException("条目 $a 不是私钥条目")
                    val chain = ks.getCertificateChain(a)
                        ?: ks.getCertificate(a)?.let { arrayOf(it) }
                        ?: throw IllegalStateException("条目 $a 没有证书")
                    a to (key to chain)
                }
                attempt.onSuccess { (foundAlias, pair) ->
                    onDetail("$type：读取成功（密码长度 ${pass.length}，条目 $foundAlias，证书链 ${pair.second.size} 张）")
                    return pair
                }.onFailure { e ->
                    onDetail("$type（密码长度 ${pass.length}）：${e.javaClass.simpleName} ${e.message ?: ""}".trim())
                }
            }
        }
        onDetail("所有可尝试的格式都读不出来")
        return null
    }

    /** 依次尝试 BKS-V1 / BKS / PKCS12，只有系统默认类型能复读成功才返回。 */
    private fun writeReadable(
        key: PrivateKey,
        chain: Array<Certificate>,
        alias: String,
        pass: String,
        outFile: File
    ): KeystoreSpec? {
        val defaultType = runCatching { KeyStore.getDefaultType() }.getOrDefault("BKS")
        for (type in listOf("BKS-V1", "BKS", "PKCS12")) {
            val ok = runCatching {
                val ks = KeyStore.getInstance(type)
                ks.load(null, null)
                ks.setKeyEntry(alias, key, pass.toCharArray(), chain)
                outFile.outputStream().use { ks.store(it, pass.toCharArray()) }

                // 自检：按系统默认类型复读，模拟 LSPatch 的加载过程
                val check = KeyStore.getInstance(defaultType)
                outFile.inputStream().use { check.load(it, pass.toCharArray()) }
                val entry = check.getEntry(alias, KeyStore.PasswordProtection(pass.toCharArray()))
                    as? KeyStore.PrivateKeyEntry
                entry?.privateKey != null && !entry.certificateChain.isNullOrEmpty()
            }.getOrDefault(false)
            if (ok) return KeystoreSpec(outFile.absolutePath, pass, alias, pass)
        }
        return null
    }
}