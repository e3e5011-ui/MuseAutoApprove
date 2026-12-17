package com.jinping.museauto

import android.content.Context
import android.content.pm.PackageManager
import rikka.shizuku.Shizuku

/**
 * 自动提权：按 root → Shizuku → 已有 WRITE_SECURE_SETTINGS（adb 授过）顺序拿到一个能跑 shell 的通道，
 * 然后自动：授予本应用 WRITE_SECURE_SETTINGS、开无障碍、开通知使用权、加电池白名单。
 * 之后 App 自己就能用 WRITE_SECURE_SETTINGS 保活，不必每次手点。
 */
object Elevator {
    const val A11Y = "com.jinping.museauto/com.jinping.museauto.AutoApproveService"
    const val LISTENER = "com.jinping.museauto/com.jinping.museauto.NotifService"
    const val PKG = "com.jinping.museauto"

    enum class Channel { ROOT, SHIZUKU, SECURE_SETTINGS, NONE }

    fun available(ctx: Context): Channel = when {
        hasRoot() -> Channel.ROOT
        shizukuReady() -> Channel.SHIZUKU
        ctx.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED -> Channel.SECURE_SETTINGS
        else -> Channel.NONE
    }

    private fun hasRoot(): Boolean = try {
        val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "id"))
        p.waitFor(); p.exitValue() == 0 && p.inputStream.bufferedReader().readText().contains("uid=0")
    } catch (_: Throwable) { false }

    private fun shizukuReady(): Boolean = try {
        Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) { false }

    fun shizukuPresentButNoPerm(): Boolean = try {
        Shizuku.pingBinder() && Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED && !Shizuku.shouldShowRequestPermissionRationale()
    } catch (_: Throwable) { false }

    fun requestShizuku() { try { Shizuku.requestPermission(1001) } catch (_: Throwable) {} }

    /** 跑一条 shell，返回输出；失败返回 null */
    fun sh(cmd: String): String? {
        when (available0) {
            Channel.ROOT -> return runRoot(cmd)
            Channel.SHIZUKU -> return runShizuku(cmd)
            else -> return null
        }
    }
    private var available0 = Channel.NONE
    fun elevateChannel(c: Channel) { available0 = c }

    /** 直接跑一组参数（用于 su <uid> -c ...），不等输出 */
    fun raw(args: Array<String>): Boolean = try {
        val p = Runtime.getRuntime().exec(args)
        Thread { try { p.inputStream.readBytes(); p.errorStream.readBytes() } catch (_: Throwable) {} }.start()
        true
    } catch (_: Throwable) { false }

    private fun runRoot(cmd: String): String? = try {
        val p = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
        val s = p.inputStream.bufferedReader().readText() + p.errorStream.bufferedReader().readText()
        p.waitFor(); s
    } catch (e: Throwable) { "ERR ${e.message}" }

    private fun runShizuku(cmd: String): String? = try {
        val m = Shizuku::class.java.getDeclaredMethod("newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java)
        m.isAccessible = true
        val proc = m.invoke(null, arrayOf("sh", "-c", cmd), null, null) as Process
        val s = proc.inputStream.bufferedReader().readText() + proc.errorStream.bufferedReader().readText()
        proc.waitFor(); s
    } catch (e: Throwable) { "ERR ${e.cause?.message ?: e.message}" }

    /** 用 WRITE_SECURE_SETTINGS 直接写（无需 shell 通道），仅能改 secure/global 设置 */
    private fun putSecure(ctx: Context, key: String, value: String): Boolean = try {
        android.provider.Settings.Secure.putString(ctx.contentResolver, key, value)
    } catch (_: Throwable) { false }

    data class Report(val channel: Channel, val lines: List<String>, val ok: Boolean)

    fun elevateAll(ctx: Context): Report {
        val ch = available(ctx)
        available0 = ch
        if (ch == Channel.NONE) return Report(ch, listOf("没有可用的提权通道（root / Shizuku / adb 授权）"), false)
        val log = ArrayList<String>()

        // 1) 先把 WRITE_SECURE_SETTINGS 授给自己（root/shizuku 下），之后 App 自己能保活
        if (ch == Channel.ROOT || ch == Channel.SHIZUKU) {
            val r = sh("pm grant $PKG android.permission.WRITE_SECURE_SETTINGS")
            log += "授予 WRITE_SECURE_SETTINGS" + (if (r?.contains("Error", true) == true || r?.contains("Exception") == true) "：" + r.take(60) else " ✓")
        }

        val canSecure = ctx.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

        // 2) 无障碍
        log += enableList(ctx, ch, canSecure, "enabled_accessibility_services", A11Y)
        setOne(ctx, ch, canSecure, "accessibility_enabled", "1")
        log += "无障碍已开"

        // 3) 通知使用权
        if (ch == Channel.ROOT || ch == Channel.SHIZUKU) {
            sh("cmd notification allow_listener $LISTENER")
        }
        log += enableList(ctx, ch, canSecure, "enabled_notification_listeners", LISTENER)
        log += "通知使用权已开"

        // 4) 电池白名单（只有 shell 通道能做）
        if (ch == Channel.ROOT || ch == Channel.SHIZUKU) {
            sh("dumpsys deviceidle whitelist +$PKG")
            sh("cmd appops set $PKG RUN_IN_BACKGROUND allow")
            sh("cmd appops set $PKG RUN_ANY_IN_BACKGROUND allow")
            log += "已加电池白名单"
        }
        return Report(ch, log, true)
    }

    /** 把 value 合并进一个冒号分隔的列表型 secure 设置 */
    private fun enableList(ctx: Context, ch: Channel, canSecure: Boolean, key: String, value: String): String {
        val cur = android.provider.Settings.Secure.getString(ctx.contentResolver, key) ?: ""
        if (cur.split(":").any { it.equals(value, true) }) return "$key 已含本服务"
        val next = if (cur.isBlank()) value else "$cur:$value"
        setOne(ctx, ch, canSecure, key, next)
        return "$key 已写入"
    }

    private fun setOne(ctx: Context, ch: Channel, canSecure: Boolean, key: String, value: String) {
        if (canSecure && putSecure(ctx, key, value)) return
        sh("settings put secure $key '$value'")
    }
}
