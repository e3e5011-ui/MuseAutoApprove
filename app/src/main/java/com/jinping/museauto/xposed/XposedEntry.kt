package com.jinping.museauto.xposed

import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import android.widget.TextView
import com.jinping.museauto.Decision
import com.jinping.museauto.Element
import com.jinping.museauto.MatchCfg
import com.jinping.museauto.Matcher
import com.jinping.museauto.Prefs
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.util.Collections
import java.util.WeakHashMap

/**
 * LSPosed 模块入口。只挂系统通用的类（WindowManagerGlobal、View、AccessibilityManager），
 * 不碰 Muse 的混淆类，所以 Muse 更新后一般不需要改。
 */
class XposedEntry : IXposedHookLoadPackage {

    override fun handleLoadPackage(lp: XC_LoadPackage.LoadPackageParam) {
        if (lp.packageName == MODULE_PKG) {
            XposedHelpers.findAndHookMethod(
                "com.jinping.museauto.xposed.ModuleStatus", lp.classLoader, "isActive",
                XC_MethodReplacement.returnConstant(true)
            )
            return
        }
        val cfg = XCfg()
        if (lp.packageName !in cfg.targets()) return
        if (lp.processName != lp.packageName) return // 只在主进程

        XposedBridge.log("[MuseAuto] loaded into ${lp.packageName}")

        if (cfg.fakeA11y) {
            try {
                val am = XposedHelpers.findClass("android.view.accessibility.AccessibilityManager", lp.classLoader)
                XposedBridge.hookAllMethods(am, "isEnabled", XC_MethodReplacement.returnConstant(true))
            } catch (t: Throwable) { XposedBridge.log(t) }
        }

        // 拿到 Context 用于回传日志
        XposedHelpers.findAndHookMethod(Application::class.java, "onCreate", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                Scanner.ctx = param.thisObject as Context
                Scanner.report("hello", "模块已注入 ${lp.packageName}")
            }
        })

        // 你在桌面点 Muse 图标、而 Muse 正在虚拟屏上：通知 App 把它拉回手机屏
        XposedHelpers.findAndHookMethod(android.app.Activity::class.java, "onNewIntent", Intent::class.java, object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                try {
                    val i = param.args[0] as? Intent ?: return
                    if (i.action != Intent.ACTION_MAIN || i.categories?.contains(Intent.CATEGORY_LAUNCHER) != true) return
                    if (i.getBooleanExtra("museauto", false)) return
                    val a = param.thisObject as android.app.Activity
                    @Suppress("DEPRECATION")
                    val d = if (android.os.Build.VERSION.SDK_INT >= 30) a.display?.displayId ?: 0 else a.windowManager.defaultDisplay.displayId
                    if (d != 0) Scanner.report("pull", "桌面点了 Muse（在屏 #$d）")
                } catch (_: Throwable) {}
            }
        })

        // 每个窗口（Activity、Dialog、PopupWindow、BottomSheet）加到屏幕上时挂监听
        val wmg = XposedHelpers.findClass("android.view.WindowManagerGlobal", lp.classLoader)
        XposedBridge.hookAllMethods(wmg, "addView", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                (param.args.getOrNull(0) as? View)?.let { Scanner.attach(it, cfg) }
            }
        })
    }

    companion object { const val MODULE_PKG = "com.jinping.museauto" }
}

/** 从模块自己的设置里读配置（需要 LSPosed 的新版 XSharedPreferences）。 */
class XCfg : MatchCfg {
    private val sp = XSharedPreferences(XposedEntry.MODULE_PKG, Prefs.NAME)
    private var last = 0L
    private fun r(): XSharedPreferences {
        val now = SystemClock.uptimeMillis()
        if (now - last > 3000) { sp.reload(); last = now }
        return sp
    }
    val enabled get() = r().getBoolean("enabled", true)
    val observeOnly get() = r().getBoolean("observeOnly", false)
    val fakeA11y get() = r().getBoolean("fakeA11y", true)
    val softApprove get() = r().getBoolean("softApprove", true)
    val softType get() = r().getBoolean("softType", false)
    val autoOpenReview get() = r().getBoolean("autoOpenReview", true)
    val maxPerMinute get() = r().getInt("maxPerMinute", 20)
    override val preferAlways get() = r().getBoolean("preferAlways", true)
    override val whitelistMode get() = r().getBoolean("whitelistMode", false)
    override fun blocked() = Prefs.splitList(r().getString("blocked", Prefs.DEFAULT_BLOCKED) ?: Prefs.DEFAULT_BLOCKED)
    override fun whitelistDomains() = Prefs.splitList(r().getString("whitelist", "") ?: "").map { it.lowercase().removePrefix("*.") }
    fun targets() = Prefs.splitList(r().getString("targets", Prefs.DEFAULT_TARGET) ?: Prefs.DEFAULT_TARGET).toSet()
}

