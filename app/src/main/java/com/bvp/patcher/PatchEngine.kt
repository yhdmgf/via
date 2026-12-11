package com.bvp.patcher

import org.lsposed.patch.util.Logger
import java.io.File
import java.lang.reflect.InvocationTargetException

/** 自定义签名参数（对应 LSPatch 的 -k 四个参数）。 */
data class KeystoreSpec(
    val path: String,
    val storePass: String,
    val alias: String,
    val keyPass: String
)

/**
 * 直接复用 LSPatch 的补丁核心（org.lsposed.patch.LSPatch）。
 *
 * 固定使用集成模式：传 -m 嵌入模块、不传 --manager。
 * 通过反射调用是为了绕开 doCommandLine() 抛出的包级私有异常类型。
 */
class PatchEngine(
    private val sink: (String) -> Unit,
    private val verbose: Boolean = true
) {

    @Volatile
    private var phase = ""

    private val logger = object : Logger() {
        override fun d(msg: String) {
            if (verbose) sink(msg)
        }

        override fun i(msg: String) {
            if (msg.contains("Register apk signer")) phase = "singer:" + msg
            sink(msg)
        }

        override fun e(msg: String) {
            sink("错误：$msg")
        }
    }

    /** 上一次失败发生在哪个阶段，供调用方判断能否换签名重试。 */
    val lastPhase: String get() = phase

    /**
     * 执行一次补丁。keystore 为 null 时用 LSPatch 内置的 assets/keystore。
     * 失败时抛出原始异常（含 cause 链），由调用方决定是否换签名重试。
     */
    fun patch(
        srcApk: File,
        moduleApk: File,
        outDir: File,
        keystore: KeystoreSpec?,
        sigBypassLevel: Int = 1
    ): File {
        outDir.mkdirs()
        phase = ""
        outDir.listFiles { f -> f.isFile && f.name.endsWith("-lspatched.apk") }
            ?.forEach { it.delete() }

        val args = buildList {
            add("-f")
            add("-l")
            add(sigBypassLevel.toString())
            add("-o")
            add(outDir.absolutePath)
            // 集成模式（embed）：把模块塞进 APK，不依赖管理器后台存活
            add("-m")
            add(moduleApk.absolutePath)
            if (keystore != null) {
                add("-k")
                add(keystore.path)
                add(keystore.storePass)
                add(keystore.alias)
                add(keystore.keyPass)
            }
            add(srcApk.absolutePath)
        }

        val clazz = Class.forName("org.lsposed.patch.LSPatch")
        val ctor = clazz.getConstructor(Logger::class.java, Array<String>::class.java)
        val instance = ctor.newInstance(logger, args.toTypedArray())

        try {
            clazz.getMethod("doCommandLine").invoke(instance)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }

        return outDir.listFiles { f -> f.isFile && f.name.endsWith("-lspatched.apk") }
            ?.maxByOrNull { it.lastModified() }
            ?: throw IllegalStateException("补丁执行完成但没有生成输出文件")
    }
}