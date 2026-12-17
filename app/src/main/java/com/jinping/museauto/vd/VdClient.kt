package com.jinping.museauto.vd

import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import com.jinping.museauto.BuildConfig
import com.jinping.museauto.Elevator
import com.jinping.museauto.Prefs

/** App 侧：拉起守护进程、发命令、读状态。App 死了守护进程照样跑。 */
object VdClient {
    data class St(val ver: String, val pid: Int, val displayId: Int, val where: Int, val ts: Long)

    fun status(ctx: Context): St? {
        val raw = try { Settings.Global.getString(ctx.contentResolver, VdDaemon.K_ST) } catch (_: Throwable) { null }
            ?: Prefs(ctx).vdStatus
        val p = raw?.split("|") ?: return null
        if (p.size < 5) return null
        return St(p[0], p[1].toIntOrNull() ?: 0, p[2].toIntOrNull() ?: -1, p[3].toIntOrNull() ?: -1, p[4].toLongOrNull() ?: 0)
    }

    fun alive(ctx: Context): Boolean {
        val s = status(ctx) ?: return false
        return s.pid > 0 && s.displayId >= 0 && System.currentTimeMillis() - s.ts < 40_000
    }

    fun displayId(ctx: Context): Int = if (alive(ctx)) status(ctx)!!.displayId else -1

    private fun canWrite(ctx: Context) =
        ctx.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    private fun put(ctx: Context, key: String, value: String) {
        if (canWrite(ctx)) { try { if (Settings.Global.putString(ctx.contentResolver, key, value)) return } catch (_: Throwable) {} }
        Elevator.available(ctx).let { Elevator.elevateChannel(it) }
        Elevator.sh("settings put global $key '$value'")
    }

    fun writeCfg(ctx: Context) {
        val p = Prefs(ctx)
        put(ctx, VdDaemon.K_CFG, "${if (p.vdEnabled) 1 else 0},${if (p.vdAutoReturn) 1 else 0},${p.targets().firstOrNull() ?: ""},1,${if (p.vdKeepAwake) 1 else 0}")
    }

    fun cmd(ctx: Context, c: String) = put(ctx, VdDaemon.K_CMD, "${System.currentTimeMillis()}:$c")

    fun daemonCmd(ctx: Context): String {
        val p = Prefs(ctx)
        return "CLASSPATH=${ctx.packageCodePath} nohup app_process /system/bin --nice-name=museauto_vd " +
            "com.jinping.museauto.vd.VdDaemon 0 0 0 ${BuildConfig.VERSION_CODE} >/dev/null 2>&1 &"
    }

    /** 给 adb 用户的一次性命令（pm path 现查，覆盖安装后路径会变） */
    fun adbCmd(ctx: Context): String {
        val p = Prefs(ctx)
        return "adb shell pm grant ${ctx.packageName} android.permission.WRITE_SECURE_SETTINGS\n" +
            "adb shell 'CLASSPATH=\$(pm path ${ctx.packageName} | cut -d: -f2) nohup app_process /system/bin --nice-name=museauto_vd " +
            "com.jinping.museauto.vd.VdDaemon 0 0 0 ${BuildConfig.VERSION_CODE} >/dev/null 2>&1 &'"
    }

    /** 守护进程不在（或版本旧）就拉起。返回说明文字。阻塞，放后台线程调用。 */
    @Synchronized
    fun ensure(ctx: Context): String {
        val prefs = Prefs(ctx)
        writeCfg(ctx)
        if (!prefs.vdEnabled) return "虚拟屏开关关着"
        val s = status(ctx)
        if (alive(ctx) && s?.ver == BuildConfig.VERSION_CODE.toString()) return "守护进程在跑 #${s.displayId}"
        // 防重复拉起：25 秒内只拉一次（守护进程自己也有单实例锁）
        val now = System.currentTimeMillis()
        if (now - prefs.vdSpawnAt < 25_000) return "刚拉起过，等它就绪"
        prefs.vdSpawnAt = now
        val ch = Elevator.available(ctx)
        Elevator.elevateChannel(ch)
        val cmd = daemonCmd(ctx)
        fun waitAlive(): Boolean { repeat(20) { if (alive(ctx) && status(ctx)?.ver == BuildConfig.VERSION_CODE.toString()) return true; Thread.sleep(500) }; return false }
        val r = when (ch) {
            Elevator.Channel.ROOT -> {
                // uid 1000 能力最全；10 秒内没起来才退回 root
                Elevator.raw(arrayOf("su", "1000", "-c", cmd))
                if (waitAlive()) "root(uid 1000)" else { Elevator.raw(arrayOf("su", "-c", cmd)); "root" }
            }
            Elevator.Channel.SHIZUKU -> { Elevator.sh(cmd); "Shizuku" }
            else -> return "没有 root/Shizuku，需要用 adb 启动守护进程（命令见设置页）"
        }
        prefs.log("虚拟屏", "已用 $r 启动守护进程")
        return "已用 $r 启动"
    }

    fun stop(ctx: Context) { writeCfg(ctx); cmd(ctx, "quit") }
}
