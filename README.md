# MuseAutoApprove

针对 **Muse（`com.facebook.aura`）** 的自动批准工具，v1.6.2。

Muse 在每次调用工具/站点前会弹出审批卡片（有时只显示底部「N 项任务需要审核」的折叠条），手动点很烦。本模块把这些批准动作自动化，同时保留一组高危关键词拦截，避免把「付款 / 删除 / 发布」一类的确认也一并点掉。

## v1.6.2 新增

- **后台虚拟屏（需 root / Shizuku / adb）**
  - 独立守护进程（`app_process` 起的 `VdDaemon`，root 下 uid 1000、Shizuku/adb 下 uid 2000）建一块常驻但看不见的全屏虚拟屏，App 被划掉也不影响。
  - 你离开 Muse 约 3 秒（或熄屏）就把 Muse 的任务挪到虚拟屏上：它在系统眼里一直是前台、一直在画，所以无障碍/模块都能看到卡片，自动批准照常工作。
  - 要用 Muse 时：点通知栏「拉回 Muse」、桌面「打开 Muse」图标，模块开着时直接点 Muse 图标也会自动拉回（从最近任务里点拉不回来）。拉回后在手机屏上用，离开约 3 秒再自动放回去。
  - 与 App 的通信走 `Settings.Global`（`museauto_vd_cfg` / `museauto_vd_cmd` / `museauto_vd_st`），有抽象 socket 单实例锁和三秒防抖动（频繁来回切会自动放缓）。
  - **熄屏保持**（Android 13+）：给虚拟屏所在电源组单独锁亮 + CPU 不睡，熄屏后 Muse 不被暂停；较耗电，可关。
- **后台批准（通知，通知监听）**
  - Muse 在后台不绘制界面，只能从通知入手：通知带「允许/批准」按钮就直接触发，Muse 不出前台；没有按钮但像审批通知时，可亮屏拉起 Muse 批完再切回原应用（锁屏有密码时做不到）。
  - 所有 Muse 通知的标题/正文/按钮名都会写进日志，方便确认它到底发了什么、这条路走不走得通。
- **一键提权（`Elevator`）**：按 root → Shizuku → 已授 `WRITE_SECURE_SETTINGS`（adb 授过）的顺序拿 shell 通道，然后自动授予本应用 `WRITE_SECURE_SETTINGS`、打开无障碍、打开通知使用权、加电池优化白名单。之后 App 自己就能保活，不必每次手点。
- **自启与自愈**：`BootReceiver` 在开机、应用更新（`MY_PACKAGE_REPLACED`）、被系统杀掉后重新提权并按需拉起守护进程；守护进程自带看门狗，无障碍服务/通知使用权被系统关掉会自动再打开。
- **「打开 Muse」入口**：`PullBackActivity` 先把 Muse 从虚拟屏拉回手机屏再打开，通知按钮和桌面快捷图标都走这里。

## 功能

- **双引擎**
  - **LSPosed 模块**：注入 Muse 进程，只挂系统通用 View 层；可在进程内伪装「无障碍已开启」，让 Compose / Litho / WebView 生成可读的文字节点。
  - **无障碍服务**：不依赖 root，用 AccessibilityService 读窗口内容并点击；Android 11+ 再配 **截屏 OCR**（ML Kit 中文识别）作为兜底，覆盖控件文字抓不到的情况。
  - 两套可同时安装，模块版近期报到时无障碍版自动让路，避免重复点击。
- **三种触发场景**
  - 批准卡片弹窗：优先点「总是允许此站点」，可切换为只点「允许」。
  - 底部折叠审核条：自动点「审核」把卡片叫出来再批准。
  - 软授权：AI 按固定模板请求批准时，自动点「批准，继续」；没有按钮时可选在输入框直接发「批准，继续」。
- **高危词拦截**：`DEFAULT_BLOCKED` 命中即跳过并记录，不点。默认覆盖付款 / 支付 / 购买 / 下单 / 结账 / 订阅 / 扣款 / 转账 / 信用卡，删除 / 永久 / 注销 / 清空 / 卸载，发布 / 发帖 / 群发，以及对应英文词（`checkout` / `payment` / `place order` / `delete` / `publish` …）。通知这条路同样先过拦截词表。
  - 从 v1.3.0 起，**不拦截「发送」「send」**，常规发送动作可以正常批准（v1.6.2 源码里这两个词又被加回默认表，本次发布前已移除）。
- **其他开关**
  - 白名单模式：只批准列出的域名。
  - 仅观察模式：只记录「本来会点什么」，不实际点击。
  - 熔断保护：默认每分钟最多 20 次点击，超限自动暂停，防止异常界面里连点（熔断同样管通知批准）。
  - 操作日志：最近 50 条，带时间戳与类别（服务 / 通知 / 跳过 / 提权 / 虚拟屏），可在应用内查看/清空。

## 安装与使用

