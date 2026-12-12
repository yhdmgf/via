package com.bvp.patcher

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.util.TypedValue
import android.widget.ScrollView
import android.widget.TextView
import java.io.PrintWriter
import java.io.StringWriter

/**
 * 兜底界面：完全不依赖 XML 资源，直接把异常堆栈画在屏幕上。
 * 界面有多严重的问题，至少能看到报错内容，不至于只显示「闪退」。
 */
object CrashScreen {

    fun stackOf(t: Throwable?): String {
        if (t == null) return "（没有异常信息）"
        val sw = StringWriter()
        t.printStackTrace(PrintWriter(sw))
        return sw.toString()
    }

    /** 弹出可滚动的报错窗，界面还在时优先用它，关掉就能继续操作。 */
    fun showText(activity: Activity, title: String, body: String) {
        val density = activity.resources.displayMetrics.density
        val tv = TextView(activity).apply {
            text = body
            setTextColor(Color.parseColor("#222222"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding((12 * density).toInt(), (8 * density).toInt(), (12 * density).toInt(), (8 * density).toInt())
        }
        val scroll = ScrollView(activity).apply { addView(tv) }
        val ok = runCatching {
            AlertDialog.Builder(activity)
                .setTitle(title)
                .setView(scroll)
                .setPositiveButton("关闭") { d, _ -> d.dismiss() }
                .show()
        }
        if (ok.isFailure) fullScreen(activity, title, body)
    }

    fun show(activity: Activity, title: String, t: Throwable?) {
        showText(activity, title, buildString {
            append(header(activity))
            append("\n\n")
            append(stackOf(t))
        })
    }

    private fun header(activity: Activity): String {
        val version = runCatching {
            activity.packageManager.getPackageInfo(activity.packageName, 0).versionName
        }.getOrDefault("?")
        return "Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT}) · " +
            "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} · v$version"
    }

    private fun fullScreen(activity: Activity, title: String, body: String) {
        val density = activity.resources.displayMetrics.density
        val tv = TextView(activity).apply {
            text = "$title\n$body"
            setTextColor(Color.parseColor("#222222"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding((16 * density).toInt(), (28 * density).toInt(), (16 * density).toInt(), (28 * density).toInt())
        }
        val scroll = ScrollView(activity).apply {
            setBackgroundColor(Color.parseColor("#F5F5F6"))
            addView(tv)
        }
        activity.setContentView(scroll)
    }
}