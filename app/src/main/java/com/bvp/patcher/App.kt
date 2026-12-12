package com.bvp.patcher

import android.app.Application
import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/**
 * 兜底：把未捕获异常写进 SharedPreferences / 私有目录，
 * 下次启动时可以直接在界面里看到，省得再靠猜。
 */
class App : Application() {

    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val text = sw.toString()
                getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString(KEY_LAST_CRASH, text)
                    .apply()
                runCatching { File(filesDir, "last_crash.txt").writeText(text) }
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    companion object {
        const val PREFS = "bvp"
        const val KEY_LAST_CRASH = "last_crash"

        fun readLastCrash(ctx: Context): String? =
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_LAST_CRASH, null)

        fun clearLastCrash(ctx: Context) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_LAST_CRASH).apply()
        }
    }
}