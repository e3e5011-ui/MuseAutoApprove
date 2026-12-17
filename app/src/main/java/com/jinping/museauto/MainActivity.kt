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

        val dp = resources.displayMetrics.density
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding((16 * dp).toInt(), (16 * dp).toInt(), (16 * dp).toInt(), (32 * dp).toInt()) }

        status = TextView(this).apply { textSize = 15f; setTypeface(null, Typeface.BOLD) }
        root.addView(status)

        root.addView(button("① 打开无障碍设置，启用「Muse 自动批准」") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        root.addView(button("② 关闭电池优化（防止被系统杀掉）") { askIgnoreBattery() })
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

    override fun onResume() { super.onResume(); prefs.registerListener(listener); refresh() }
    override fun onPause() { super.onPause(); prefs.unregisterListener(listener) }

    private fun refresh() {
        val on = serviceEnabled()
        val paused = System.currentTimeMillis() < prefs.pausedUntil
        status.text = buildString {
            append(if (on) "● 无障碍服务：已启用" else "○ 无障碍服务：未启用（点下面第①步）")
            append(if (com.jinping.museauto.xposed.ModuleStatus.isActive()) "\n● LSPosed 模块：已激活" else "\n○ LSPosed 模块：未激活")
            if (prefs.xposedActive()) append("（Muse 内模块在线，无障碍版让路）")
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
