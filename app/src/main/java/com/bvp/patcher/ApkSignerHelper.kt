package com.bvp.patcher

import com.android.apksig.ApkSigner
import java.io.File
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate

/**
 * 给改过包名的 APK 重新签名。
 *
 * 为什么需要：我们重写 zip 换掉清单后，原来的 v1/v2 签名全部失效。
 * LSPatch 打补丁前会调用 ApkSignatureHelper.getApkSignInfo() 读输入包的证书，
 * 读不到就直接抛 `get original signature failed`（改名版共用真的卡在这里）。
 * 所以改名后先用 apksig（lspatch-cli.jar 里自带）重新签一次，让证书可读，
 * 最终成品的签名仍由 LSPatch 用用户选的 keystore 写入。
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

        output.delete()
        val config = ApkSigner.SignerConfig.Builder("CERT", key, chain).build()
        ApkSigner.Builder(listOf(config))
            .setInputApk(input)
            .setOutputApk(output)
            .setV1SigningEnabled(false)   // minSdk 28，v1 不需要
            .setV2SigningEnabled(true)
            .build()
            .sign()
        output
    }.getOrNull()
}