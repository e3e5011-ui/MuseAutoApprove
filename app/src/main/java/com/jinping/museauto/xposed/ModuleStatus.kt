package com.jinping.museauto.xposed

/** LSPosed 激活本模块后，这个方法会被挂成返回 true。 */
object ModuleStatus {
    @JvmStatic fun isActive(): Boolean = false
}
