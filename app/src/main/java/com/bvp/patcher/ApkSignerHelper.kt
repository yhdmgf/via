package com.bvp.patcher

import com.android.apksig.ApkSigner
import java.io.File
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate

/**
 * 给改过包名的 APK、以及 LSPatch 的成品重新签名。
 *
 * 两处用到：
 *  1. 改名后：我们重写 zip 换掉清单，原签名全部失效，而 LSPatch 打补丁前会调
 *     ApkSignatureHelper.getApkSignInfo() 读输入包证书，读不到就抛
 *     `get original signature failed`，所以要先补一次签名。
 *  2. 成品对齐后：zipalign 会改字节偏移，签名必须重做（否则 resources.arsc 对齐了也白搭）。
 */
object ApkSignerHelper {

    /** 成功返回签名后的文件，失败返回 null（调用方自行决定是否继续）。 */
    fun sign(input: File, output: File, spec: KeystoreSpec): File? = runCatching {
        val type = KeyStore.getDefaultType()
        val ks = KeyStore.getInstance(type)
        File(spec.path).inputStream().use { ks.load(it, spec.storePass.toCharArray()) }
        val key = ks.getKey(spec.alias, spec.keyPass.toCharArray()) as PrivateKey
        val chain = (ks.getCertificateChain(spec.alias) ?: error("签名条目没有证书链"))
            .map { it as X509Certificate }
        val config = ApkSigner.SignerConfig.Builder("CERT", key, chain).build()

        fun once(v3: Boolean) {
            output.delete()
            ApkSigner.Builder(listOf(config))
                .setInputApk(input)
                .setOutputApk(output)
                .setV1SigningEnabled(false)   // minSdk 28，v1 不需要
                .setV2SigningEnabled(true)
                .setV3SigningEnabled(v3)      // Android 9 起优先用 v3
                .build()
                .sign()
        }

        try {
            once(true)
        } catch (t: Throwable) {
            // 少数情况下（minSdk 偏低的中间包）apksig 不接受 v3，退回 v2
            once(false)
        }
        output
    }.getOrNull()
}