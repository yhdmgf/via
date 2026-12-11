package com.bvp.patcher

import rikka.shizuku.Shizuku
import java.lang.reflect.Method

/**
 * Shizuku 的 newProcess 在 13.1.5 里是私有方法（@RestrictTo），
 * Kotlin 直接调会编译报错 "Cannot access 'newProcess': it is private"，
 * 所以这里用反射拿它来执行 shell 命令。
 */
object ShizukuShell {

    private val newProcess: Method? by lazy {
        runCatching {
            Shizuku::class.java
                .getDeclaredMethod(
                    "newProcess",
                    Array<String>::class.java,
                    Array<String>::class.java,
                    String::class.java
                )
                .apply { isAccessible = true }
        }.getOrNull()
    }

    val available: Boolean
        get() = newProcess != null

    fun exec(command: Array<String>): Process {
        val m = newProcess ?: throw IllegalStateException("当前 Shizuku 版本没有可用的 newProcess")
        return m.invoke(null, command, null, null) as Process
    }
}