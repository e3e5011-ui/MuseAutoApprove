package com.jinping.museauto

import android.app.KeyguardManager
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.util.Locale

/**
 * 后台批准：Muse 不在前台时，界面不绘制，无障碍/模块都看不到卡片。
 * 这里改从 Muse 的通知入手：
 *  1) 通知自带「允许/批准」按钮 → 直接触发，Muse 留在后台；
 *  2) 没有按钮但像审批通知 → 亮屏、拉起 Muse 让前台逻辑批完，再切回原来的应用。
 * 所有 Muse 通知的标题/正文/按钮名都会写进日志，方便看它到底发了什么。
 */
class NotifService : NotificationListenerService() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private val seen = LinkedHashMap<String, Long>()
    private var busyUntil = 0L

    override fun onListenerConnected() {
        prefs = Prefs(this)
        prefs.log("服务", "通知监听已连接")
        // 无障碍若被系统关了，用 WRITE_SECURE_SETTINGS 自己打开
        Thread { try { if (AutoApproveService.instance == null && prefs.autoElevate) Elevator.elevateAll(this) } catch (_: Throwable) {} }.start()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || !::prefs.isInitialized) return
        if (sbn.packageName !in prefs.targets()) return
        val n = sbn.notification ?: return
        val ex = n.extras
        val title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = listOfNotNull(
            ex.getCharSequence(Notification.EXTRA_BIG_TEXT), ex.getCharSequence(Notification.EXTRA_TEXT)
        ).firstOrNull()?.toString().orEmpty()
        val actions = n.actions?.toList().orEmpty()
        val names = actions.map { it.title?.toString().orEmpty() }

        val now = System.currentTimeMillis()
        val key = sbn.key + "|" + title + "|" + text
        seen.entries.removeAll { now - it.value > 10 * 60_000L }
        if (seen.containsKey(key)) return
        seen[key] = now
        if (prefs.notifLog) prefs.log("通知", "$title｜${text.take(80)}｜按钮:${names.joinToString("/").ifEmpty { "无" }}")

        if (!prefs.enabled || !prefs.bgApprove) return
        if (now < prefs.pausedUntil) return
        val all = (title + "\n" + text).lowercase(Locale.ROOT)
        prefs.blocked().firstOrNull { it.isNotBlank() && all.contains(it.lowercase(Locale.ROOT)) }?.let {
            prefs.log("跳过", "通知命中关键词「$it」: ${title.take(40)}"); return
        }

        // 1) 通知上的按钮
        val act = pickAction(names)?.let { actions[it] }
        if (act?.actionIntent != null) {
            if (prefs.observeOnly) { prefs.log("观察", "会点通知按钮「${act.title}」"); return }
            try {
                act.actionIntent.send()
                prefs.clickCount = prefs.clickCount + 1
                prefs.log("批准·通知", "「${act.title}」${title.take(40)}")
            } catch (e: PendingIntent.CanceledException) { prefs.log("失败", "通知按钮已失效") }
            return
        }

        // 2) 拉到前台批完再切回
        if (!prefs.bgBringFront || !looksLikeApproval(all)) return
        if (com.jinping.museauto.vd.VdClient.alive(this)) return // Muse 已在虚拟屏上常驻
        val ci = n.contentIntent ?: return
        if (now < busyUntil) return
        if (prefs.observeOnly) { prefs.log("观察", "会拉起 Muse 处理: ${title.take(40)}"); return }
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (km.isKeyguardSecure && km.isKeyguardLocked) {
            val vs = com.jinping.museauto.vd.VdClient.status(this)
            if (com.jinping.museauto.vd.VdClient.alive(this) && vs != null && vs.where == vs.displayId) return // Muse 在虚拟屏，模块直接处理
            prefs.log("跳过", "锁屏有密码，没法后台拉起: ${title.take(40)}"); return
        }
        busyUntil = now + 20_000
        val prev = AutoApproveService.lastForeground
        wake()
        val before = prefs.clickCount
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                val o = android.app.ActivityOptions.makeBasic()
                    .setPendingIntentBackgroundActivityStartMode(android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                ci.send(this, 0, null, null, null, null, o.toBundle())
            } else ci.send()
        } catch (_: Exception) { prefs.log("失败", "拉起 Muse 失败"); busyUntil = 0; return }
        prefs.log("拉起", "Muse 前台处理: ${title.take(40)}（之后切回 ${prev ?: "桌面"}）")
        waitAndReturn(before, prev, 0)
    }

    private fun waitAndReturn(before: Int, prev: String?, tick: Int) {
        main.postDelayed({
            val done = prefs.clickCount > before
            if (!done && tick < 15) { waitAndReturn(before, prev, tick + 1); return@postDelayed }
            main.postDelayed({
                AutoApproveService.goBack(this, prev)
                prefs.log(if (done) "切回" else "超时", if (done) "已批准，切回 ${prev ?: "桌面"}" else "15 秒没批到，切回 ${prev ?: "桌面"}")
                busyUntil = 0
            }, if (done) 1500 else 0)
        }, 1000)
    }

    private fun pickAction(names: List<String>): Int? {
        val norm = names.map { it.trim().lowercase(Locale.ROOT) }
        val prefer = if (prefs.preferAlways) listOf("总是允许此站点", "总是允许", "始终允许", "always allow") else emptyList()
        val ok = prefer + listOf("允许", "允许一次", "批准", "批准，继续", "批准,继续", "同意", "allow", "approve", "allow once")
        for (w in ok) norm.indexOfFirst { it == w }.takeIf { it >= 0 }?.let { return it }
        return null
    }

    private fun looksLikeApproval(s: String): Boolean =
        listOf("批准", "审核", "允许", "授权", "确认", "权限", "需要你", "approv", "permission", "review", "allow", "回复词")
            .any { s.contains(it) } || prefs.bgAnyNotif

    @Suppress("DEPRECATION")
    private fun wake() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isInteractive || !prefs.bgWake) return
        pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "museauto:wake")
            .acquire(20_000)
    }
}