1. 安装 `MuseAutoApprove-1.6.2.apk`。
2. **无障碍版**：设置 → 无障碍 → 找到「Muse 自动批准」→ 开启（或用应用内「⚡ 一键提权」自动开）。
3. **模块版（可选，需 root + LSPosed）**：在 LSPosed 里启用本模块，作用域勾选 `com.facebook.aura`，然后重启 Muse 进程。
4. **后台批准（可选）**：设置 → 通知使用权 → 启用「Muse 自动批准」。
5. **后台虚拟屏（可选，需 root / Shizuku / adb）**：打开「启用后台虚拟屏」，用 root 或 Shizuku 会自动启动守护进程并保活；只有 adb 时点「复制 adb 启动命令」在电脑上执行一次（重启手机后要再执行一次）。
6. 打开应用调开关：是否优先「总是允许此站点」、白名单、仅观察、OCR 兜底、软授权、每分钟上限、高危词表、虚拟屏与通知相关选项。

## 软授权使用前提与 Muse 提示词模板

软授权（`softApprove`）只会对 **按固定模板请求批准** 的消息动手（点「批准，继续」）。所以开启之前，先把 Muse 的风险拦截汇报固定成同一种格式：拦截时不要写散文解释，只输出一条固定模板消息，并带一个文字为「批准，继续」的快捷按钮。否则每条消息的措辞都不一样，模块认不出来，就会一直跳过。

把下面这段直接复制发给 Muse（建议先在一段新对话里发，确认它从此按模板回）：

```text
以后当操作被系统风险检查或权限拦截、需要我口头/消息确认才能继续时，不要写散文解释，严格只按以下固定模板输出一条消息，并附带一个文字为「批准，继续」的快捷按钮：

动作：<一句话说明卡住的具体操作>
拦截：<一句话说明拦截原因>
批准后：<批准后接着执行的动作>
回复词：批准，继续
```

模板就位后：

- 打开「软授权」，模块会在**最新一条**模板消息上点那个「批准，继续」按钮。
- 若 Muse 有时只出文字、不给按钮，可再打开「没按钮时直接发『批准，继续』」（`softTypeFallback`）；它只对最新一条模板生效，不会对着旧消息乱发。
- 第一次用建议先开「仅观察」，在操作日志里看几轮它打算点哪条、跳过哪条，确认只命中这类模板再关掉仅观察。

## 编译

- 环境：JDK 17、Android SDK（`compileSdk = 35`、`buildToolsVersion = 35.0.0`），Gradle 8.10.2 + AGP 8.7.3、Kotlin 2.0.21。
- 依赖：`de.robv.android.xposed:api:82`（`compileOnly`，走 `https://api.xposed.info/` 仓库）、ML Kit 中文文字识别、kotlinx-coroutines、Shizuku `api`/`provider` 13.1.5。
- 本地：

  ```bash
  gradle :app:assembleRelease
  # 产物：app/build/outputs/apk/release/app-release.apk
  ```

- **签名**：若仓库根目录存在 `release.jks`，release 构建使用它（别名 `museauto`，密码取环境变量 `KS_PASS`，默认 `museauto`）；**不存在则自动回退到 debug 签名**，所以 CI / 干净检出无需任何 keystore 也能直接出包。自己分发时请放好自己的 `release.jks` 并设置 `KS_PASS`。
- **CI**：`.github/workflows/build.yml` 在 push / 手动触发时用 JDK 17 + Gradle 8.10.2 跑 `:app:assembleRelease`，产物作为 artifact `MuseAutoApprove` 上传。

## 目录

```
app/src/main/java/com/jinping/museauto/
  MainActivity.kt        设置界面（提权、状态、日志）
  Prefs.kt               全部设置项 + 默认值（含 DEFAULT_BLOCKED）
  Matcher.kt             文本匹配规则（MatchCfg）
  AutoApproveService.kt  无障碍服务与点击逻辑、虚拟屏状态通知
  NotifService.kt        通知监听：从 Muse 通知里批准 / 拉起
  Elevator.kt            自动提权（root / Shizuku / WRITE_SECURE_SETTINGS）
  BootReceiver.kt        开机、更新后重新提权并拉起守护进程
  PullBackActivity.kt    「打开 Muse」：先从虚拟屏拉回再打开
  vd/VdClient.kt         App 侧：拉起守护进程、发命令、读状态
  vd/VdDaemon.kt         独立守护进程：虚拟屏、自动挪屏、看门狗
  xposed/XposedEntry.kt  LSPosed 入口与钩子
  xposed/LogReceiver.kt  进程内日志回传
app/build.gradle.kts     signingConfigs / 签名回退
.github/workflows/build.yml
```

## 注意

- 只用于自己在自己设备上的 Muse。它会替你点「允许」，所以关闭仅观察模式前请先把高危词表按自己的习惯补全。
- 虚拟屏守护进程以 root / Shizuku / adb 身份常驻，权限比 App 本身大；不想要时关掉「启用后台虚拟屏」，或执行 `quit` 命令结束。
- 「熄屏后虚拟屏保持工作」在 Android 13+ 才生效，会明显更耗电。
- 通知监听这条路依赖 Muse 自己发通知；Muse 后台根本不发通知时走不通，看日志里有没有「通知」条目判断。
- `xposedsharedprefs` 需要 LSPosed 激活后才能以 `MODE_WORLD_READABLE` 共享设置，未激活时自动退回私有模式。
