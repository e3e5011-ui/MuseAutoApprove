package com.jinping.museauto

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.util.ArrayDeque
import java.util.concurrent.Executors

class AutoApproveService : AccessibilityService() {

    private lateinit var prefs: Prefs
    private val main = Handler(Looper.getMainLooper())
    private val clicks = ArrayDeque<Long>()
    private var lastSignature = ""
    private var lastSignatureAt = 0L
    private var lastOcrAt = 0L
    private var ocrRunning = false
    private val scanPending = Runnable { scan("event") }
    private val recognizer by lazy { TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) }
    private val ocrExecutor = Executors.newSingleThreadExecutor()

    /** 周期巡检：后台标签、内容没触发事件时也能扫到 */
    private val heartbeat = object : Runnable {
        override fun run() {
            try { vdKeep() } catch (_: Exception) {}
            if (isTargetForeground()) scan("heartbeat")
            main.postDelayed(this, 2500)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        prefs = Prefs(this)
        createChannel()
        prefs.log("服务", "无障碍服务已连接")
        main.postDelayed(heartbeat, 2500)
        bg.execute {
            if (prefs.autoElevate) {
                val r = Elevator.elevateAll(this)
                if (r.channel != Elevator.Channel.NONE) prefs.log("提权", "${r.channel}: " + r.lines.joinToString("；"))
            }
        }
        if (prefs.vdEnabled) main.postDelayed({ vdStart() }, 2000)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!::prefs.isInitialized || event == null) return
        val pkg = event.packageName?.toString() ?: return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg !in prefs.targets()
            && pkg != packageName && pkg != "com.android.systemui" && !pkg.contains("inputmethod") && !pkg.contains("keyboard")) {
            lastForeground = pkg
        }
        if (pkg !in prefs.targets()) return
        // 防抖：界面连续变化时只扫一次
        main.removeCallbacks(scanPending)
        main.postDelayed(scanPending, 250)
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) instance = null
        main.removeCallbacksAndMessages(null)
        ocrExecutor.shutdownNow()
        super.onDestroy()
    }

    // ------------------------------------------------------------------

    /** 所有屏幕（含虚拟屏）上的窗口 */
    private fun allWindows(): List<AccessibilityWindowInfo> = try {
        if (Build.VERSION.SDK_INT >= 30) {
            val sa = windowsOnAllDisplays
            (0 until sa.size()).flatMap { sa.valueAt(it) }
        } else windows
    } catch (_: Exception) { emptyList() }

    private fun dispOf(w: AccessibilityWindowInfo) = if (Build.VERSION.SDK_INT >= 30) w.displayId else Display.DEFAULT_DISPLAY

    /** 目标窗口所在的屏，点击/截屏用 */
    @Volatile private var targetDisplay = Display.DEFAULT_DISPLAY

    private val bg = Executors.newSingleThreadExecutor()
    private var lastEnsure = 0L
    private var lastVdOn = false

    fun vdStart() { bg.execute { val r = com.jinping.museauto.vd.VdClient.ensure(this); main.post { vdNotif(com.jinping.museauto.vd.VdClient.alive(this)) }; android.util.Log.i("MuseAuto", r) } }
    fun vdStop() { bg.execute { com.jinping.museauto.vd.VdClient.stop(this) }; vdNotif(false) }
    fun vdPullBack() { bg.execute { com.jinping.museauto.vd.VdClient.cmd(this, "pull") } }
    fun vdPush() { bg.execute { com.jinping.museauto.vd.VdClient.cmd(this, "push") } }

    /** 守护进程自己管挪屏；这里只负责：它没在跑就拉起，状态通知同步 */
    private fun vdKeep() {
        val now = System.currentTimeMillis()
        val on = com.jinping.museauto.vd.VdClient.alive(this)
        targetDisplayHint = com.jinping.museauto.vd.VdClient.displayId(this)
        if (on != lastVdOn) { lastVdOn = on; vdNotif(on) }
        if (prefs.vdEnabled && !on && now - lastEnsure > 30_000) { lastEnsure = now; vdStart() }
    }
    @Volatile private var targetDisplayHint = -1

    private fun vdNotif(on: Boolean) {
        val nm = getSystemService(NotificationManager::class.java)
        if (!on) { nm.cancel(VD_NOTIF); return }
        if (Build.VERSION.SDK_INT >= 26)
            nm.createNotificationChannel(NotificationChannel(CH_VD, "虚拟屏状态", NotificationManager.IMPORTANCE_LOW))
        val pi = android.app.PendingIntent.getActivity(this, 1,
            android.content.Intent(this, PullBackActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CH_VD) else @Suppress("DEPRECATION") Notification.Builder(this)
        val n = b.setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Muse 在后台虚拟屏运行")
            .setContentText("点这里拉回手机屏")
            .setOngoing(true)
            .setContentIntent(pi)
            .addAction(Notification.Action.Builder(null, "拉回 Muse", pi).build())
            .build()
        try { nm.notify(VD_NOTIF, n) } catch (_: SecurityException) {}
    }

    private fun isTargetForeground(): Boolean {
        val targets = prefs.targets()
        val ws = allWindows()
        if (ws.isEmpty()) return inT(rootInActiveWindow?.packageName, targets)
        return ws.any { w -> w.type == AccessibilityWindowInfo.TYPE_APPLICATION && inT(w.root?.packageName, targets) }
    }

    private fun inT(p: CharSequence?, t: Set<String>) = p != null && p.toString() in t

    private fun targetRoots(): List<AccessibilityNodeInfo> {
        val targets = prefs.targets()
        val roots = mutableListOf<AccessibilityNodeInfo>()
        try {
            for (w in allWindows()) {
                val r = w.root ?: continue
                if (inT(r.packageName, targets)) { roots += r; targetDisplay = dispOf(w) }
            }
        } catch (_: Exception) {}
        if (roots.isEmpty()) rootInActiveWindow?.let { if (inT(it.packageName, targets)) roots += it }
        return roots
    }

    private fun scan(source: String) {
        if (!prefs.enabled) return
        if (prefs.xposedActive()) return // 模块版在跑，无障碍版让路
        val now = System.currentTimeMillis()
        if (now < prefs.pausedUntil) return

        val roots = targetRoots()
        if (roots.isEmpty()) return

        val elements = mutableListOf<Element>()
        for (r in roots) collect(r, elements, 0)

        val h = resources.displayMetrics.heightPixels
        when (val d = Matcher.decide(elements, prefs, h)) {
            is Decision.Click -> act(d, viaOcr = false)
            is Decision.Skip -> onSkip(d)
            Decision.None -> if (!openReview(elements) && !softApprove(roots, elements)) maybeOcr(elements.size, h)
        }
    }

    private val softDone = LinkedHashMap<String, Long>()
    private val softTries = HashMap<String, Int>()

    private fun softSeen(sig: String): Boolean {
        val now = System.currentTimeMillis()
        softDone.entries.removeAll { now - it.value > 30 * 60_000L }
        return softDone.containsKey(sig)
    }

    /** 软授权：聊天里按模板请求批准 */
    private fun softApprove(roots: List<AccessibilityNodeInfo>, elements: List<Element>): Boolean {
        if (!prefs.softApprove) return false
        when (val d = Matcher.findSoft(elements, prefs)) {
            Matcher.SoftDecision.None -> return false
            is Matcher.SoftDecision.Skip -> {
                if (softSeen(d.soft.sig)) return true
                softDone[d.soft.sig] = System.currentTimeMillis()
                prefs.log("跳过", "${d.reason}: ${d.soft.cardText.take(80)}")
                notify("Muse 有一条软授权需要你手动处理", d.soft.cardText.take(160))
                return true
            }
            is Matcher.SoftDecision.Act -> {
                val s = d.soft
                if (softSeen(s.sig)) {
                    // 点了 8 秒后按钮还在、且仍是最新一条：上次多半点空了，最多重试 3 次
                    val t = softDone[s.sig] ?: 0L; val n = softTries[s.sig] ?: 1
                    if (!(s.button != null && s.isLast && n < 3 && System.currentTimeMillis() - t > 8000)) return false
                    softTries[s.sig] = n + 1
                    prefs.log("软授权", "按钮还在，重试第 ${n + 1} 次")
                } else softTries[s.sig] = 1
                val btn = s.button
                if (btn == null && !(prefs.softTypeFallback && s.isLast)) return false
                softDone[s.sig] = System.currentTimeMillis()
                val what = s.cardText.lineSequence().firstOrNull { it.contains("动作") }?.take(60) ?: s.cardText.take(60)
                if (prefs.observeOnly) { prefs.log("观察", (if (btn != null) "会点「批准，继续」: " else "会发送「批准，继续」: ") + what); return true }
                if (!circuitOk()) return true
                if (btn != null) {
                    val ok = (btn.ref as? AccessibilityNodeInfo)?.let { clickNode(it) } == true || tap(btn.bounds)
                    prefs.log(if (ok) "软授权" else "失败", "点「批准，继续」: $what")
                    if (ok) prefs.clickCount = prefs.clickCount + 1
                } else {
                    val edit = roots.firstNotNullOfOrNull { findEditable(it, 0) }
                    if (edit == null) { prefs.log("失败", "软授权：没找到输入框"); return true }
                    val args = android.os.Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, Matcher.SOFT_REPLY) }
                    edit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                    main.postDelayed({
                        val els = mutableListOf<Element>(); for (r in targetRoots()) collect(r, els, 0)
                        val send = Matcher.findSend(els)
                        val ok = send != null && ((send.ref as? AccessibilityNodeInfo)?.let { clickNode(it) } == true || tap(send.bounds))
                        prefs.log(if (ok) "软授权" else "失败", (if (ok) "已发送「批准，继续」: " else "软授权：没找到发送按钮: ") + what)
                        if (ok) prefs.clickCount = prefs.clickCount + 1
                    }, 500)
                }
                return true
            }
        }
    }

    private fun findEditable(n: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        if (depth > 60) return null
        if (n.isEditable && n.isVisibleToUser) return n
        for (i in 0 until n.childCount) n.getChild(i)?.let { c -> findEditable(c, depth + 1)?.let { return it } }
        return null
    }

    private var lastReviewAt = 0L

    /** 底部只有「N项任务需要审核 · 审核」时，点「审核」把卡片叫出来 */
    private fun openReview(elements: List<Element>): Boolean {
        if (!prefs.autoOpenReview) return false
        val b = Matcher.findReviewTrigger(elements) ?: return false
        val now = SystemClock.elapsedRealtime()
        if (now - lastReviewAt < 2500) return true
        lastReviewAt = now
        if (prefs.observeOnly) { prefs.log("观察", "会点底部「${b.text.trim()}」叫出卡片"); return true }
        if (!circuitOk()) return true
        val ok = (b.ref as? AccessibilityNodeInfo)?.let { clickNode(it) } == true || tap(b.bounds)
        prefs.log(if (ok) "展开" else "失败", "点底部「${b.text.trim()}」叫出卡片")
        return true
    }

    private fun collect(n: AccessibilityNodeInfo, out: MutableList<Element>, depth: Int) {
        if (depth > 60) return
        val t = n.text?.toString()?.takeIf { it.isNotBlank() } ?: n.contentDescription?.toString()?.takeIf { it.isNotBlank() }
        if (t != null && n.isVisibleToUser) {
            val r = Rect(); n.getBoundsInScreen(r)
            if (!r.isEmpty) out += Element(t, r, n)
        }
        for (i in 0 until n.childCount) n.getChild(i)?.let { collect(it, out, depth + 1) }
    }

    private fun act(d: Decision.Click, viaOcr: Boolean) {
        val sig = d.label + "|" + d.cardText.hashCode()
        val now = SystemClock.elapsedRealtime()
        if (sig == lastSignature && now - lastSignatureAt < 3000) return
        lastSignature = sig; lastSignatureAt = now

        val where = d.domains.joinToString().ifEmpty { d.cardText.take(40) }
        if (prefs.observeOnly) {
            prefs.log("观察", "会点「${d.label}」: $where")
            return
        }
        if (!circuitOk()) return

        val ok = if (!viaOcr && d.target.ref is AccessibilityNodeInfo) clickNode(d.target.ref) || tap(d.target.bounds)
        else tap(d.target.bounds)
        if (ok) {
            prefs.clickCount = prefs.clickCount + 1
            prefs.log(if (viaOcr) "批准·OCR" else "批准", "「${d.label}」$where")
        } else {
            prefs.log("失败", "点击失败「${d.label}」$where")
        }
    }

    private fun onSkip(d: Decision.Skip) {
        val sig = "skip|" + d.cardText.hashCode()
        val now = SystemClock.elapsedRealtime()
        if (sig == lastSignature && now - lastSignatureAt < 60_000) return
        lastSignature = sig; lastSignatureAt = now
        prefs.log("跳过", "${d.reason}: ${d.cardText.take(80)}")
        notify("Muse 有一张卡片需要你手动处理", "${d.reason}\n${d.cardText.take(160)}")
    }

    private fun circuitOk(): Boolean {
        val now = System.currentTimeMillis()
        while (clicks.isNotEmpty() && now - clicks.first() > 60_000) clicks.removeFirst()
        if (clicks.size >= prefs.maxPerMinute) {
            prefs.pausedUntil = now + 5 * 60_000
            prefs.log("熔断", "1 分钟内点击 ${clicks.size} 次，暂停 5 分钟")
            notify("Muse 自动批准已熔断", "1 分钟内点击过多，已暂停 5 分钟。可在应用里手动恢复。")
            clicks.clear()
            return false
        }
        clicks.addLast(now)
        return true
    }

    private fun clickNode(node: AccessibilityNodeInfo): Boolean {
        var n: AccessibilityNodeInfo? = node
        var depth = 0
        while (n != null && depth < 6) {
            if (n.isClickable && n.isEnabled) return n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            n = n.parent; depth++
        }
        return false
    }

    private fun tap(r: Rect): Boolean {
        val p = Path().apply { moveTo(r.exactCenterX(), r.exactCenterY()) }
        val b = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, 60))
        if (Build.VERSION.SDK_INT >= 30) b.setDisplayId(targetDisplay)
        val g = b.build()
        return dispatchGesture(g, null, null)
    }

    // ------------------------- OCR 兜底 -------------------------------

    /** 节点树里几乎没文字（WebView/自绘）时，截屏 + 中文 OCR */
    private fun maybeOcr(nodeCount: Int, screenH: Int) {
        if (!prefs.ocrFallback || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (nodeCount > 25) return // 节点树有内容但没卡片，说明确实没卡片
        val now = SystemClock.elapsedRealtime()
        if (ocrRunning || now - lastOcrAt < 3000) return
        lastOcrAt = now; ocrRunning = true
        takeScreenshot(targetDisplay, ocrExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                val hw = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                val bmp = hw?.copy(Bitmap.Config.ARGB_8888, false)
                result.hardwareBuffer.close()
                if (bmp == null) { ocrRunning = false; return }
                recognizer.process(InputImage.fromBitmap(bmp, 0))
                    .addOnSuccessListener { text ->
                        val els = mutableListOf<Element>()
                        for (b in text.textBlocks) for (l in b.lines) l.boundingBox?.let { els += Element(l.text, it) }
                        main.post {
                            when (val d = Matcher.decide(els, prefs, screenH)) {
                                is Decision.Click -> act(d, viaOcr = true)
                                is Decision.Skip -> onSkip(d)
                                Decision.None -> {}
                            }
                        }
                    }
                    .addOnCompleteListener { bmp.recycle(); ocrRunning = false }
            }
            override fun onFailure(errorCode: Int) { ocrRunning = false }
        })
    }

    // ------------------------- 通知 -------------------------------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CH, "需要手动处理", NotificationManager.IMPORTANCE_HIGH))
        }
    }

    private fun notify(title: String, body: String) {
        val nm = getSystemService(NotificationManager::class.java)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CH) else @Suppress("DEPRECATION") Notification.Builder(this)
        val n = b.setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(title)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setContentText(body)
            .setAutoCancel(true)
            .build()
        try { nm.notify((System.currentTimeMillis() % 100000).toInt(), n) } catch (_: SecurityException) {}
    }

    companion object {
        private const val CH = "museauto_alerts"
        private const val CH_VD = "museauto_vd"
        private const val VD_NOTIF = 4242
        @Volatile var instance: AutoApproveService? = null
        @Volatile var lastForeground: String? = null

        /** 批完后切回之前的应用；没有记录或是桌面就回桌面 */
        fun goBack(c: android.content.Context, prev: String?) {
            val launch = prev?.let { c.packageManager.getLaunchIntentForPackage(it) }
            val home = android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_HOME)
            val isLauncher = prev != null && c.packageManager.resolveActivity(home, 0)?.activityInfo?.packageName == prev
            if (launch != null && !isLauncher) {
                try { c.startActivity(launch.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)); return } catch (_: Exception) {}
            }
            instance?.performGlobalAction(GLOBAL_ACTION_HOME)
                ?: c.startActivity(home.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}