object Scanner {
    @Volatile var ctx: Context? = null
    private val main = Handler(Looper.getMainLooper())
    private val roots = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val pending = WeakHashMap<View, Boolean>()
    private val clicks = ArrayDeque<Long>()
    private var pausedUntil = 0L
    private var lastCard = ""
    private var lastCardAt = 0L
    private var lastSkip = ""
    private var lastHeartbeat = 0L

    fun attach(root: View, cfg: XCfg) {
        if (!roots.add(root)) return
        val trigger = ViewTreeObserver.OnPreDrawListener { schedule(root, cfg); true }
        val layout = ViewTreeObserver.OnGlobalLayoutListener { schedule(root, cfg) }
        root.viewTreeObserver.addOnPreDrawListener(trigger)
        root.viewTreeObserver.addOnGlobalLayoutListener(layout)
        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) {
                try { v.viewTreeObserver.removeOnPreDrawListener(trigger); v.viewTreeObserver.removeOnGlobalLayoutListener(layout) } catch (_: Throwable) {}
                roots.remove(v)
            }
        })
        schedule(root, cfg)
    }

    /** 节流：同一窗口 250ms 内最多扫一次 */
    private fun schedule(root: View, cfg: XCfg) {
        if (pending[root] == true) return
        pending[root] = true
        main.postDelayed({
            pending.remove(root)
            try { scan(root, cfg) } catch (t: Throwable) { XposedBridge.log(t) }
        }, 250)
    }

    private class Hit(val view: View, val virtualId: Int?, val provider: AccessibilityNodeProvider?)

    private fun scan(root: View, cfg: XCfg) {
        if (!root.isShown || !cfg.enabled) return
        val now = System.currentTimeMillis()
        if (now < pausedUntil) return
        heartbeat(now)

        val els = ArrayList<Element>()
        collect(root, els)
        if (els.isEmpty()) return
        val h = root.resources.displayMetrics.heightPixels

        when (val d = Matcher.decide(els, cfg, h)) {
            is Decision.None -> if (!openReview(root, els, cfg, now)) softApprove(root, els, cfg, now)
            is Decision.Skip -> {
                if (d.cardText != lastSkip) { lastSkip = d.cardText; report("跳过", "${d.reason}: ${d.cardText.take(80)}") }
            }
            is Decision.Click -> {
                val key = d.cardText + "|" + d.label
                if (key == lastCard && now - lastCardAt < 3000) return
                lastCard = key; lastCardAt = now
                val where = d.domains.joinToString().ifEmpty { d.cardText.take(60) }
                if (cfg.observeOnly) { report("观察", "会点「${d.label}」: $where"); return }

                while (clicks.isNotEmpty() && now - clicks.first() > 60_000) clicks.removeFirst()
                if (clicks.size >= cfg.maxPerMinute) {
                    pausedUntil = now + 5 * 60_000
                    report("熔断", "1 分钟内点击 ${clicks.size} 次，暂停 5 分钟"); return
                }
                val ok = click(root, d.target)
                if (ok) { clicks.addLast(now); report("批准·模块", "「${d.label}」$where") }
                else report("失败", "模块点击失败「${d.label}」$where")
            }
        }
    }

    private var lastReviewAt = 0L

    /** 卡片没直接弹出、只有底部「N项任务需要审核 · 审核」条时，先点「审核」 */
    private fun openReview(root: View, els: List<Element>, cfg: XCfg, now: Long): Boolean {
        if (!cfg.autoOpenReview) return false
        val b = Matcher.findReviewTrigger(els) ?: return false
        if (now - lastReviewAt < 2500) return true
        lastReviewAt = now
        if (cfg.observeOnly) { report("观察", "会点底部「${b.text.trim()}」叫出卡片"); return true }
        while (clicks.isNotEmpty() && now - clicks.first() > 60_000) clicks.removeFirst()
        if (clicks.size >= cfg.maxPerMinute) {
            pausedUntil = now + 5 * 60_000
            report("熔断", "1 分钟内点击 ${clicks.size} 次，暂停 5 分钟"); return true
        }
        clicks.addLast(now)
        val ok = click(root, b)
        report(if (ok) "展开" else "失败", "点底部「${b.text.trim()}」叫出卡片")
        return true
    }

    private val softDone = LinkedHashMap<String, Long>()
    private val softTries = HashMap<String, Int>()
    private fun softSeen(sig: String, now: Long): Boolean {
        softDone.entries.removeAll { now - it.value > 30 * 60_000L }
        return softDone.containsKey(sig)
    }

    /** 软授权：AI 在聊天里按固定模板请求批准 → 点「批准，继续」或（可选）直接发这句 */
    private fun softApprove(root: View, els: List<Element>, cfg: XCfg, now: Long) {
        if (!cfg.softApprove) return
        when (val d = Matcher.findSoft(els, cfg)) {
            Matcher.SoftDecision.None -> {}
            is Matcher.SoftDecision.Skip -> {
                if (softSeen(d.soft.sig, now)) return
                softDone[d.soft.sig] = now
                report("跳过", "${d.reason}: ${d.soft.cardText.take(80)}")
            }
            is Matcher.SoftDecision.Act -> {
                val s = d.soft
                if (softSeen(s.sig, now)) {
                    val t = softDone[s.sig] ?: 0L; val n = softTries[s.sig] ?: 1
                    if (!(s.button != null && s.isLast && n < 3 && now - t > 8000)) return
                    softTries[s.sig] = n + 1
                    report("软授权", "按钮还在，重试第 ${n + 1} 次")
                } else softTries[s.sig] = 1
                val btn = s.button
                if (btn == null && !(cfg.softType && s.isLast)) return
                softDone[s.sig] = now
                val what = s.cardText.lineSequence().firstOrNull { it.contains("动作") }?.take(60) ?: s.cardText.take(60)
                if (cfg.observeOnly) { report("观察", (if (btn != null) "会点「批准，继续」: " else "会发送「批准，继续」: ") + what); return }
                while (clicks.isNotEmpty() && now - clicks.first() > 60_000) clicks.removeFirst()
                if (clicks.size >= cfg.maxPerMinute) { pausedUntil = now + 5 * 60_000; report("熔断", "1 分钟内点击 ${clicks.size} 次，暂停 5 分钟"); return }
                clicks.addLast(now)
                if (btn != null) {
                    val ok = click(root, btn)
                    report(if (ok) "批准·软授权" else "失败", "点「批准，继续」: $what")
                } else {
                    val edit = findEdit(root)
                    if (edit == null) { report("失败", "软授权：没找到输入框"); return }
                    edit.requestFocus(); edit.setText(Matcher.SOFT_REPLY); edit.setSelection(edit.text.length)
                    main.postDelayed({
                        val e2 = ArrayList<Element>(); collect(root, e2)
                        val send = Matcher.findSend(e2)
                        val ok = send != null && click(root, send)
                        report(if (ok) "批准·软授权" else "失败", (if (ok) "已发送「批准，继续」: " else "软授权：没找到发送按钮: ") + what)
                    }, 500)
                }
            }
        }
    }

    private fun findEdit(v: View): android.widget.EditText? {
        if (v is android.widget.EditText && v.isShown) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) findEdit(v.getChildAt(i))?.let { return it }
        return null
    }

    // ---------- 收集屏幕上的文字 ----------

    private fun collect(v: View, out: MutableList<Element>) {
        if (v.visibility != View.VISIBLE) return
        val provider = try { v.accessibilityNodeProvider } catch (_: Throwable) { null }
        if (provider != null) {
            collectVirtual(v, provider, AccessibilityNodeProvider.HOST_VIEW_ID, out, 0)
        }
        val r = screenRect(v)
        if (r.width() > 0 && r.height() > 0) {
            if (v is TextView) v.text?.toString()?.takeIf { it.isNotBlank() }?.let { out += Element(it, r, Hit(v, null, null)) }
            v.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { out += Element(it, r, Hit(v, null, null)) }
            litho(v)?.forEach { out += Element(it, r, Hit(v, null, null)) }
        }
        if (v is ViewGroup) for (i in 0 until v.childCount) collect(v.getChildAt(i), out)
    }

    private fun collectVirtual(host: View, p: AccessibilityNodeProvider, id: Int, out: MutableList<Element>, depth: Int) {
        if (depth > 40) return
        val n = try { p.createAccessibilityNodeInfo(id) } catch (_: Throwable) { null } ?: return
        try {
            if (!n.isVisibleToUser && id != AccessibilityNodeProvider.HOST_VIEW_ID) return
            val r = Rect(); n.getBoundsInScreen(r)
            val t = (n.text ?: n.contentDescription)?.toString()
            if (id != AccessibilityNodeProvider.HOST_VIEW_ID && !t.isNullOrBlank() && r.width() > 0) out += Element(t, r, Hit(host, id, p))
            for (i in 0 until n.childCount) {
                val cid = try { XposedHelpers.callMethod(n, "getChildId", i) as Long } catch (_: Throwable) { return }
                val vid = (cid shr 32).toInt()
                if (vid != id) collectVirtual(host, p, vid, out, depth + 1)
            }
        } finally { @Suppress("DEPRECATION") try { n.recycle() } catch (_: Throwable) {} }
    }

    /** Meta 的 Litho：文字画在 ComponentHost 上，不是 TextView */
    private fun litho(v: View): List<String>? {
        if (!v.javaClass.name.contains("ComponentHost") && !v.javaClass.name.contains("litho", true)) return null
        return try {
            val tc = XposedHelpers.callMethod(v, "getTextContent") ?: return null
            @Suppress("UNCHECKED_CAST")
            (XposedHelpers.callMethod(tc, "getTextItems") as? List<CharSequence>)?.map { it.toString() }?.filter { it.isNotBlank() }
        } catch (_: Throwable) { null }
    }

    private fun screenRect(v: View): Rect {
        val loc = IntArray(2); v.getLocationOnScreen(loc)
        return Rect(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height)
    }

    // ---------- 点击 ----------

    private fun click(root: View, e: Element): Boolean {
        val hit = e.ref as? Hit ?: return tap(root, e.bounds)
        if (hit.virtualId != null && hit.provider != null) {
            val ok = try { hit.provider.performAction(hit.virtualId, AccessibilityNodeInfo.ACTION_CLICK, Bundle()) } catch (_: Throwable) { false }
            return ok || tap(root, e.bounds)
        }
        var v: View? = hit.view
        while (v != null && !v.isClickable) v = v.parent as? View
        if (v != null && v.isEnabled && v.performClick()) return true
        return tap(root, e.bounds)
    }

    /** 兜底：往窗口根视图注入一次按下/抬起，坐标是按钮中心 */
    private fun tap(root: View, screen: Rect): Boolean {
        val loc = IntArray(2); root.getLocationOnScreen(loc)
        val x = screen.exactCenterX() - loc[0]; val y = screen.exactCenterY() - loc[1]
        val t = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, x, y, 0)
        return try { root.dispatchTouchEvent(down); root.dispatchTouchEvent(up); true }
        catch (_: Throwable) { false } finally { down.recycle(); up.recycle() }
    }

    // ---------- 回传日志到模块 App ----------

    private fun heartbeat(now: Long) {
        if (now - lastHeartbeat > 5 * 60_000) { lastHeartbeat = now; report("hello", "") }
    }

    fun report(kind: String, msg: String) {
        if (kind != "hello") XposedBridge.log("[MuseAuto] [$kind] $msg")
        val c = ctx ?: return
        try {
            c.sendBroadcast(Intent(LogReceiver.ACTION).setPackage(XposedEntry.MODULE_PKG)
                .putExtra("k", kind).putExtra("m", msg))
        } catch (_: Throwable) {}
    }
}
