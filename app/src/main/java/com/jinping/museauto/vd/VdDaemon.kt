package com.jinping.museauto.vd

import android.app.ActivityManager
import android.content.Context
import android.content.ContextWrapper
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import java.io.File

/**
 * 独立守护进程（root 下 uid 1000 / Shizuku 或 adb 下 uid 2000），不依赖 App 存活：
 *  - 建一块常驻、看不见的全屏虚拟屏
 *  - 你离开 Muse 约 3 秒（或熄屏）就把它的任务挪到虚拟屏；收到 pull 命令挪回主屏
 *  - 看门狗：无障碍服务、通知使用权被系统关掉就自动打开
 * 与 App 的通信走 Settings.Global：
 *   museauto_vd_cfg  App→守护  "enabled,autoReturn,pkg,watch"
 *   museauto_vd_cmd  App→守护  "seq:cmd"（pull / push / quit）
 *   museauto_vd_st   守护→App  "ver|pid|displayId|where|ts"
 * 状态变化时也广播给 App 的 LogReceiver。
 */
object VdDaemon {
    const val K_CFG = "museauto_vd_cfg"
    const val K_CMD = "museauto_vd_cmd"
    const val K_ST = "museauto_vd_st"
    private const val APP = "com.jinping.museauto"
    private const val A11Y = "com.jinping.museauto/com.jinping.museauto.AutoApproveService"
    private const val LISTENER = "com.jinping.museauto/com.jinping.museauto.NotifService"

    private var vd: VirtualDisplay? = null
    private lateinit var ctx: Context
    private var vdId = -1
    private var vdFlags = 0
    private var ownGroup = false
    private var cpuLock: android.os.PowerManager.WakeLock? = null
    private var vdLock: android.os.PowerManager.WakeLock? = null

