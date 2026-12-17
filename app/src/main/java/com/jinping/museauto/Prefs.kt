package com.jinping.museauto

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 所有可调设置，统一存在 SharedPreferences 里。 */
class Prefs(ctx: Context) : MatchCfg {
    private val sp: SharedPreferences = open(ctx)

    var enabled: Boolean
        get() = sp.getBoolean("enabled", true)
        set(v) = sp.edit().putBoolean("enabled", v).apply()

    /** 仅观察：只记录会点什么，不真的点 */
    var observeOnly: Boolean
        get() = sp.getBoolean("observeOnly", false)
        set(v) = sp.edit().putBoolean("observeOnly", v).apply()

    /** 优先点“总是允许此站点”，关掉则只点“允许”（一次性） */
    override var preferAlways: Boolean
        get() = sp.getBoolean("preferAlways", true)
        set(v) = sp.edit().putBoolean("preferAlways", v).apply()

    /** 白名单模式：只批准下面列出的域名 */
    override var whitelistMode: Boolean
        get() = sp.getBoolean("whitelistMode", false)
        set(v) = sp.edit().putBoolean("whitelistMode", v).apply()

    var whitelist: String
        get() = sp.getString("whitelist", "") ?: ""
        set(v) = sp.edit().putString("whitelist", v).apply()

    var blockedKeywords: String
        get() = sp.getString("blocked", DEFAULT_BLOCKED) ?: DEFAULT_BLOCKED
        set(v) = sp.edit().putString("blocked", v).apply()

    var targetPackages: String
        get() = sp.getString("targets", DEFAULT_TARGET) ?: DEFAULT_TARGET
        set(v) = sp.edit().putString("targets", v).apply()

    /** 截屏 OCR 兜底（Android 11+） */
    var ocrFallback: Boolean
        get() = sp.getBoolean("ocr", true)
        set(v) = sp.edit().putBoolean("ocr", v).apply()

    /** 熔断：每分钟最多点击次数 */
    var maxPerMinute: Int
        get() = sp.getInt("maxPerMinute", 20)
        set(v) = sp.edit().putInt("maxPerMinute", v).apply()

    /** 熔断后暂停到的时间戳 */
    var pausedUntil: Long
        get() = sp.getLong("pausedUntil", 0L)
        set(v) = sp.edit().putLong("pausedUntil", v).apply()

    /** 模块版（LSPosed）最近一次在 Muse 进程里报到的时间；近期报到过则无障碍版让路，避免重复点击 */
    var xposedSeenAt: Long
        get() = sp.getLong("xposedSeenAt", 0L)
        set(v) = sp.edit().putLong("xposedSeenAt", v).apply()

    fun xposedActive(): Boolean = System.currentTimeMillis() - xposedSeenAt < 30 * 60_000L

    /** 模块版：在 Muse 进程内伪装“无障碍已开启”，让 Compose/Litho/WebView 生成可读的文字节点 */
    var fakeA11y: Boolean
        get() = sp.getBoolean("fakeA11y", true)
        set(v) = sp.edit().putBoolean("fakeA11y", v).apply()

    /** 卡片没弹出、只有底部「N项任务需要审核」条时，自动点「审核」把卡片叫出来 */
    var autoOpenReview: Boolean
        get() = sp.getBoolean("autoOpenReview", true)
        set(v) = sp.edit().putBoolean("autoOpenReview", v).apply()

    /** 软授权：AI 按固定模板请求批准时，自动点「批准，继续」 */
    var softApprove: Boolean
        get() = sp.getBoolean("softApprove", true)
        set(v) = sp.edit().putBoolean("softApprove", v).apply()

    /** 软授权没有按钮时，自动在输入框发「批准，继续」（只对最新一条模板） */
    var softTypeFallback: Boolean
        get() = sp.getBoolean("softType", false)
        set(v) = sp.edit().putBoolean("softType", v).apply()

    /** 后台批准（通知监听） */
    var bgApprove: Boolean
        get() = sp.getBoolean("bgApprove", true)
        set(v) = sp.edit().putBoolean("bgApprove", v).apply()
    var bgBringFront: Boolean
        get() = sp.getBoolean("bgFront", true)
        set(v) = sp.edit().putBoolean("bgFront", v).apply()
    var bgWake: Boolean
        get() = sp.getBoolean("bgWake", true)
        set(v) = sp.edit().putBoolean("bgWake", v).apply()
    var bgAnyNotif: Boolean
        get() = sp.getBoolean("bgAny", false)
        set(v) = sp.edit().putBoolean("bgAny", v).apply()
    var notifLog: Boolean
        get() = sp.getBoolean("notifLog", true)
        set(v) = sp.edit().putBoolean("notifLog", v).apply()

