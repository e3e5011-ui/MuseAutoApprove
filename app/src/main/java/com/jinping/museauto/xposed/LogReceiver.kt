package com.jinping.museauto.xposed

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.jinping.museauto.Prefs

/** 接收 Muse 进程里模块发回的日志与心跳。 */
class LogReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val p = Prefs(c)
        p.xposedSeenAt = System.currentTimeMillis()
        val k = i.getStringExtra("k") ?: return
        val m = i.getStringExtra("m") ?: ""
        if (k == "hello") { if (m.isNotEmpty()) p.log("模块", m); return }
        if (k.startsWith("批准")) p.clickCount = p.clickCount + 1
        p.log(k, m)
    }
    companion object { const val ACTION = "com.jinping.museauto.XLOG" }
}
