# MuseAutoApprove

针对 **Muse（`com.facebook.aura`）** 的自动批准工具，v1.3.0。

Muse 在每次调用工具/站点前会弹出审批卡片（有时只显示底部「N 项任务需要审核」的折叠条），手动点很烦。本模块把这些批准动作自动化，同时保留一组高危关键词拦截，避免把「付款 / 删除 / 发布」一类的确认也一并点掉。

## 功能

- **双引擎**
  - **LSPosed 模块**：注入 Muse 进程，只挂系统通用 View 层；可在进程内伪装「无障碍已开启」，让 Compose / Litho / WebView 生成可读的文字节点。
  - **无障碍服务**：不依赖 root，用 AccessibilityService 读窗口内容并点击；Android 11+ 再配 **截屏 OCR**（ML Kit 中文识别）作为兜底，覆盖控件文字抓不到的情况。
  - 两套可同时安装，模块版近期报到时无障碍版自动让路，避免重复点击。
- **三种触发场景**
  - 批准卡片弹窗：优先点「总是允许此站点」，可切换为只点「允许」。
  - 底部折叠审核条：自动点「审核」把卡片叫出来再批准。
  - 软授权：AI 按固定模板请求批准时，自动点「批准，继续」；没有按钮时可选在输入框直接发「批准，继续」。
- **高危词拦截**：`DEFAULT_BLOCKED` 命中即跳过并记录，不点。默认覆盖付款 / 支付 / 购买 / 下单 / 结账 / 订阅 / 扣款 / 转账 / 信用卡，删除 / 永久 / 注销 / 清空 / 卸载，发布 / 发帖 / 群发，以及对应英文词（`checkout` / `payment` / `place order` / `delete` / `publish` …）。
  - 从 v1.3.0 起，**不再拦截「发送」「send」**，常规发送动作可以正常批准。
- **其他开关**
  - 白名单模式：只批准列出的域名。
  - 仅观察模式：只记录「本来会点什么」，不实际点击。
  - 熔断保护：默认每分钟最多 20 次点击，超限自动暂停，防止异常界面里连点。
  - 操作日志：最近 50 条，带时间戳与类别，可在应用内查看/清空。

## 安装与使用

1. 安装 `MuseAutoApprove-1.3.apk`。
2. **无障碍版**：设置 → 无障碍 → 找到「Muse 自动批准」→ 开启。
3. **模块版（可选，需 root + LSPosed）**：在 LSPosed 里启用本模块，作用域勾选 `com.facebook.aura`，然后重启 Muse 进程。
4. 打开应用调开关：是否优先「总是允许此站点」、白名单、仅观察、OCR 兜底、软授权、每分钟上限、高危词表。

## 编译

- 环境：JDK 17、Android SDK（`compileSdk = 35`、`buildToolsVersion = 35.0.0`），Gradle 8.10.2 + AGP 8.7.3、Kotlin 2.0.21。
- 本地：

  ```bash
  gradle :app:assembleRelease
  # 产物：app/build/outputs/apk/release/app-release.apk
  ```

- **签名**：若仓库根目录存在 `release.jks`，release 构建使用它（别名 `museauto`，密码取环境变量 `KS_PASS`，默认 `museauto`）；**不存在则自动回退到 debug 签名**，所以 CI / 干净检出无需任何 keystore 也能直接出包（v1.3.0 起）。自己分发时请放好自己的 `release.jks` 并设置 `KS_PASS`。
- **CI**：`.github/workflows/build.yml` 在 push / 手动触发时用 JDK 17 + Gradle 8.10.2 跑 `:app:assembleRelease`，产物作为 artifact `MuseAutoApprove` 上传。

## 目录

```
app/src/main/java/com/jinping/museauto/
  MainActivity.kt        设置界面
  Prefs.kt               全部设置项 + 默认值（含 DEFAULT_BLOCKED）
  Matcher.kt             文本匹配规则（MatchCfg）
  AutoApproveService.kt  无障碍服务与点击逻辑
  xposed/XposedEntry.kt  LSPosed 入口与钩子
  xposed/LogReceiver.kt  进程内日志回传
app/build.gradle.kts     signingConfigs / 签名回退
.github/workflows/build.yml
```

## 注意

- 只用于自己在自己设备上的 Muse。它会替你点「允许」，所以关闭仅观察模式前请先把高危词表按自己的习惯补全。
- `xposedsharedprefs` 需要 LSPosed 激活后才能以 `MODE_WORLD_READABLE` 共享设置，未激活时自动退回私有模式。
