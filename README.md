# BetterViaPatcher

给 [Via 浏览器](https://viayoo.com/) 打上 [BetterVia](https://github.com/JiGuroLGC/BetterVia) 模块的安卓工具，全程在手机上完成。

选择一份 Via 安装包，App 会取最新的 BetterVia 模块，用集成模式合并成一份新的 APK 并现场签名，产物可直接安装。不需要电脑，也不需要保留 LSPatch 管理器。

当前版本：**2.8** · [下载 Release](https://github.com/yhdmgf/via/releases/latest)

## 功能

- **模块自动更新**：读取 BetterVia 的 Releases，取最新版本的 APK 存入应用私有目录；版本未变时复用本地文件，版本变化时自动下载新版。
- **本地选择 Via**：通过系统文件选择器选入 Via 安装包，无需存储权限，并显示识别到的包名与体积。
- **集成模式合并**：把模块直接嵌进 Via，生成独立的完整 APK，安装后即为带模块的 Via。
- **现场签名**：内置一套测试签名；也可指定自己的 keystore，填写库密码、别名与别名密码，私钥格式会在设备上转换成系统可读的 keystore。
- **可选输出包名**：留空保持原包名，填写后生成改过包名的副本。
- **包名状态不串**：原包名只以源包为准，改完名不会污染下一次运行；成品交付前会再核一遍包名。遇到同名不同签名的旧包时给出「卸载重装 / 换个包名」两种处理，不再静默装不上。
- **可选输出目录**：默认写入应用私有目录，也可授权一个文件夹，生成后自动导出过去。
- **Shizuku 静默安装**：授权后直接安装产物；未授权则回退系统安装界面。
- **记住配置**：签名文件、密码、别名、输出目录、包名等设置下次打开仍在。
- **自身可更新**：启动时对比本仓库 Release，有新版会显示更新日志并可直接下载安装。
- **出错可见**：异常以可复制的弹窗呈现，堆栈不会被吞掉。

## 使用

1. 首次打开，在引导页完成 Shizuku 授权（也可先跳过，稍后在主页授权）。
2. 点「检测最新版本」，拉取并缓存最新的 BetterVia 模块。
3. 选择本地的 Via 安装包。
4. 选择签名方式（默认内置测试签名），按需设置输出目录与包名。
5. 点「开始集成」，完成后点「安装」。

## 环境要求

| 项目 | 要求 |
| --- | --- |
| 系统 | Android 8.0（API 26）及以上 |
| 目标应用 | Via 7.5.0（包名 `mark.via`） |
| 模块 | BetterVia 2.4.0 |
| 安装方式 | 建议安装 [Shizuku](https://github.com/RikkaApps/Shizuku)，以获得静默安装能力 |

## 相关项目

- [JiGuroLGC/BetterVia](https://github.com/JiGuroLGC/BetterVia) —— 让 Via 浏览器变得更好的 Xposed 模块，本工具的模块来源。
- [LSPatch](https://github.com/LSPosed/LSPatch) —— 提供集成模式与补丁核心。
- [Shizuku](https://github.com/RikkaApps/Shizuku) —— 提供免 root 的安装能力。

## 构建

仓库自带两个 GitHub Actions 工作流，均为**手动触发**：

- `Build APK`：构建 debug 包并作为 artifact 上传。
- `Release APK`：构建 release 包，对齐后用固定密钥签名，以当前 `versionName` 为标签发布到 Releases。

签名材料不入库，构建时由 Actions Secrets 注入：

| Secret | 内容 |
| --- | --- |
| `SIGN_KEY_PK8_B64` | PKCS#8 私钥的 Base64 |
| `SIGN_CERT_DER_B64` | X.509 证书（DER）的 Base64 |

本地构建需要 JDK 17 与 Android SDK：

```bash
./gradlew assembleDebug     # app/build/outputs/apk/debug/
./gradlew assembleRelease   # app/build/outputs/apk/release/（未签名）
```

## 工程结构

```
via/
├── .github/workflows/
│   ├── build-apk.yml                  # 手动：构建 debug 包
│   └── release.yml                    # 手动：构建、签名、发布
└── app/
    ├── libs/lspatch-cli.jar           # 补丁核心
    └── src/main/
        ├── assets/                    # 模块注入所需 native 库与签名材料
        ├── java/com/bvp/patcher/
        │   ├── GuideActivity.kt       # 引导页
        │   ├── MainActivity.kt        # 主界面
        │   ├── ModuleRepository.kt    # 查询与下载模块
        │   ├── PatchEngine.kt         # 调用补丁核心
        │   ├── KeystoreFactory.kt     # keystore 读取与转换
        │   ├── ManifestRenamer.kt     # 包名改写
        │   ├── ShizukuShell.kt        # Shizuku 执行与安装
        │   ├── CrashScreen.kt         # 异常展示
        │   └── App.kt                 # 全局异常捕获
        └── res/                       # 布局、颜色、图标
```

## 许可证

Copyright (C) 2026 yhdmgf

本项目源码采用 [GNU General Public License v3.0](LICENSE)（GPL-3.0）。之所以换成 GPL-3.0，是因为集成本身依赖的 LSPatch 就是 GPL-3.0，协议保持一致才干净。

Via 浏览器与 BetterVia 模块的版权归各自作者所有，本仓库不分发这两者的安装包。
