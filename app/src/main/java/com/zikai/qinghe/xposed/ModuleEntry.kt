package com.zikai.qinghe.xposed

import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_LoadPackage
import de.robv.android.xposed.XposedBridge

/**
 * LSPosed / Vector 入口类（assets/xposed_init 中声明）。
 *
 * 设计约定：每加一个需要 Hook 的能力，就实现 HookFeature 并加进 features 列表，
 * 与 root 引擎的能力（Feature）彼此独立、互不依赖。
 */
class ModuleEntry : IXposedHookLoadPackage {

    private val features: List<HookFeature> = listOf(
        SelfAliveHook(),
        CaptivePortalHook()
    )

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        val matched = features.filter { lpparam.packageName in it.targets() }
        if (matched.isEmpty()) return
        matched.forEach { f ->
            runCatching { f.onHook(lpparam) }
                .onFailure { XposedBridge.log("QingHe: ${f.id} 执行失败: ${it.message}") }
        }
    }

    init {
        XposedBridge.log("QingHe: module loaded")
    }
}
