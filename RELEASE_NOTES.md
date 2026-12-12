## 修复

- **包名共存真正跑通了**。改名本身 2.2 已经正常（`mark.via → com.jj`），但紧接着 LSPatch 会报 `get original signature failed`：它打补丁前要读输入包的签名证书，而我们重写 zip 换清单后旧签名已全部失效。现在改名后会用 apksig 立刻重签一次（签名材料取自你选的那份 keystore，默认就是内置测试签名），LSPatch 就能正常读证书、继续打补丁。已离线用 Via 7.5.0 + BetterVia 2.4.0 跑通「改名 com.jj → 重签 → 集成 → 出包」，成品清单里 `package = com.jj`。

## 保持

- 右上角版本号可点击手动检查更新。
- BetterVia 点开是版本列表，可翻页、展开看更新说明。
- 日志不再自己跳到底部。
