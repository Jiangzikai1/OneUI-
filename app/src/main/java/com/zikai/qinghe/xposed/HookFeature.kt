package com.zikai.qinghe.xposed

import de.robv.android.xposed.XC_LoadPackage

/**
 * LSP Hook 功能的统一契约。
 *
 * 这里刻意不依赖 SharedPreferences / FeatureManager：
 * Hook 代码运行在**目标进程**（例如系统框架、CaptivePortalLogin），
 * 那个进程的 uid 不是我们的应用，读不到本应用私有数据。
 * 需要把结果传回本应用时，统一用广播（见 LspBridge）。
 */
interface HookFeature {

    val id: String

    /** 需要注入的包名 */
    fun targets(): Set<String>

    fun onHook(lpparam: XC_LoadPackage.LoadPackageParam)
}
