package com.zikai.qinghe.xposed

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import de.robv.android.xposed.XC_LoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers

/**
 * Hook 1：系统"请登录网络"页面出现时，立刻通知本应用去静默登录。
 *
 * 为什么需要：纯后台监听只能等系统回调；而系统在弹出门户页面时往往已经卡在
 * 未验证状态，这个 Hook 可以把触发时机提前到"页面刚创建"，省掉一轮探测等待。
 *
 * 不做任何 UI 篡改，也不读取凭证；登录仍由本应用的 root/HTTP 引擎完成。
 */
class CaptivePortalHook : HookFeature {

    override val id: String = "lsp_captive_portal"

    /**
     * 门户登录页的 APK 包名有两种：Google 版是 com.google.android.captiveportallogin，
     * AOSP 版是 com.android.captiveportallogin。Java 包名两者都是 com.android.captiveportallogin，
     * 所以下面找类名不变，只有 APK 包名要两边都列上。
     */
    override fun targets(): Set<String> = setOf(
        "com.google.android.captiveportallogin",
        "com.android.captiveportallogin",
        "android"
    )

    override fun onHook(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName == "android") {
            XposedBridge.log("QingHe: 系统框架已注入")
            return
        }
        XposedBridge.log("QingHe: 注入 ${lpparam.packageName}")

        val activityClass = findActivityClass(lpparam) ?: run {
            XposedBridge.log("QingHe: 未找到 CaptivePortalLoginActivity，跳过")
            return
        }

        listOf("onCreate", "onResume").forEach { method ->
            runCatching {
                val args: Array<Any> = if (method == "onCreate") {
                    arrayOf(Bundle::class.java, hook)
                } else {
                    arrayOf(hook)
                }
                XposedHelpers.findAndHookMethod(activityClass, method, *args)
                XposedBridge.log("QingHe: hooked $method")
            }.onFailure { XposedBridge.log("QingHe: hook $method 失败: ${it.message}") }
        }
    }

    private fun findActivityClass(lpparam: XC_LoadPackage.LoadPackageParam): Class<*>? {
        listOf(
            "com.android.captiveportallogin.CaptivePortalLoginActivity",
            "com.android.captiveportallogin.CaptivePortalLogin"
        ).forEach { name ->
            val c = runCatching { XposedHelpers.findClass(name, lpparam.classLoader) }.getOrNull()
            if (c != null) return c
        }
        return null
    }

    private val hook = object : XC_MethodHook() {
        override fun afterHookedMethod(param: MethodHookParam) {
            runCatching {
                val activity = param.thisObject as? Activity ?: return@runCatching
                val url = activity.intent?.dataString ?: ""
                LspBridge.sendPortalSeen(activity, url)
                XposedBridge.log("QingHe: 门户页面出现 -> $url")
            }
        }
    }

    companion object {
        const val PORTAL_PACKAGE = "com.google.android.captiveportallogin"
    }
}
