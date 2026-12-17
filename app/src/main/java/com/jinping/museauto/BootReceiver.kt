package com.jinping.museauto

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 开机、本应用更新后：自动提权（开无障碍/通知使用权），无障碍服务起来后会拉起虚拟屏守护进程。 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val pr = goAsync()
        Thread {
            try {
                val p = Prefs(c)
                if (p.autoElevate) {
                    val r = Elevator.elevateAll(c)
                    p.log("提权", "${i.action?.substringAfterLast('.')} → ${r.channel}: " + r.lines.joinToString("；"))
                }
                if (p.vdEnabled) com.jinping.museauto.vd.VdClient.ensure(c)
            } catch (_: Throwable) {} finally { pr.finish() }
        }.start()
    }
}
