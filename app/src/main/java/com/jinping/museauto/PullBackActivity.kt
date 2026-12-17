package com.jinping.museauto

import android.app.Activity
import android.os.Bundle
import android.widget.Toast

/** 「打开 Muse」入口：先把 Muse 从虚拟屏拉回手机屏再打开。通知按钮和桌面快捷图标都走这里。 */
class PullBackActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val s = AutoApproveService.instance
        if (s != null) s.vdPullBack()
        else {
            Prefs(this).targets().firstOrNull()?.let { packageManager.getLaunchIntentForPackage(it) }?.let { startActivity(it) }
                ?: Toast.makeText(this, "无障碍服务没开", Toast.LENGTH_SHORT).show()
        }
        finish()
    }
}
