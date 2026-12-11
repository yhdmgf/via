# BetterVia 集成器（单页）

一个**单页** Android 工具：自动查 BetterVia 最新版 → 你选本地 Via 安装包 → 固定用 **集成模式** 把模块塞进 Via → 输出已签名 APK。没有底部导航、没有多的页面。

## 它做什么

1. 启动后可一键「检查并下载最新 BetterVia」：调 GitHub Releases API 拿最新 tag 与 apk 资源，下载到**应用私有目录** `filesDir/modules/`，已下载过就直接复用。
2. 你从本地选 Via 的 APK（SAF 选择器，不需要存储权限）。
3. 固定集成模式：内部调用 LSPatch 的 `org.lsposed.patch.LSPatch`，参数等价于
   `-m <module.apk> -l 1 -f -o <outDir> <via.apk>`，**不传 `--manager`**，所以生成的包不需要 LSPatch 管理器保活。
4. 签名：
   - 默认用 LSPatch 内置测试 keystore（alias `key0`，keystore/别名密码都是 `123456`）；
   - 关掉开关就变成自定义：选 `.jks` + 填 keystore 密码 / 别名 / 别名密码，等价于 `-k <path> <pass> <alias> <keypass>`。
5. 输出：默认落在 `filesDir/output/`；也可以选一个目录（SAF），生成后再导出一份过去。
6. 安装：**优先走 Shizuku**（`pm install -r -d`），没授权就回退到系统安装界面。

## 目录结构

```
BetterViaPatcher/
├── settings.gradle.kts
├── build.gradle.kts
├── gradle.properties
└── app/
    ├── build.gradle.kts
    ├── libs/lspatch-cli.jar          # LSPatch 0.6 命令行核心（含 apkzlib、manifest-editor、默认签名、四架构 .so）
    └── src/main/
        ├── AndroidManifest.xml
        ├── java/com/bvp/patcher/
        │   ├── MainActivity.kt       # 唯一页面：模块 / Via / 签名 / Shizuku / 输出 / 日志
        │   ├── ModuleRepository.kt   # 查最新版 + 下载到私有目录
        │   └── PatchEngine.kt        # 调 LSPatch 补丁核心，封装成 Kotlin 方法
        └── res/
            ├── layout/activity_main.xml
            ├── values/{strings,themes}.xml
            ├── xml/file_paths.xml
            └── drawable/ic_launcher.xml
```

## 关键实现说明

**为什么用反射调 LSPatch？** `LSPatch.doCommandLine()` 声明的受检异常 `PatchError` 是包级私有的，Kotlin 直接调用会有可见性问题。所以先用构造器 `LSPatch(Logger, String...)` 建实例，再反射调用 `doCommandLine()`，把 `InvocationTargetException` 里的真实异常抛出来。

**为什么把 CLI fat jar 直接当依赖？** 这个 jar 自带补丁所需的一切（apkzlib、manifest-editor、Gson、commons-io、JCommander、`assets/keystore` 默认签名、`assets/lspatch/so/*` 四架构 native 库），不需要把整个 LSPatch 仓库拖进构建。

**已知前提/坑（需真机验证）：**

- jar 是 Java 17 字节码，必须 AGP 8.x + `sourceCompatibility/targetCompatibility = 17`，并开 `coreLibraryDesugaring`（本项目已配 2.0.4）。若 D8 报 `Unsupported class file major version 61`，把 AGP 升到 8.2+，或改用从 LSPatch 源码把 `:patch` 模块作为本地 module 引入。
- **Shizuku 安装**：Shizuku 进程是 shell 身份，读不到应用私有目录，所以先把生成的 APK `cat > /data/local/tmp/bvp_install.apk`，再 `pm install`。这段逻辑没有在真机上跑过，属最可能需要调的地方。
- 目标 Via 版本建议 **7.5.0**：BetterVia 2.4.0 只对它做了本地适配，Via 更新到 7.6.x 后模块可能失灵。
- 集成模式下以后要换模块/加模块，必须重新集成一次（这是集成模式本身的代价，不是 bug）。

## 构建

本机没有 Android 工具链，**不做本地构建**。请在 Android Studio 打开工程，或在你提供的云端构建环境里执行：

```bash
./gradlew assembleDebug      # 产物在 app/build/outputs/apk/debug/
# 或先 gradle wrapper 生成 gradlew
```

## 权限一览

- `INTERNET`：查 GitHub release 与下载模块
- `REQUEST_INSTALL_PACKAGES`：回退安装
- Shizuku 授权：静默安装（可选，不授权也能用）

## 许可提醒

LSPatch 为 GPL-3.0，二次分发需遵守其协议；BetterVia 为专有软件，仅限个人学习使用，不要商用或二次分发。