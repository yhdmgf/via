package com.bvp.patcher

import android.app.AlertDialog
import android.content.Intent
import android.text.Editable
import android.text.TextWatcher
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import com.bvp.patcher.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding

    private var viaApk: File? = null

    /** 源包装进去时的真实包名，永远指向「选中的那份 Via」，不会被改名后的包名覆盖。 */
    private var viaPkg: String? = null
    private var keystoreFile: File? = null
    private var moduleApk: File? = null
    private var outputApk: File? = null

    /** 成品实际的包名，安装前用来判断会不会和已装的包撞签名。 */
    private var outputPkg: String? = null
    private var outTree: Uri? = null
    private var running = false

    private val prefs by lazy { getSharedPreferences("bvp_prefs", MODE_PRIVATE) }

    private val moduleDir by lazy { File(filesDir, "modules").apply { mkdirs() } }
    private val outDir by lazy { File(filesDir, "output").apply { mkdirs() } }
    private val workDir by lazy { File(cacheDir, "work").apply { mkdirs() } }

    private val shizukuListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
        if (grantResult == PackageManager.PERMISSION_GRANTED) {
            log("Shizuku 授权成功")
        } else {
            log("Shizuku 授权被拒绝，将回退到系统安装界面")
        }
        refreshShizukuState()
    }

    private val pickVia =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri == null) return@registerForActivityResult
            val file = copyUriToFile(uri, File(workDir, "via.apk"))
            if (file == null) {
                toast("读取 Via 安装包失败")
                return@registerForActivityResult
            }
            viaApk = file
            viaPkg = apkPackage(file)
            val name = displayName(uri)
            b.tvVia.text = "$name · ${file.length() / 1024} KB" +
                (viaPkg?.let { " · $it" } ?: "")
            log("已选择 Via：$name${viaPkg?.let { "（包名 $it）" } ?: ""}")
            viaPkg?.let { b.layoutPackage.hint = "留空则保持 $it" }
        }

    private val pickKeystore =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri == null) return@registerForActivityResult
            val file = copyUriToFile(uri, File(filesDir, "custom.jks"))
            if (file == null) {
                toast("读取 keystore 失败")
                return@registerForActivityResult
            }
            keystoreFile = file
            val name = displayName(uri)
            b.tvKeystore.text = "$name · 已缓存"
            prefs.edit().putString("ks_name", name).apply()
            log("已选择签名文件：$name")
        }

    private val pickOutDir =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
            if (uri == null) return@registerForActivityResult
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            outTree = uri
            val dirName = DocumentFile.fromTreeUri(this, uri)?.name ?: "已自定义"
            b.tvOut.text = "$dirName · 已缓存"
            prefs.edit().putString("out_uri", uri.toString()).apply()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            b = ActivityMainBinding.inflate(layoutInflater)
            setContentView(b.root)
        } catch (t: Throwable) {
            CrashScreen.show(this, "主界面布局加载失败", t)
            return
        }

        // 上次如果崩过，把堆栈直接弹出来，别再让它石沉大海
        App.readLastCrash(this)?.let {
            log("上次启动崩溃记录：\n$it")
            CrashScreen.showText(this, "上次启动崩溃了", it)
            App.clearLastCrash(this)
        }

        b.btnPickVia.setOnClickListener {
            guard("选择 Via") { pickVia.launch(arrayOf("application/vnd.android.package-archive", "*/*")) }
        }
        b.btnPickKeystore.setOnClickListener { guard("选择签名") { pickKeystore.launch(arrayOf("*/*")) } }
        b.btnPickOut.setOnClickListener { guard("选择目录") { pickOutDir.launch(null) } }
        b.btnCheckModule.setOnClickListener { guard("选择模块版本") { openModulePicker() } }
        b.btnPatch.setOnClickListener { guard("开始集成") { startPatch() } }
        b.btnShizuku.setOnClickListener { guard("Shizuku") { handleShizuku() } }
        b.btnInstall.setOnClickListener { guard("安装") { installOutput() } }
        b.btnScrollLog.setOnClickListener {
            b.scroll.smoothScrollTo(0, b.cardLog.top)
        }

        b.switchDefaultSign.setOnCheckedChangeListener { _, isDefault ->
            b.layoutCustomSign.visibility = if (isDefault) android.view.View.GONE else android.view.View.VISIBLE
        }

        runCatching { Shizuku.addRequestPermissionResultListener(shizukuListener) }
            .onFailure { log("Shizuku 监听注册失败：${it.javaClass.simpleName}: ${it.message}") }

        runCatching { refreshShizukuState() }
            .onFailure { log("读取 Shizuku 状态失败：${it.javaClass.simpleName}: ${it.message}") }

        restorePrefs()
        bindPrefSaving()
        b.tvVersion.text = "v" + (runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull() ?: "?")
        b.tvVersion.setOnClickListener { guard("检查更新") { checkAppUpdate(force = true) } }
        checkAppUpdate()
    }

    // ---------------- 记住上次的选择 ----------------

    private fun restorePrefs() {
        // 签名方式 + 三个密钥相关字段
        b.switchDefaultSign.isChecked = prefs.getBoolean("use_default_sign", true)
        b.etStorePass.setText(prefs.getString("store_pass", ""))
        b.etAlias.setText(prefs.getString("alias", ""))
        b.etKeyPass.setText(prefs.getString("key_pass", ""))
        b.etPackage.setText(prefs.getString("pkg", ""))

        // 上次选过的签名文件（已经复制到私有目录，直接复用）
        val ks = File(filesDir, "custom.jks")
        if (ks.exists() && ks.length() > 0) {
            keystoreFile = ks
            val name = prefs.getString("ks_name", null) ?: ks.name
            b.tvKeystore.text = "$name · 已缓存"
        }

        // 上次选过的模块版本（文件还在就直接复用）
        prefs.getString("module_version", null)?.takeIf { it.isNotBlank() }?.let { v ->
            val f = ModuleRepository.localApk(moduleDir, v)
            if (f.exists() && f.length() > 100_000) {
                moduleApk = f
                b.tvModule.text = "v$v · 已就绪"
            }
        }

        // 上次选过的输出目录
        val out = prefs.getString("out_uri", null)
        if (!out.isNullOrBlank()) {
            val uri = runCatching { Uri.parse(out) }.getOrNull()
            if (uri != null) {
                outTree = uri
                b.tvOut.text = "${DocumentFile.fromTreeUri(this, uri)?.name ?: "已自定义"} · 已缓存"
            }
        }
    }

    private fun saveFields() {
        prefs.edit()
            .putString("store_pass", b.etStorePass.text.toString())
            .putString("alias", b.etAlias.text.toString())
            .putString("key_pass", b.etKeyPass.text.toString())
            .putString("pkg", b.etPackage.text.toString())
            .putBoolean("use_default_sign", b.switchDefaultSign.isChecked)
            .apply()
    }

    private fun bindPrefSaving() {
        val saver = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                prefs.edit()
                    .putString("store_pass", b.etStorePass.text.toString())
                    .putString("alias", b.etAlias.text.toString())
                    .putString("key_pass", b.etKeyPass.text.toString())
                    .putString("pkg", b.etPackage.text.toString())
                    .apply()
            }
        }
        b.etStorePass.addTextChangedListener(saver)
        b.etAlias.addTextChangedListener(saver)
        b.etKeyPass.addTextChangedListener(saver)
        b.etPackage.addTextChangedListener(saver)
        b.switchDefaultSign.setOnCheckedChangeListener { _, isDefault ->
            b.layoutCustomSign.visibility = if (isDefault) android.view.View.GONE else android.view.View.VISIBLE
            prefs.edit().putBoolean("use_default_sign", isDefault).apply()
        }
    }

    override fun onPause() {
        runCatching { saveFields() }
        super.onPause()
    }

    override fun onDestroy() {
        runCatching { Shizuku.removeRequestPermissionResultListener(shizukuListener) }
        super.onDestroy()
    }

    /** 任何界面回调出错都别把进程带走：记日志 + 弹窗，界面还能继续用。 */
    private inline fun guard(label: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            runCatching {
                log("「$label」出错：${t.javaClass.name}: ${t.message}")
                log(stackOf(t))
                CrashScreen.show(this, "$label 出错", t)
            }
        }
    }

    // ---------------- 自身更新 ----------------

    private fun checkAppUpdate(force: Boolean = false) {
        lifecycleScope.launch {
            val current = runCatching {
                packageManager.getPackageInfo(packageName, 0).versionName
            }.getOrNull() ?: "0"
            b.tvVersion.text = "v$current"
            if (force) toast("正在检查更新…")
            val info = withContext(Dispatchers.IO) { UpdateChecker.latest() }
            if (info == null) {
                if (force) AlertDialog.Builder(this@MainActivity)
                    .setTitle("检查更新失败")
                    .setMessage("没连上 GitHub，稍后再试。当前版本 v$current。")
                    .setPositiveButton("好", null)
                    .show()
                return@launch
            }
            if (!UpdateChecker.isNewer(info.version, current)) {
                if (force) AlertDialog.Builder(this@MainActivity)
                    .setTitle("已是最新版本")
                    .setMessage("当前 v$current，远程最新 v${info.version}。")
                    .setPositiveButton("好", null)
                    .show()
                return@launch
            }
            if (!force && prefs.getString("skip_version", null) == info.version) return@launch

            val notes = info.notes.ifBlank { "（这一版没有填写更新日志）" }
            runCatching {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("发现新版本 ${info.version} · 当前 $current")
                    .setMessage(notes)
                    .setPositiveButton("立即更新") { _, _ -> downloadAndInstall(info) }
                    .setNeutralButton("跳过此版本") { _, _ ->
                        prefs.edit().putString("skip_version", info.version).apply()
                        log("已跳过 ${info.version}")
                    }
                    .setNegativeButton("以后再说", null)
                    .show()
            }
        }
    }

    private fun downloadAndInstall(info: UpdateChecker.Info) {
        val url = info.apkUrl
        if (url.isNullOrBlank()) {
            toast("这一版没有可下载的 APK")
            return
        }
        lifecycleScope.launch {
            log("开始下载新版本 ${info.version}：${info.apkName ?: url}")
            val file = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = File(cacheDir, "update").apply { mkdirs() }
                    val target = File(dir, info.apkName ?: "update.apk")
                    (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                        connectTimeout = 15_000
                        readTimeout = 60_000
                        instanceFollowRedirects = true
                        setRequestProperty("User-Agent", "BetterViaPatcher")
                    }.let { conn ->
                        conn.inputStream.use { input ->
                            target.outputStream().use { out -> input.copyTo(out) }
                        }
                        conn.disconnect()
                    }
                    target
                }.getOrNull()
            }
            if (file == null || file.length() < 100_000) {
                log("新版本下载失败")
                toast("下载失败，请稍后重试")
                return@launch
            }
            log("下载完成：${file.absolutePath}  ${file.length() / 1024} KB")
            if (shizukuGranted() && installViaShizuku(file)) {
                toast("已通过 Shizuku 安装新版本")
            } else {
                installViaIntent(file)
            }
        }
    }

    // ---------------- 模块 ----------------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** 点「BetterVia」不再直接拉最新版，而是列出可选版本让你挑。 */
    private fun openModulePicker() {
        if (running) return
        running = true
        b.btnCheckModule.isEnabled = false
        b.tvModule.text = "加载版本列表…"

        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { ModuleRepository.fetchReleases(1) } }
            running = false
            b.btnCheckModule.isEnabled = true

            val list = res.getOrNull()
            if (list.isNullOrEmpty()) {
                b.tvModule.text = "获取版本失败"
                log("获取 BetterVia 版本列表失败：${res.exceptionOrNull()?.message}")
                toast("拿不到版本列表，检查下网络")
                return@launch
            }
            log("BetterVia 版本列表：本页 ${list.size} 个")
            b.tvModule.text = "本页 ${list.size} 个可选版本"
            showVersionPicker(list)
        }
    }

    private fun showVersionPicker(first: List<ModuleRepository.VersionItem>) {
        val ctx = this
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        val scroller = ScrollView(ctx).apply { addView(container) }
        val dialog = AlertDialog.Builder(ctx)
            .setTitle("选择 BetterVia 版本")
            .setView(scroller)
            .setNegativeButton("关闭", null)
            .create()

        var page = 1
        var more: TextView? = null

        fun append(items: List<ModuleRepository.VersionItem>) {
            for (item in items) container.addView(
                versionRow(item) { picked ->
                    // 选完立刻关掉弹窗，否则看着像没反应
                    dialog.dismiss()
                    downloadModule(picked)
                }
            )
        }

        fun attachMore() {
            more?.let { container.removeView(it) }
            if (first.size < 100 && page == 1) return
            val btn = TextView(ctx).apply {
                text = "加载更多（第 ${page + 1} 页）"
                gravity = Gravity.CENTER
                textSize = 13f
                setTextColor(getColor(R.color.nox_blue))
                setPadding(dp(12), dp(14), dp(12), dp(14))
            }
            btn.setOnClickListener {
                btn.isEnabled = false
                btn.text = "加载中…"
                val want = page + 1
                lifecycleScope.launch {
                    val r = withContext(Dispatchers.IO) {
                        runCatching { ModuleRepository.fetchReleases(want) }
                    }
                    page = want
                    val add = r.getOrNull().orEmpty()
                    if (add.isEmpty()) {
                        btn.text = "没有更多了"
                    } else {
                        append(add)
                        log("加载第 $want 页：${add.size} 个版本")
                        if (add.size < 100) {
                            btn.text = "没有更多了"
                        } else {
                            btn.text = "加载更多（第 ${page + 1} 页）"
                            btn.isEnabled = true
                        }
                    }
                }
            }
            container.addView(btn)
            more = btn
        }

        append(first)
        attachMore()
        dialog.show()
    }

    private fun versionRow(item: ModuleRepository.VersionItem, onPick: (ModuleRepository.VersionItem) -> Unit): View {
        val ctx = this
        val wrap = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(11), dp(12), dp(11))
        }
        val title = TextView(ctx).apply {
            text = "v${item.version}"
            textSize = 15f
            setTextColor(getColor(R.color.nox_text))
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val meta = TextView(ctx).apply {
            text = if (item.published.length >= 10) item.published.substring(0, 10) else item.tag
            textSize = 12f
            setTextColor(getColor(R.color.nox_sub))
            setPadding(0, 0, dp(10), 0)
        }
        val pick = TextView(ctx).apply {
            text = "下载"
            textSize = 13f
            setTextColor(getColor(R.color.nox_blue))
            setPadding(dp(10), dp(6), dp(2), dp(6))
            setOnClickListener { onPick(item) }
        }
        val notes = TextView(ctx).apply {
            text = item.notes.ifBlank { "（这一版没有更新说明）" }
            textSize = 12f
            setTextColor(getColor(R.color.nox_sub))
            setPadding(dp(12), 0, dp(12), dp(10))
            visibility = View.GONE
        }
        head.setOnClickListener {
            notes.visibility = if (notes.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        head.addView(title)
        head.addView(meta)
        head.addView(pick)
        wrap.addView(head)
        wrap.addView(notes)
        return wrap
    }

    private fun downloadModule(item: ModuleRepository.VersionItem) {
        if (running) return
        running = true
        b.btnCheckModule.isEnabled = false
        b.tvModule.text = "v${item.version} · 下载中"
        log("选择 BetterVia ${item.version}：${item.apkName.ifBlank { "未知资产" }}")

        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    ModuleRepository.download(item, moduleDir) { p ->
                        runOnUiThread { b.tvModule.text = "v${item.version} · $p%" }
                    }
                }
            }
            running = false
            b.btnCheckModule.isEnabled = true

            val file = r.getOrNull()
            if (file == null || file.length() < 100_000) {
                b.tvModule.text = "下载失败"
                log("模块下载失败：${r.exceptionOrNull()?.message}")
                toast("下载失败，稍后再试")
                return@launch
            }
            moduleApk = file
            prefs.edit().putString("module_version", item.version).apply()
            b.tvModule.text = "v${item.version} · 已就绪"
            log("模块已保存到私有目录：${file.absolutePath}（${file.length() / 1024} KB）")
        }
    }

    // ---------------- 集成 ----------------

    private fun startPatch() {
        try {
            doStartPatch()
        } catch (t: Throwable) {
            running = false
            b.btnPatch.isEnabled = true
            log("开始集成时出错：${t.javaClass.name}: ${t.message}")
            log(stackOf(t))
            CrashScreen.show(this, "开始集成失败", t)
        }
    }

    private fun doStartPatch() {
        if (running) return
        val src = viaApk
        if (src == null) {
            toast("先选择 Via 安装包")
            return
        }
        val module = moduleApk
        if (module == null) {
            toast("先检查并下载模块")
            return
        }

        val custom = if (b.switchDefaultSign.isChecked) {
            null
        } else {
            val ks = keystoreFile
            if (ks == null) {
                toast("请选择 keystore 文件")
                return
            }
            val storePass = b.etStorePass.text.toString().ifBlank { "123456" }
            val alias = b.etAlias.text.toString().ifBlank { "key0" }
            val keyPass = b.etKeyPass.text.toString().ifBlank { "123456" }
            val converted = KeystoreFactory.fromUserFile(
                ks, storePass, alias, keyPass, File(filesDir, "custom-sign.keystore")
            ) { detail -> runOnUiThread { log("  $detail") } }
            if (converted == null) {
                log("这个签名文件安卓端读不出来（多为 BKS v2 或老式 JKS），改用内置测试签名")
                null
            } else {
                log("自定义签名已转换：${converted.path}")
                converted
            }
        }

        // 包名（可选）：填了就改成共存版
        val wantPkg = b.etPackage.text.toString().trim()
        // 每次都从源包现场读包名：viaPkg 只记「选中的那份 Via」，改名后的包名绝不能写回去，
        // 否则下一次运行会拿改名结果当原包名，判定「和原包名相同」直接跳过改写，产出装不上的包。
        val originalPkg = apkPackage(src) ?: viaPkg
        log("源包：${src.name}（包名 ${originalPkg ?: "无法识别"}）")

        var input = src
        var expectedPkg = originalPkg
        if (wantPkg.isNotEmpty() && wantPkg != originalPkg) {
            if (!Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$").matches(wantPkg)) {
                toast("包名格式不对，例如 mark.via.pro")
                return
            }
            val renamed = ManifestRenamer.rename(src, wantPkg, File(workDir, "via-renamed.apk")) { log(it) }
            // 用系统自己的解析器验一遍：能读出正确包名才算改写成功
            val readBack = apkPackage(renamed)
            if (renamed == null || readBack != wantPkg) {
                // 以前这里「按原包名继续」，结果悄悄产出一份和原版同包名的包，装上去必失败还看不出来
                log("改包名校验未通过（读出：${readBack ?: "无法解析"}，期望：$wantPkg），已中止")
                toast("改包名没成功，已中止")
                return
            }
            log("改包名校验通过：$readBack")
            // LSPatch 会读输入包的签名证书，改名后原签名已失效，必须重新签一次
            val spec = custom ?: builtinTestKeystore()
            val signed = if (spec != null) {
                val f = File(workDir, "via-renamed-signed.apk")
                log("重新签名改名后的包…")
                ApkSignerHelper.sign(renamed, f, spec)
            } else {
                null
            }
            if (signed == null) {
                // 未签名的改名包 LSPatch 读不到原签名，直接报 get original signature failed，别硬上
                log("改名包重新签名失败，已中止")
                toast("改名包重新签名失败，已中止")
                return
            }
            log("已重新签名：${signed.name}（${signed.length() / 1024} KB）")
            input = signed
            expectedPkg = wantPkg
        } else if (wantPkg.isNotEmpty()) {
            log("输入的包名就是原包名 $originalPkg，不做改写（会和已安装的同名包撞签名，装之前得先卸载）")
        }

        running = true
        b.btnPatch.isEnabled = false
        b.btnInstall.visibility = android.view.View.GONE
        log("开始集成：${input.name} + ${module.name}")
        log("系统默认 KeyStore 类型：${runCatching { java.security.KeyStore.getDefaultType() }.getOrDefault("未知")}")

        // LSPatch 打补丁时要按 abi 从 assets/lspatch/so 读 liblspatch.so，缺了会在 "Adding native lib" 处崩
        val abis = listOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
        val missingSo = abis.filter { abi ->
            javaClass.classLoader?.getResourceAsStream("assets/lspatch/so/$abi/liblspatch.so") == null
        }
        log(
            if (missingSo.isEmpty()) "native 库自检通过（${abis.size} 个架构）"
            else "native 库缺失：${missingSo.joinToString()} —— 构建时被裁剪，打补丁会失败"
        )

        // 默认签名：在设备上生成系统可读的 keystore（BKS v1），失败再退回 LSPatch 内置 keystore
        val attempts: List<Pair<String, KeystoreSpec?>> = if (custom != null) {
            listOf("自定义签名" to custom)
        } else {
            listOfNotNull(
                "自带测试签名" to builtinTestKeystore(),
                "LSPatch 内置签名" to null
            ).distinctBy { it.second?.path ?: "builtin" }
        }

        lifecycleScope.launch {
            var lastError: Throwable? = null
            try {
                var result: File? = null
                var usedSpec: KeystoreSpec? = null
                for ((label, spec) in attempts) {
                    try {
                        log("—— 用 $label 签名 ——")
                        result = withContext(Dispatchers.IO) {
                            PatchEngine({ line -> runOnUiThread { log(line) } })
                                .patch(input, module, outDir, spec)
                        }
                        usedSpec = spec
                        break
                    } catch (t: Throwable) {
                        lastError = t
                        log("这种方式失败：${t.message}")
                        log(stackOf(t))
                    }
                }
                val patched = result ?: throw (lastError ?: IllegalStateException("集成失败"))

                // LSPatch 写出的 zip 不做对齐：resources.arsc 没对齐的包在 targetSdk >= 30 上装不上
                // （HyperOS 报「安装失败(-124) 该安装包与您的系统不兼容」）。这里补对齐 + 补签名。
                val notes = ArrayList<String>()
                val signSpec = usedSpec
                val done = withContext(Dispatchers.IO) {
                    var f = patched
                    if (signSpec != null) {
                        runCatching {
                            // 旧 v1 签名文件对改过的包已经无效，先清掉再对齐 + 重签
                            val aligned = File(patched.parentFile, "aligned-${patched.name}")
                            ApkZip.rewrite(patched, aligned, drop = ApkZip.signatureEntries(patched))
                            val signed = File(patched.parentFile, "signed-${patched.name}")
                            val out = ApkSignerHelper.sign(aligned, signed, signSpec)
                            if (out != null) {
                                f = out
                                aligned.delete()
                            } else {
                                aligned.delete()
                                notes.add("成品补签名失败，沿用 LSPatch 的签名（可能仍装不上）")
                            }
                        }.onFailure {
                            notes.add("成品对齐/补签名失败：${it.javaClass.simpleName} ${it.message}")
                        }
                    }
                    f
                }
                notes.forEach { log(it) }
                log("成品自检：${ApkZip.inspect(done)}")

                // 交付前再核一次包名：改没改成功以成品为准，不靠中间步骤的自我感觉
                val outPkg = apkPackage(done)
                if (expectedPkg != null && outPkg != expectedPkg) {
                    log("成品包名校验失败：期望 $expectedPkg，实际 ${outPkg ?: "无法解析"}，已停止")
                    throw IllegalStateException("成品包名没切换成功（实际 ${outPkg ?: "无法解析"}）")
                }
                if (outPkg != null) log("成品包名：$outPkg")
                outputApk = done
                outputPkg = outPkg
                log("完成：${done.absolutePath}  ${done.length() / 1024} KB")

                // 如果选了输出目录，再导出到用户指定位置
                outTree?.let { tree ->
                    val ok = withContext(Dispatchers.IO) { copyToTree(tree, done) }
                    log(if (ok) "已导出到指定目录" else "导出到指定目录失败")
                }

                b.btnInstall.visibility = android.view.View.VISIBLE
                toast("集成完成")
            } catch (e: Throwable) {
                log("失败：${e.message}")
                log(stackOf(e))
                toast("集成失败，见日志")
            } finally {
                running = false
                b.btnPatch.isEnabled = true
            }
        }
    }

    // ---------------- 安装（优先 Shizuku） ----------------

    private fun installOutput() {
        val apk = outputApk ?: return
        if (shizukuGranted()) {
            val r = installViaShizukuDetailed(apk)
            if (r.ok) {
                toast("已通过 Shizuku 安装")
                return
            }
            // 同名包但签名不同：系统绝对不会覆盖，只能先卸旧包。别让它静悄悄失败
            if (r.conflict) {
                promptUninstall(apk)
                return
            }
        }
        installViaIntent(apk)
    }

    private data class InstallResult(val ok: Boolean, val conflict: Boolean, val message: String)

    private fun installViaShizuku(apk: File): Boolean = installViaShizukuDetailed(apk).ok

    private fun installViaShizukuDetailed(apk: File): InstallResult = try {
        // Shizuku 进程以 shell 身份运行，读不到应用私有目录，先推到 /data/local/tmp
        val remote = "/data/local/tmp/bvp_install.apk"
        val push = ShizukuShell.exec(arrayOf("sh", "-c", "cat > $remote"))
        apk.inputStream().use { input -> input.copyTo(push.outputStream) }
        push.outputStream.close()
        val pushCode = push.waitFor()
        log("Shizuku 推送返回码：$pushCode")

        val install = ShizukuShell.exec(
            arrayOf("pm", "install", "-r", "-d", "--user", "0", remote)
        )
        val code = install.waitFor()
        val err = install.errorStream.bufferedReader().readText().trim()
        val out = install.inputStream.bufferedReader().readText().trim()
        val msg = "$out $err".trim()
        log("Shizuku 安装返回码：$code $msg".trim())
        val conflict = msg.contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE") ||
            msg.contains("signatures do not match")
        InstallResult(code == 0 && !msg.contains("Failure"), conflict, msg)
    } catch (e: Throwable) {
        log("Shizuku 安装异常：${e.message}")
        InstallResult(false, false, e.message ?: "")
    }

    /** 设备上已有同包名、不同签名的包：问一句再卸载（会清掉那个包的数据）。 */
    private fun promptUninstall(apk: File) {
        val pkg = apkPackage(apk) ?: outputPkg ?: return
        AlertDialog.Builder(this)
            .setTitle("同名包签名冲突")
            .setMessage(
                "设备上已经装了 $pkg，但签名和这次的包不一样，系统拒绝覆盖安装。\n\n" +
                    "卸载 $pkg 再装新版？卸载会清掉它的数据（书签、设置、登录状态）。"
            )
            .setPositiveButton("卸载并重装") { _, _ -> uninstallThenInstall(pkg, apk) }
            .setNeutralButton("换个包名") { _, _ -> switchPkg(pkg) }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 不想卸载旧包时的替代方案：把包名顺手往后挪一位，重新集成即可共存。 */
    private fun switchPkg(pkg: String) {
        val next = nextPkgName(pkg)
        b.etPackage.setText(next)
        log("包名已改成 $next，重新点「开始集成」就能和 $pkg 共存")
        toast("包名改为 $next，重新集成")
    }

    private fun nextPkgName(pkg: String): String {
        if (pkg.isEmpty()) return "mark.vib"
        val last = pkg.last()
        return when (last) {
            in 'a'..'y', in 'A'..'Y' -> pkg.dropLast(1) + (last + 1)
            else -> pkg + "2"
        }
    }

    private fun uninstallThenInstall(pkg: String, apk: File) {
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                uninstallViaShizuku(pkg) && installViaShizukuDetailed(apk).ok
            }
            if (ok) {
                toast("已卸载 $pkg 并重新安装")
            } else {
                toast("卸载/重装没成功，见日志")
                installViaIntent(apk)
            }
        }
    }

    private fun uninstallViaShizuku(pkg: String): Boolean = try {
        val p = ShizukuShell.exec(arrayOf("pm", "uninstall", "--user", "0", pkg))
        val code = p.waitFor()
        val out = p.inputStream.bufferedReader().readText().trim()
        val err = p.errorStream.bufferedReader().readText().trim()
        log("Shizuku 卸载 $pkg：返回码 $code $out $err".trim())
        code == 0 && !out.contains("Failure") && !err.contains("Failure")
    } catch (e: Throwable) {
        log("Shizuku 卸载异常：${e.message}")
        false
    }

    private fun installViaIntent(apk: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { startActivity(intent) }
            .onFailure { toast("没有可用的安装器，请手动到 ${apk.parent} 安装") }
    }

    // ---------------- Shizuku ----------------

    private fun shizukuGranted(): Boolean = try {
        Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (e: Throwable) {
        false
    }

    private fun handleShizuku() {
        if (!Shizuku.pingBinder()) {
            toast("Shizuku 未运行，请先启动 Shizuku")
            log("Shizuku 未运行")
            return
        }
        if (Shizuku.isPreV11()) {
            toast("Shizuku 版本过低，请升级")
            return
        }
        if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
            log("Shizuku 已授权")
            refreshShizukuState()
        } else {
            log("申请 Shizuku 权限…")
            Shizuku.requestPermission(1001)
        }
    }

    private fun refreshShizukuState() {
        b.tvShizuku.text = runCatching {
            when {
                !Shizuku.pingBinder() -> "未运行（请先启动 Shizuku）"
                Shizuku.isPreV11() -> "版本过低，请升级 Shizuku"
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED -> "已授权，可静默安装"
                else -> "已连接，未授权"
            }
        }.getOrElse { "状态未知：${it.message}" }
    }

    // ---------------- 工具 ----------------

    /** 用内置证书在设备上生成系统可读的签名库（BKS v1）。 */
    private fun builtinTestKeystore(): KeystoreSpec? {
        val spec = KeystoreFactory.builtin(this, File(filesDir, "builtin-sign.keystore"))
        if (spec == null) {
            log("内置签名生成失败，退回 LSPatch 默认签名")
        } else {
            log("内置签名已就绪：${spec.path}")
        }
        return spec
    }

    /** 读 apk 的真实包名（走系统解析器，改名前后的包都用它核）。 */
    private fun apkPackage(file: File?): String? = file?.let {
        runCatching { packageManager.getPackageArchiveInfo(it.absolutePath, 0)?.packageName }.getOrNull()
    }

    private fun stackOf(t: Throwable, maxFrames: Int = 8): String {
        val sb = StringBuilder()
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 4) {
            sb.append(if (depth == 0) "" else "Caused by: ")
                .append(cur.javaClass.name).append(": ").append(cur.message ?: "").append('\n')
            cur.stackTrace.take(maxFrames).forEach { sb.append("    at ").append(it).append('\n') }
            cur = cur.cause
            depth++
        }
        return sb.toString().trimEnd()
    }

    private fun copyUriToFile(uri: Uri, target: File): File? = try {
        contentResolver.openInputStream(uri)?.use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        }
        if (target.exists() && target.length() > 0) target else null
    } catch (e: Exception) {
        log("读取文件失败：${e.message}")
        null
    }

    private fun copyToTree(tree: Uri, src: File): Boolean = try {
        val doc = androidx.documentfile.provider.DocumentFile.fromTreeUri(this, tree)
        val target = doc?.createFile("application/vnd.android.package-archive", src.name)
        if (target == null) false
        else {
            contentResolver.openOutputStream(target.uri)?.use { out ->
                src.inputStream().use { it.copyTo(out) }
            }
            true
        }
    } catch (e: Exception) {
        log("导出失败：${e.message}")
        false
    }

    private fun displayName(uri: Uri): String =
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else uri.lastPathSegment
        } ?: (uri.lastPathSegment ?: "未知文件")

    private fun log(line: String) {
        // 日志在整页的滚动容器里，追加后页面高度会变。这里记住当前位置再还原，
        // 只有你本来就停在页面最底部时才继续跟随，不会被拽回去。
        val sv = b.scroll
        val oldY = sv.scrollY
        val contentH = sv.getChildAt(0)?.height ?: 0
        val atBottom = contentH <= 0 || oldY + sv.height + 8 >= contentH
        b.tvLog.append(if (b.tvLog.text.isNullOrEmpty()) line else "\n$line")
        sv.post {
            val h = sv.getChildAt(0)?.height ?: 0
            if (atBottom) sv.scrollTo(0, h) else sv.scrollTo(0, oldY.coerceAtMost(h))
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}