    /** 后台虚拟屏（root） */
    var vdEnabled: Boolean
        get() = sp.getBoolean("vd", false)
        set(v) = sp.edit().putBoolean("vd", v).apply()
    var vdKeepAwake: Boolean
        get() = sp.getBoolean("vdKeepAwake", true)
        set(v) = sp.edit().putBoolean("vdKeepAwake", v).apply()
    var vdAutoReturn: Boolean
        get() = sp.getBoolean("vdReturn", true)
        set(v) = sp.edit().putBoolean("vdReturn", v).apply()
    val vdW get() = sp.getInt("vdW", 720)
    val vdH get() = sp.getInt("vdH", 1600)
    val vdDpi get() = sp.getInt("vdDpi", 320)

    var vdSpawnAt: Long
        get() = sp.getLong("vdSpawnAt", 0)
        set(v) = sp.edit().putLong("vdSpawnAt", v).commit().let { }
    var autoElevate: Boolean
        get() = sp.getBoolean("autoElevate", true)
        set(v) = sp.edit().putBoolean("autoElevate", v).apply()
    var vdStatus: String?
        get() = sp.getString("vdStatus", null)
        set(v) = sp.edit().putString("vdStatus", v).apply()

    var clickCount: Int
        get() = sp.getInt("clickCount", 0)
        set(v) = sp.edit().putInt("clickCount", v).apply()

    fun targets(): Set<String> = splitList(targetPackages).toSet()
    override fun blocked(): List<String> = splitList(blockedKeywords)
    override fun whitelistDomains(): List<String> = splitList(whitelist).map { it.lowercase(Locale.ROOT).removePrefix("*.") }

    // ---- 操作日志（最近 50 条） ----
    fun log(kind: String, msg: String) {
        val arr = try { JSONArray(sp.getString("log", "[]")) } catch (e: Exception) { JSONArray() }
        val o = JSONObject()
        o.put("t", SimpleDateFormat("MM-dd HH:mm:ss", Locale.ROOT).format(Date()))
        o.put("k", kind)
        o.put("m", msg.take(300))
        val out = JSONArray()
        out.put(o)
        for (i in 0 until minOf(arr.length(), 49)) out.put(arr.get(i))
        sp.edit().putString("log", out.toString()).apply()
    }

    fun logLines(): List<String> {
        val arr = try { JSONArray(sp.getString("log", "[]")) } catch (e: Exception) { JSONArray() }
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            "${o.optString("t")}  [${o.optString("k")}]  ${o.optString("m")}"
        }
    }

    fun clearLog() = sp.edit().putString("log", "[]").apply()

    fun registerListener(l: SharedPreferences.OnSharedPreferenceChangeListener) = sp.registerOnSharedPreferenceChangeListener(l)
    fun unregisterListener(l: SharedPreferences.OnSharedPreferenceChangeListener) = sp.unregisterOnSharedPreferenceChangeListener(l)

    companion object {
        const val NAME = "museauto"

        /** LSPosed 激活时 MODE_WORLD_READABLE 可用（供 XSharedPreferences 读取），否则退回私有模式 */
        @Suppress("DEPRECATION")
        @android.annotation.SuppressLint("WorldReadableFiles")
        fun open(ctx: Context): SharedPreferences = try {
            ctx.getSharedPreferences(NAME, Context.MODE_WORLD_READABLE)
        } catch (e: SecurityException) {
            ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)
        }

        const val DEFAULT_TARGET = "com.facebook.aura"
        val DEFAULT_BLOCKED = listOf(
            "付款", "支付", "购买", "下单", "结账", "订阅", "扣款", "转账", "汇款", "信用卡", "银行卡",
            "删除", "永久", "注销", "清空", "卸载",
            "发布", "发帖", "群发",
            "checkout", "purchase", "payment", "pay now", "place order", "buy", "billing", "credit card",
            "wire transfer", "delete", "permanently", "remove account", "post", "publish"
        ).joinToString("\n")

        fun splitList(s: String): List<String> =
            s.split('\n', ',', '，', ';', '；').map { it.trim() }.filter { it.isNotEmpty() }
    }
}
