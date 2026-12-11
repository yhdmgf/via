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

    /** 用户自选的 keystore（p12/jks/bks 都试一遍）转成系统可读格式。 */
    fun fromUserFile(
        src: File,
        storePass: String,
        alias: String,
        keyPass: String,
        outFile: File
    ): KeystoreSpec? {
        val pair = readAny(src, storePass, alias, keyPass) ?: return null
        return writeReadable(pair.first, pair.second, if (alias.isBlank()) DEMO_ALIAS else alias, keyPass, outFile)
    }

    private fun readAny(
        src: File,
        storePass: String,
        alias: String,
        keyPass: String
    ): Pair<PrivateKey, Array<Certificate>>? {
        for (type in listOf("PKCS12", "JKS", "BKS-V1", "BKS")) {
            val result = runCatching {
                val ks = KeyStore.getInstance(type)
                src.inputStream().use { ks.load(it, storePass.toCharArray()) }
                val a = when {
                    alias.isNotBlank() && ks.containsAlias(alias) -> alias
                    else -> ks.aliases().toList().firstOrNull() ?: return@runCatching null
                }
                val key = ks.getKey(a, keyPass.ifBlank { storePass }.toCharArray()) as? PrivateKey
                    ?: return@runCatching null
                val chain = ks.getCertificateChain(a) ?: return@runCatching null
                key to chain
            }.getOrNull()
            if (result != null) return result
        }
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