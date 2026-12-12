package com.bvp.patcher

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.bvp.patcher.databinding.ActivityGuideBinding
import rikka.shizuku.Shizuku

/**
 * 引导页：只做一件事——把 Shizuku 授权要下来。
 * 授权成功（或者用户点跳过）后进入主界面，之后不再出现。
 */
class GuideActivity : AppCompatActivity() {

    private lateinit var b: ActivityGuideBinding
    private var leaving = false

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
        if (grantResult == PackageManager.PERMISSION_GRANTED) {
            b.tvGuideState.text = "已授权，正在进入主界面…"
            finishGuide()
        } else {
            b.tvGuideState.text = "授权被拒绝。可以再点一次，或先跳过，稍后在主页授权。"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            b = ActivityGuideBinding.inflate(layoutInflater)
            setContentView(b.root)
        } catch (t: Throwable) {
            CrashScreen.show(this, "引导页布局加载失败", t)
            return
        }

        runCatching { Shizuku.addRequestPermissionResultListener(permissionListener) }

        b.btnAuthorize.setOnClickListener { requestShizuku() }
        b.btnSkip.setOnClickListener {
            markDone()
            openMain()
        }

        refreshState()
        // 已经授权过（比如在 Shizuku 里手动点过）就直接进主界面
        if (guideDone() && shizukuGranted()) openMain()
    }

    override fun onResume() {
        super.onResume()
        refreshState()
        if (shizukuGranted()) finishGuide()
    }

    override fun onDestroy() {
        runCatching { Shizuku.removeRequestPermissionResultListener(permissionListener) }
        super.onDestroy()
    }

    private fun requestShizuku() {
        if (!Shizuku.pingBinder()) {
            b.tvGuideState.text = "还没检测到 Shizuku 在运行。\n请先打开 Shizuku 并启动服务，再回来点授权。"
            return
        }
        if (runCatching { Shizuku.isPreV11() }.getOrDefault(false)) {
            b.tvGuideState.text = "Shizuku 版本太低，请升级到 11 以上。"
            return
        }
        if (shizukuGranted()) {
            finishGuide()
            return
        }
        b.tvGuideState.text = "正在申请 Shizuku 权限…"
        runCatching { Shizuku.requestPermission(2001) }
            .onFailure { b.tvGuideState.text = "申请失败：${it.message}" }
    }

    private fun refreshState() {
        val state = runCatching {
            when {
                !Shizuku.pingBinder() -> "还没检测到 Shizuku 在运行，先去启动它。"
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED -> "Shizuku 已授权。"
                else -> "Shizuku 已连接，等待授权。"
            }
        }.getOrElse { "读取 Shizuku 状态失败：${it.message}" }
        b.tvGuideState.text = state
    }

    private fun shizukuGranted(): Boolean = runCatching {
        Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    private fun finishGuide() {
        if (leaving) return
        markDone()
        openMain()
    }

    private fun markDone() {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_GUIDE_DONE, true).apply()
    }

    private fun guideDone(): Boolean =
        getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_GUIDE_DONE, false)

    private fun openMain() {
        if (leaving) return
        leaving = true
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }

    companion object {
        private const val PREFS = "bvp"
        private const val KEY_GUIDE_DONE = "guide_done"
    }
}