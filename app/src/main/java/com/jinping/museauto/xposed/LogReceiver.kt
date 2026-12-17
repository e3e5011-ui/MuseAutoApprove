package com.jinping.museauto.xposed

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.jinping.museauto.Prefs

/** 接收 Muse 进程里模块发回的日志与心跳。 */
class LogReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val p = Prefs(c)
        val k0 = i.getStringExtra("k")
        if (k0 != "vdst" && k0 != "虚拟屏" && k0 != "提权") p.xposedSeenAt = System.currentTimeMillis()
        val k = i.getStringExtra("k") ?: return
        val m = i.getStringExtra("m") ?: ""
        if (k == "vdst") { p.vdStatus = m; return }
        if (k == "pull") { p.log("虚拟屏", m); com.jinping.museauto.AutoApproveService.instance?.vdPullBack(); return }
        if (k == "hello") { if (m.isNotEmpty()) p.log("模块", m); return }
        if (k.startsWith("批准")) p.clickCount = p.clickCount + 1
        p.log(k, m)
    }
    companion object { const val ACTION = "com.jinping.museauto.XLOG" }
}
