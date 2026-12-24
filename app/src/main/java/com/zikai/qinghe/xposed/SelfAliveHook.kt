package com.zikai.qinghe.xposed

import android.content.Context
import de.robv.android.xposed.XC_LoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import com.zikai.qinghe.core.Prefs

/**
 * Hook 0：证明"LSP 已把本模块注入到本应用进程"。
 *
 * 运行在本应用自己的进程里（同 uid），所以可以直接写 SharedPreferences 打时间戳，
 * UI 用这个时间戳显示 LSP 是否真的生效，而不是靠猜。
 */
class SelfAliveHook : HookFeature {

    override val id: String = "lsp_self_alive"

    override fun targets(): Set<String> = setOf(SELF_PACKAGE)

    override fun onHook(lpparam: XC_LoadPackage.LoadPackageParam) {
        runCatching {
            XposedHelpers.findAndHookMethod(
                "android.app.Application",
                lpparam.classLoader,
                "onCreate",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        runCatching {
                            val app = param.thisObject as? Context ?: return@runCatching
                            // 写独立标记文件而不是走 Prefs：Hook 由 Xposed 的类加载器执行，
                            // 与 App 自己的 Prefs 单例不是同一个实例，避免两个实例同时写设置文件
                            val f = java.io.File(app.filesDir, "lsp_last_alive")
                            f.writeText(System.currentTimeMillis().toString())
                            XposedBridge.log("QingHe: self alive")
                        }
                    }
                }
            )
            XposedBridge.log("QingHe: self hook installed")
        }.onFailure {
            XposedBridge.log("QingHe: self hook 失败: ${it.message}")
        }
    }

    companion object {
        const val SELF_PACKAGE = "com.zikai.qinghe"
        const val KEY_LAST_ALIVE = "lsp_last_alive"
    }
}
