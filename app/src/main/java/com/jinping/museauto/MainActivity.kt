package com.jinping.museauto

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    private lateinit var prefs: Prefs
    private lateinit var status: TextView
    private lateinit var logView: TextView
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, k ->
        if (k == "log" || k == "pausedUntil" || k == "clickCount" || k == "xposedSeenAt") runOnUiThread { refresh() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        detectChannel()

        val dp = resources.displayMetrics.density
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding((16 * dp).toInt(), (16 * dp).toInt(), (16 * dp).toInt(), (32 * dp).toInt()) }

        status = TextView(this).apply { textSize = 15f; setTypeface(null, Typeface.BOLD) }
        root.addView(status)

        root.addView(button("⚡ 一键提权（root / Shizuku / adb 自动拿权限）") { elevate() })
        root.addView(switch("开机、更新后、被关掉时自动提权", prefs.autoElevate) { prefs.autoElevate = it })
        root.addView(button("① 打开无障碍设置，启用「Muse 自动批准」") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        root.addView(button("② 关闭电池优化（防止被系统杀掉）") { askIgnoreBattery() })
        root.addView(button("③ 后台批准：打开通知使用权，启用「Muse 自动批准」") {
            startActivity(android.content.Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
        })
        root.addView(header("后台虚拟屏（需 root / Shizuku / adb）"))
        root.addView(TextView(this).apply { textSize = 13f; text = "（守护进程独立运行，本 App 被划掉也不影响；它会顺便盯着无障碍，被关就重新打开。）\n用 root 建一块看不见的虚拟屏，把 Muse 放上去常驻，它一直算前台、一直在画，自动批准照常工作。要用 Muse 时：模块开着就直接点 Muse 图标，会自动拉回；也可以点通知栏「拉回 Muse」或桌面「打开 Muse」图标。从最近任务里点它拉不回来。离开 Muse 约 3 秒后自动放回虚拟屏。root 或 Shizuku 下会自动启动和保活；只有 adb 时用下面的按钮复制命令，手机重启后要再执行一次。" })
        root.addView(switch("启用后台虚拟屏", prefs.vdEnabled) { on ->
            prefs.vdEnabled = on
            Thread {
                val r = if (on) com.jinping.museauto.vd.VdClient.ensure(this) else { com.jinping.museauto.vd.VdClient.stop(this); "已关闭" }
                main.post { toast(r); refresh() }
            }.start()
            main.postDelayed({ refresh() }, 3000)
        })
        root.addView(switch("离开 Muse 后自动放回虚拟屏", prefs.vdAutoReturn) { prefs.vdAutoReturn = it })
        root.addView(switch("熄屏后虚拟屏保持工作（Android 13+，较耗电）", prefs.vdKeepAwake) {
            prefs.vdKeepAwake = it
            Thread { com.jinping.museauto.vd.VdClient.writeCfg(this) }.start()
        })
        root.addView(button("把 Muse 拉回手机屏") {
            Thread { com.jinping.museauto.vd.VdClient.cmd(this, "pull") }.start(); main.postDelayed({ refresh() }, 1500)
        })
        root.addView(button("现在把 Muse 放到虚拟屏") {
            if (!prefs.vdEnabled) toast("先打开上面的开关")
            else Thread { com.jinping.museauto.vd.VdClient.ensure(this); com.jinping.museauto.vd.VdClient.cmd(this, "push") }.start()
            main.postDelayed({ refresh() }, 2500)
        })
        root.addView(button("没有 root/Shizuku：复制 adb 启动命令") {
            val cm = getSystemService(android.content.ClipboardManager::class.java)
            cm.setPrimaryClip(android.content.ClipData.newPlainText("adb", com.jinping.museauto.vd.VdClient.adbCmd(this)))
            toast("已复制，电脑上执行；重启手机后需再执行一次")
        })
        root.addView(header("后台批准（通知，备用）"))
        root.addView(TextView(this).apply { textSize = 13f; text = "Muse 在后台时不画界面，只能靠它的通知。通知带「允许/批准」按钮就直接点，Muse 不出前台；没按钮就亮屏拉起 Muse 批完再切回原应用（锁屏有密码时做不到）。Muse 若后台根本不发通知，这条路就走不通，看下面日志里有没有 [通知] 条目。" })
        root.addView(switch("后台批准总开关", prefs.bgApprove) { prefs.bgApprove = it })
        root.addView(switch("通知没按钮时：拉起 Muse 批完再切回", prefs.bgBringFront) { prefs.bgBringFront = it })
        root.addView(switch("熄屏时先亮屏（仅无密码锁屏）", prefs.bgWake) { prefs.bgWake = it })
        root.addView(switch("Muse 任何通知都拉起检查（不只像审批的）", prefs.bgAnyNotif) { prefs.bgAnyNotif = it })
        root.addView(switch("把 Muse 的通知内容写进日志", prefs.notifLog) { prefs.notifLog = it })
        root.addView(header("模块版（LSPosed，需 root）"))
        root.addView(TextView(this).apply { textSize = 13f; text = "在 LSPosed 里启用本模块，作用域勾选 Muse（com.facebook.aura），然后强行停止 Muse 再打开。模块在跑时无障碍版会自动让路，两者不会重复点击。改设置后约 3 秒生效；改「伪装无障碍」需重启 Muse。" })
        root.addView(switch("模块：伪装无障碍已开启（让 Compose/WebView 暴露文字）", prefs.fakeA11y) { prefs.fakeA11y = it })
        root.addView(button("恢复（解除熔断暂停）") { prefs.pausedUntil = 0; refresh() })

        root.addView(header("开关"))
        root.addView(switch("总开关", prefs.enabled) { prefs.enabled = it })
        root.addView(switch("仅观察（只记录，不点击）", prefs.observeOnly) { prefs.observeOnly = it })
        root.addView(switch("优先点「总是允许此站点」（关掉则只点「允许」）", prefs.preferAlways) { prefs.preferAlways = it })
        root.addView(switch("卡片没弹出时自动点底部「审核」", prefs.autoOpenReview) { prefs.autoOpenReview = it })
        root.addView(switch("软授权：AI 按模板请求批准时自动点「批准，继续」", prefs.softApprove) { prefs.softApprove = it })
        root.addView(switch("软授权没按钮时，自动发送「批准，继续」", prefs.softTypeFallback) { prefs.softTypeFallback = it })
        root.addView(switch("截屏 OCR 兜底（Android 11+）", prefs.ocrFallback) { prefs.ocrFallback = it })
        root.addView(switch("白名单模式（只批准下列域名）", prefs.whitelistMode) { prefs.whitelistMode = it })

        root.addView(header("白名单域名（每行一个，含子域名）"))
        root.addView(edit(prefs.whitelist, 3) { prefs.whitelist = it })
        root.addView(header("拦截关键词（卡片出现这些词就不点，并通知你）"))
        root.addView(edit(prefs.blockedKeywords, 6) { prefs.blockedKeywords = it })
        root.addView(header("目标应用包名（每行一个）"))
        root.addView(edit(prefs.targetPackages, 2) { prefs.targetPackages = it })
        root.addView(header("熔断：每分钟最多点击次数"))
        root.addView(EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(prefs.maxPerMinute.toString())
            setOnFocusChangeListener { _, has -> if (!has) prefs.maxPerMinute = text.toString().toIntOrNull()?.coerceIn(1, 200) ?: 20 }
        })

        root.addView(header("操作日志"))
        root.addView(button("清空日志") { prefs.clearLog(); refresh() })
        logView = TextView(this).apply { textSize = 12f; setTextIsSelectable(true); typeface = Typeface.MONOSPACE }
        root.addView(logView)

        setContentView(ScrollView(this).apply { addView(root, MATCH_PARENT, WRAP_CONTENT) })
    }

    override fun onResume() { super.onResume(); prefs.registerListener(listener); detectChannel(); refresh() }
    override fun onPause() { super.onPause(); prefs.unregisterListener(listener) }

    @Volatile private var elevLabel = "检测中…"

    private fun toast(s: String) = android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show()

    private fun elevate() {
        if (Elevator.shizukuPresentButNoPerm()) { Elevator.requestShizuku(); toast("先在弹窗里允许 Shizuku，再点一次"); return }
        toast("提权中…")
        Thread {
            val r = Elevator.elevateAll(this)
            prefs.log("提权", "${r.channel}: " + r.lines.joinToString("；"))
            if (r.ok && prefs.vdEnabled) com.jinping.museauto.vd.VdClient.ensure(this)
            main.post {
                if (r.ok) toast("已用 ${r.channel} 提权") else {
                    val cm = getSystemService(android.content.ClipboardManager::class.java)
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("adb", "adb shell pm grant $packageName android.permission.WRITE_SECURE_SETTINGS"))
                    toast("没有 root/Shizuku。adb 授权命令已复制，执行一次后再点")
                }
                refresh()
            }
        }.start()
    }

    private fun detectChannel() { Thread { val c = Elevator.available(this); elevLabel = when (c) {
        Elevator.Channel.ROOT -> "root"; Elevator.Channel.SHIZUKU -> "Shizuku"
        Elevator.Channel.SECURE_SETTINGS -> "adb 已授权"; Elevator.Channel.NONE -> if (Elevator.shizukuPresentButNoPerm()) "Shizuku（未授权，点⚡）" else "无" }
        main.post { refresh() } }.start() }

    private fun refresh() {
        val on = serviceEnabled()
        val paused = System.currentTimeMillis() < prefs.pausedUntil
        status.text = buildString {
            append(if (on) "● 无障碍服务：已启用" else "○ 无障碍服务：未启用（点下面第①步）")
            append(if (com.jinping.museauto.xposed.ModuleStatus.isActive()) "\n● LSPosed 模块：已激活" else "\n○ LSPosed 模块：未激活")
            if (prefs.xposedActive()) append("（Muse 内模块在线，无障碍版让路）")
            val st = com.jinping.museauto.vd.VdClient.status(this@MainActivity)
            if (com.jinping.museauto.vd.VdClient.alive(this@MainActivity) && st != null)
                append("\n● 虚拟屏守护：运行中 #${st.displayId}，Muse 在" + (when (st.where) { st.displayId -> "虚拟屏"; 0 -> "手机屏"; -1 -> "未启动"; else -> "屏 #${st.where}" }))
            else if (prefs.vdEnabled) append("\n○ 虚拟屏守护：未运行（看日志）")
            append("\n提权通道：" + elevLabel)
            append("\n累计批准：${prefs.clickCount} 次")
            if (paused) append("\n⚠ 熔断暂停中，点「恢复」解除")
            if (prefs.observeOnly) append("\n仅观察模式：不会真的点")
        }
        logView.text = prefs.logLines().joinToString("\n").ifEmpty { "（暂无）" }
    }

    private fun serviceEnabled(): Boolean {
        val s = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        val me = ComponentName(this, AutoApproveService::class.java).flattenToString()
        return s.split(':').any { it.equals(me, true) || it.equals(ComponentName(this, AutoApproveService::class.java).flattenToShortString(), true) }
    }

    private fun askIgnoreBattery() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            Toast.makeText(this, "已经不受电池优化限制", Toast.LENGTH_SHORT).show(); return
        }
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun header(t: String) = TextView(this).apply {
        text = t; textSize = 13f; setTypeface(null, Typeface.BOLD); setPadding(0, (18 * resources.displayMetrics.density).toInt(), 0, 4)
    }

    private fun button(t: String, f: () -> Unit) = Button(this).apply { text = t; isAllCaps = false; setOnClickListener { f() } }

    @Suppress("DEPRECATION")
    private fun switch(t: String, v: Boolean, f: (Boolean) -> Unit) = Switch(this).apply {
        text = t; isChecked = v; setPadding(0, 8, 0, 8); setOnCheckedChangeListener { _, c -> f(c); refresh() }
    }

    private fun edit(v: String, lines: Int, f: (String) -> Unit) = EditText(this).apply {
        setText(v); minLines = lines; gravity = android.view.Gravity.TOP
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        setOnFocusChangeListener { _: View, has: Boolean -> if (!has) f(text.toString()) }
        addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) { f(s?.toString() ?: "") }
        })
    }
}