    /** 熄屏保持：CPU 不睡（守护进程不冻住）；虚拟屏所在电源组保持亮（Muse 不被暂停）。只在独立电源组时点亮，避免误点亮主屏 */
    private fun keepAwake(on: Boolean) {
        val pm = ctx.getSystemService(PowerManager::class.java)
        if (on) {
            if (cpuLock == null) cpuLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "museauto:cpu").apply { setReferenceCounted(false); acquire() }
            if (vdLock == null && ownGroup && android.os.Build.VERSION.SDK_INT >= 33) {
                try {
                    @Suppress("DEPRECATION")
                    val lvl = PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP
                    val m = PowerManager::class.java.getMethod("newWakeLock", Int::class.javaPrimitiveType, String::class.java, Int::class.javaPrimitiveType)
                    vdLock = (m.invoke(pm, lvl, "museauto:vd", vdId) as PowerManager.WakeLock).apply { setReferenceCounted(false); acquire() }
                    log("熄屏保持：虚拟屏电源组已锁亮")
                } catch (e: Throwable) { log("熄屏保持：虚拟屏锁亮失败 ${e.javaClass.simpleName}: ${e.message}") }
            }
        } else {
            try { cpuLock?.release() } catch (_: Throwable) {}; cpuLock = null
            try { vdLock?.release() } catch (_: Throwable) {}; vdLock = null
        }
    }
    private var ver = "0"
    private var lastCmdSeq = ""
    private var offMainSince = 0L
    private var lastMoveAt = 0L
    private var pulledAt = 0L
    private var lastSt = ""
    private var lastStAt = 0L
    private var lastWatch = 0L

    private var lock: android.net.LocalServerSocket? = null
    private fun takeLock(): Boolean = try { lock = android.net.LocalServerSocket("museauto_vd_lock"); true } catch (_: Throwable) { false }

    private fun killOthers() {
        val me = Process.myPid()
        File("/proc").listFiles()?.forEach { d ->
            val pid = d.name.toIntOrNull() ?: return@forEach
            if (pid == me) return@forEach
            val cl = try { File(d, "cmdline").readText() } catch (_: Throwable) { "" }
            if (cl.startsWith("museauto_vd") || cl.contains("com.jinping.museauto.vd.VdDaemon")) sh("kill -9 $pid")
        }
    }

    private val moves = kotlin.collections.ArrayDeque<Long>()
    private var thrashUntil = 0L

    @JvmStatic
    fun main(args: Array<String>) {
        var w = args.getOrNull(0)?.toIntOrNull() ?: 0
        var h = args.getOrNull(1)?.toIntOrNull() ?: 0
        var dpi = args.getOrNull(2)?.toIntOrNull() ?: 0
        ver = args.getOrNull(3) ?: "0"
        try {
            // 严格单实例：抽象 socket 当锁。已有同版本在跑就退出；旧版本则杀掉接管
            if (!takeLock()) {
                val runningVer = sh("settings get global $K_ST").trim().split("|").getOrNull(0)
                if (runningVer == ver) { println("已有同版本守护进程，退出"); System.exit(0); return }
                killOthers(); Thread.sleep(1000)
                if (!takeLock()) { println("拿不到锁，退出"); System.exit(0); return }
            }
            // 拿到锁后，清掉所有别的守护进程（含旧版本没有锁的）
            killOthers()

            @Suppress("DEPRECATION") Looper.prepareMainLooper()
            val at = Class.forName("android.app.ActivityThread")
            val thread = at.getMethod("systemMain").invoke(null)
            val sys = at.getMethod("getSystemContext").invoke(thread) as Context
            val uid = Process.myUid()
            val pkg = if (uid == 2000) "com.android.shell" else "android"
            ctx = object : ContextWrapper(sys) {
                override fun getPackageName() = pkg
                override fun getOpPackageName() = pkg
            }
            if (w <= 0 || h <= 0 || dpi <= 0) {
                // 跟手机屏同尺寸同密度：挪屏时不触发界面重建，点击不会落空
                val m = android.util.DisplayMetrics()
                @Suppress("DEPRECATION")
                ctx.getSystemService(DisplayManager::class.java).getDisplay(0).getRealMetrics(m)
                w = minOf(m.widthPixels, m.heightPixels); h = maxOf(m.widthPixels, m.heightPixels); dpi = m.densityDpi
            }
            val ht = HandlerThread("vd-img").apply { start() }
            val ir = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
            ir.setOnImageAvailableListener({ r -> try { r.acquireLatestImage()?.close() } catch (_: Throwable) {} }, Handler(ht.looper))

            val dm = ctx.getSystemService(DisplayManager::class.java)
            val base = 1 or 8 or (1 shl 6)
            // 11=OWN_DISPLAY_GROUP（自己的电源组，不跟主屏一起熄）12=ALWAYS_UNLOCKED（锁屏不盖它）10=TRUSTED 14=OWN_FOCUS
            val G = 1 shl 11; val U = 1 shl 12; val T = 1 shl 10; val F = 1 shl 14
            val tries = listOf(base or T or G or U or F, base or T or G or U, base or T or U or F, base or T or F, base or T, base)
            var lastErr: Throwable? = null
            for (f in tries) {
                try { vd = dm.createVirtualDisplay("MuseAutoVD", w, h, dpi, ir.surface, f); vdFlags = f; break } catch (e: Throwable) { lastErr = e }
            }
            val d = vd ?: run { log("ERR 建虚拟屏失败(uid=$uid): ${lastErr?.message}"); System.exit(2); return }
            vdId = d.display.displayId
            try {
                val b = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "window")
                val wm = Class.forName("android.view.IWindowManager\$Stub").getMethod("asInterface", android.os.IBinder::class.java).invoke(null, b)!!
                wm.javaClass.getMethod("setWindowingMode", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(wm, vdId, 1)
            } catch (_: Throwable) {}
            lastCmdSeq = sh("settings get global $K_CMD").trim().substringBefore(":")
            ownGroup = vdFlags and G != 0
            log("虚拟屏 #$vdId 已建立（守护进程 uid=$uid，独立电源组:${if (ownGroup) "是" else "否"}，锁屏不遮挡:${if (vdFlags and U != 0) "是" else "否"}）")
            if (!ownGroup) log("这台系统不支持独立电源组：主屏熄灭时虚拟屏也会睡，熄屏批准走不通")

            Thread { loop() }.start()
            Looper.loop()
        } catch (e: Throwable) {
            log("ERR ${e.javaClass.simpleName}: ${e.message}")
            System.exit(1)
        }
    }

    private fun loop() {
        var tick = 0
        while (true) {
            try {
                val cfg = sh("settings get global $K_CFG").trim().split(",")
                val enabled = cfg.getOrNull(0) == "1"
                val autoReturn = cfg.getOrNull(1) != "0"
                val pkg = cfg.getOrNull(2)?.takeIf { it.isNotBlank() && it != "null" } ?: "com.facebook.aura"
                val watch = cfg.getOrNull(3) != "0"
                keepAwake(cfg.getOrNull(4) != "0")
                if (!enabled) quit("总开关已关")

                val cmd = sh("settings get global $K_CMD").trim()
                val seq = cmd.substringBefore(":")
                if (cmd.contains(":") && seq != lastCmdSeq) {
                    lastCmdSeq = seq
                    when (cmd.substringAfter(":")) {
                        "pull" -> toMain(pkg)
                        "push" -> toVd(pkg)
                        "quit" -> quit("收到退出命令")
                    }
                }

                if (tick % 2 == 0) autoReturn(pkg, autoReturn)
                val now = System.currentTimeMillis()
                if (watch && now - lastWatch > 5000) { lastWatch = now; watchdog() }
                status(pkg)
            } catch (e: Throwable) { log("ERR loop: ${e.message}") }
            tick++
            Thread.sleep(1000)
        }
    }

    private fun quit(why: String) {
        keepAwake(false)
        try { vd?.release() } catch (_: Throwable) {}
        sh("settings put global $K_ST '$ver|0|-1|-1|${System.currentTimeMillis()}'")
        log("虚拟屏已关闭（$why）")
        broadcast("vdst", "$ver|0|-1|-1|${System.currentTimeMillis()}")
        System.exit(0)
    }

    // ---------------- 任务挪动 ----------------

    private data class T(val id: Int, val display: Int, val visible: Boolean)

    @Suppress("DEPRECATION")
    private fun allTasks(): List<Pair<String?, T>> {
        val am = ctx.getSystemService(ActivityManager::class.java)
        return am.getRunningTasks(100).map { t ->
            val disp = try { t.javaClass.getField("displayId").getInt(t) } catch (_: Throwable) { 0 }
            val vis = try { t.javaClass.getField("isVisible").getBoolean(t) } catch (_: Throwable) { true }
            (t.baseActivity?.packageName ?: t.topActivity?.packageName) to T(t.taskId, disp, vis)
        }
    }

    private fun tasks(pkg: String) = allTasks().filter { it.first == pkg }.map { it.second }

    private fun autoReturn(pkg: String, enabled: Boolean) {
        val now = System.currentTimeMillis()
        if (!enabled || now - pulledAt < 6000 || now < thrashUntil) return
        val all = allTasks()
        val mine = all.filter { it.first == pkg }.map { it.second }
        if (mine.isEmpty() || mine.all { it.display == vdId }) { offMainSince = 0; return }
        val interactive = try { ctx.getSystemService(PowerManager::class.java).isInteractive } catch (_: Throwable) { true }
        val mainTop = all.firstOrNull { it.second.display == 0 }
        val inUse = interactive && mainTop?.first == pkg && mainTop.second.visible
        if (inUse) { offMainSince = 0; return }
        if (offMainSince == 0L) { offMainSince = now; return }
        if (now - offMainSince < 3000 || now - lastMoveAt < 8000) return
        lastMoveAt = now; offMainSince = 0
        while (moves.isNotEmpty() && now - moves.first() > 60_000) moves.removeFirst()
        if (moves.size >= 6) { thrashUntil = now + 5 * 60_000; moves.clear(); log("1 分钟挪了 6 次，防抢屏熔断：5 分钟内不自动放回"); return }
        moves.addLast(now)
        toVd(pkg)
    }

    private fun move(taskId: Int, display: Int): Boolean {
        try {
            val svc = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)!!
            val m = svc.javaClass.methods.firstOrNull { it.name == "moveRootTaskToDisplay" || it.name == "moveStackToDisplay" }
            if (m != null) { m.invoke(svc, taskId, display); return true }
        } catch (_: Throwable) {}
        val r = sh("am display move-stack $taskId $display")
        return !(r.contains("Error", true) || r.contains("Exception"))
    }

    private fun fullscreen(taskId: Int) {
        try {
            val svc = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)!!
            val m = svc.javaClass.methods.firstOrNull { it.name == "setTaskWindowingMode" && it.parameterTypes.size == 3 }
            if (m != null) { m.invoke(svc, taskId, 1, true); return }
            val org = svc.javaClass.getMethod("getWindowOrganizerController").invoke(svc)!!
            @Suppress("DEPRECATION")
            val t = ctx.getSystemService(ActivityManager::class.java).getRunningTasks(100).firstOrNull { it.taskId == taskId } ?: return
            val token = t.javaClass.getField("token").get(t)
            val wct = Class.forName("android.window.WindowContainerTransaction").getConstructor().newInstance()
            wct.javaClass.methods.first { it.name == "setWindowingMode" }.invoke(wct, token, 1)
            wct.javaClass.methods.firstOrNull { it.name == "setBounds" }?.invoke(wct, token, null)
            org.javaClass.methods.first { it.name == "applyTransaction" && it.parameterTypes.size == 1 }.invoke(org, wct)
        } catch (_: Throwable) {}
    }

    private fun comp(pkg: String) = sh("cmd package resolve-activity --brief -c android.intent.category.LAUNCHER $pkg")
        .lines().map { it.trim() }.lastOrNull { it.contains("/") }

    private fun toVd(pkg: String) {
        val ts = tasks(pkg)
        if (ts.isEmpty()) {
            comp(pkg)?.let { sh("am start --display $vdId --windowingMode 1 -f 0x10200000 --ez museauto true -n $it") }
            log("Muse 新开到虚拟屏"); return
        }
        var n = 0
        for (t in ts) if (t.display != vdId && move(t.id, vdId)) { fullscreen(t.id); n++ }
        if (n > 0) log("Muse 放回虚拟屏")
    }

    private fun toMain(pkg: String) {
        pulledAt = System.currentTimeMillis(); offMainSince = 0
        val t = tasks(pkg).firstOrNull()
        if (t != null && t.display != 0) move(t.id, 0)
        if (t != null) fullscreen(t.id)
        comp(pkg)?.let { sh("am start --display 0 --windowingMode 1 -f 0x10200000 --ez museauto true -n $it") }
        if (t != null) fullscreen(t.id)
        log("Muse 拉回手机屏")
    }

    // ---------------- 看门狗 ----------------

    private fun watchdog() {
        val list = sh("settings get secure enabled_accessibility_services").trim().let { if (it == "null") "" else it }
        if (list.split(":").none { it.equals(A11Y, true) }) {
            val next = if (list.isBlank()) A11Y else "$list:$A11Y"
            sh("settings put secure enabled_accessibility_services '$next'")
            sh("settings put secure accessibility_enabled 1")
            log("无障碍被关，已自动重新打开")
        }
        val nl = sh("settings get secure enabled_notification_listeners")
        if (!nl.contains(LISTENER)) sh("cmd notification allow_listener $LISTENER")
    }

    // ---------------- 状态与日志 ----------------

    private fun status(pkg: String) {
        val where = tasks(pkg).firstOrNull()?.display ?: -1
        val core = "$ver|${Process.myPid()}|$vdId|$where"
        val now = System.currentTimeMillis()
        if (core != lastSt || now - lastStAt > 5000) {
            val changed = core != lastSt
            lastSt = core; lastStAt = now
            sh("settings put global $K_ST '$core|$now'")
            if (changed) broadcast("vdst", "$core|$now")
        }
    }

    private fun log(m: String) { println(m); broadcast("虚拟屏", m) }

    private fun broadcast(k: String, m: String) {
        val esc = m.replace("'", "")
        sh("am broadcast -n $APP/.xposed.LogReceiver -a com.jinping.museauto.XLOG --es k '$k' --es m '$esc' >/dev/null 2>&1")
    }

    private fun sh(cmd: String): String = try {
        val p = Runtime.getRuntime().exec(arrayOf("sh", "-c", cmd))
        val s = p.inputStream.bufferedReader().readText() + p.errorStream.bufferedReader().readText()
        p.waitFor(); s
    } catch (e: Throwable) { "ERR ${e.message}" }
}
