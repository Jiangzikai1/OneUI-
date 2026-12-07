package com.zikai.qinghe.features.hotword

import android.os.SystemClock
import com.zikai.qinghe.R
import com.zikai.qinghe.core.Logs
import com.zikai.qinghe.core.RootShell

/**
 * 对应模块 s24_google_hotword。
 *
 * 该模块做三件事，缺一不可：
 *  1. 用 overlay 往 /product/etc/permissions 注入 privapp 权限 XML（对 Google 撤销 OBSERVE_ROLE_HOLDERS）；
 *  2. 把 voice_interaction_service 绑到 GsaVoiceInteractionService；
 *  3. 用一个 Zygisk 原生库做灭屏唤醒（ART hook，需要 libart.so 哈希完全匹配）。
 *
 * 第 3 步在 zygote 阶段执行，普通 APK 无论有没有 root 都做不到 —— root 只能在开机之后
 * 改文件，而那时 ART 已经加载完。所以这里不假装能做，而是把「到底缺哪一项」逐条查出来。
 *
 * 模块自带的校验很硬：只认固定指纹、固定 ART 哈希、Google 6 个 split 的哈希、Zygisk Next 864。
 * 任何一项变了，模块自己就会 abort，不会动系统。
 */
object HotwordOps {

    const val GOOGLE = "com.google.android.googlequicksearchbox"
    const val COMPONENT = "$GOOGLE/com.google.android.voiceinteraction.GsaVoiceInteractionService"

    private const val MODULE_ID = "s24_google_hotword"
    private const val ZYGISK_MODULE = "zygisksu"
    private const val EXPECTED_FINGERPRINT =
        "samsung/e3qzcx/e3q:16/BP4A.251205.006/S9280ZCS6DZJ3:user/release-keys"
    private const val ART_PATH = "/apex/com.android.art/lib64/libart.so"
    private const val EXPECTED_ART_HASH =
        "5bc9b80ee653c11930b717a2bc7abde2debe5f01809f8c4f0e7f2957ee6b3dfd"
    private const val EXPECTED_ZYGISK_CODE = "864"
    private const val PRIVAPP_XML =
        "/product/etc/permissions/privapp-permissions-s24-google-hotword-local.xml"
    private const val NATIVE_MARKER = "/dev/.s24-google-hotword-native.active"
    private const val OPT_IN_KEY = "s24_google_hotword_native"

    /** 一条环境检查：名字、是否通过、实际值（失败原因直接可读） */
    data class Check(val name: String, val ok: Boolean, val detail: String)

    data class Outcome(val ok: Boolean, val message: String)

    @Volatile
    private var cache: List<Check>? = null

    @Volatile
    private var cacheAt = 0L

    /**
     * 逐项体检。结果缓存 30 秒 —— 界面每 5 秒刷一次状态，不能每次都起一堆 su 进程。
     */
    fun diagnose(force: Boolean = false): List<Check> {
        val now = SystemClock.elapsedRealtime()
        cache?.let { if (!force && now - cacheAt < 30_000L) return it }

        if (!RootShell.isAvailable()) {
            val r = listOf(Check("root", false, "未授权"))
            cache = r
            cacheAt = now
            return r
        }

        // 一次 su 把所有需要的值全取回来，避免多次 fork
        val script = listOf(
            "echo FP=\$(getprop ro.build.fingerprint)",
            "echo ART=\$(sha256sum $ART_PATH 2>/dev/null | cut -d' ' -f1)",
            "echo ZN=\$(sed -n 's/^versionCode=//p' /data/adb/modules/$ZYGISK_MODULE/module.prop 2>/dev/null)",
            "echo ZNDIS=\$([ -e /data/adb/modules/$ZYGISK_MODULE/disable ] && echo 1 || echo 0)",
            "echo INST=\$(sed -n 's/^version=//p' /data/adb/modules/$MODULE_ID/module.prop 2>/dev/null)",
            "echo ASST=\$(cmd settings --user 0 get secure assistant 2>/dev/null)",
            "echo PRIV=\$(ls $PRIVAPP_XML 2>/dev/null)",
            "echo NAT=\$([ -f $NATIVE_MARKER ] && echo 1 || echo 0)",
            "echo BB=\$([ -x /data/adb/ksu/bin/busybox ] && echo 1 || echo 0)",
            "echo KD=\$([ -x /data/adb/ksud ] && echo 1 || echo 0)",
            "echo ROLE=\$(cmd role get-role-holders --user 0 android.app.role.ASSISTANT 2>/dev/null)"
        ).joinToString("; ")

        val out = RootShell.exec(script, timeoutSec = 25)
        val map = out.lineSequence()
            .mapNotNull { line ->
                val i = line.indexOf('=')
                if (i <= 0) null else line.substring(0, i).trim() to line.substring(i + 1).trim()
            }
            .toMap()

        val fp = map["FP"].orEmpty()
        val art = map["ART"].orEmpty()
        val znCode = map["ZN"].orEmpty()
        val znDisabled = map["ZNDIS"] == "1"
        val installed = map["INST"].orEmpty()
        val assistant = map["ASST"].orEmpty()
        val priv = map["PRIV"].orEmpty()
        val nat = map["NAT"] == "1"
        val bb = map["BB"] == "1"
        val kd = map["KD"] == "1"
        val roles = map["ROLE"].orEmpty()

        val checks = listOf(
            Check(
                "root",
                true,
                "已授权"
            ),
            Check(
                "固件指纹",
                fp == EXPECTED_FINGERPRINT,
                if (fp == EXPECTED_FINGERPRINT) fp else "当前 $fp\n模块只认 $EXPECTED_FINGERPRINT"
            ),
            Check(
                "Zygisk Next",
                znCode == EXPECTED_ZYGISK_CODE && !znDisabled,
                when {
                    znCode.isEmpty() -> "未安装 zygiKs 模块（/data/adb/modules/$ZYGISK_MODULE 不存在）"
                    znDisabled -> "Zygisk Next 已被停用"
                    znCode == EXPECTED_ZYGISK_CODE -> "versionCode $znCode，已启用"
                    else -> "versionCode $znCode，模块要求 $EXPECTED_ZYGISK_CODE"
                }
            ),
            Check(
                "ART 哈希",
                art == EXPECTED_ART_HASH,
                if (art == EXPECTED_ART_HASH) "匹配" else "当前 ${art.ifEmpty { "读取失败" }}\n原生库只对特定 ART 编译"
            ),
            Check(
                "KernelSU 工具",
                bb && kd,
                when {
                    bb && kd -> "busybox / ksud 就绪"
                    else -> "缺少 ${if (!bb) "busybox " else ""}${if (!kd) "ksud" else ""}".trim()
                }
            ),
            Check(
                "默认助手",
                assistant == GOOGLE || roles.contains(GOOGLE),
                if (assistant == GOOGLE || roles.contains(GOOGLE)) "已是 Google" else "当前为 ${assistant.ifEmpty { "无" }}"
            ),
            Check(
                "热词模块",
                installed.isNotEmpty(),
                if (installed.isNotEmpty()) "已安装 v$installed" else "未安装原生组件"
            ),
            Check(
                "权限 overlay",
                priv.isNotEmpty(),
                if (priv.isNotEmpty()) "已挂载" else "未挂载（需模块开机生效）"
            ),
            Check(
                "原生标记",
                nat,
                if (nat) "在位" else "缺失（需模块开机生效）"
            )
        )

        cache = checks
        cacheAt = now
        Logs.i("hotword", checks.joinToString(" | ") { "${it.name}=${it.ok}" })
        return checks
    }

    /** 真正能做的那一步：把助手绑定到 GsaVoiceInteractionService */
    fun enable(): Outcome {
        val checks = diagnose(force = true)
        if (checks.first().name == "root" && !checks.first().ok) {
            return Outcome(false, "需要 root 授权")
        }

        val current = RootShell.exec(
            "cmd settings --user 0 get secure voice_interaction_service", timeoutSec = 8
        ).trim()
        if (current.isBlank() || current == "null") {
            RootShell.exec(
                "cmd settings --user 0 put secure voice_interaction_service $COMPONENT",
                timeoutSec = 8
            )
            Logs.i("hotword", "已绑定 voice_interaction_service")
        }

        val nativeReady = checks.firstOrNull { it.name == "原生标记" }?.ok == true
        if (nativeReady) {
            RootShell.exec("cmd settings --user 0 put secure $OPT_IN_KEY 1", timeoutSec = 8)
        }

        val failed = checks.filter { !it.ok && it.name != "root" }
        return if (failed.isEmpty()) {
            Outcome(true, "全部就绪，热词已开启")
        } else {
            Outcome(
                false,
                "助手已绑定，但还差 ${failed.size} 项：${failed.joinToString("、") { it.name }}\n" +
                    failed.joinToString("\n") { "· ${it.name}：${it.detail}" }
            )
        }
    }

    fun disable(): Outcome {
        if (!RootShell.isAvailable()) return Outcome(false, "需要 root 授权")
        RootShell.exec("cmd settings --user 0 put secure $OPT_IN_KEY 0", timeoutSec = 8)
        return Outcome(true, "已关闭 opt-in；助手绑定需在系统设置里改回")
    }

    /** 卡片上的两行摘要 */
    fun summary(): String {
        val checks = diagnose()
        if (checks.first().name == "root" && !checks.first().ok) return "需要 root"
        val failed = checks.filter { !it.ok }
        return if (failed.isEmpty()) {
            "全部就绪 · 热词可用"
        } else {
            "缺 ${failed.joinToString("、") { it.name }}"
        }
    }

    fun invalidate() {
        cache = null
        cacheAt = 0L
    }
}

class HotwordFeature : com.zikai.qinghe.core.Feature {

    override val id: String = "hotword"
    override val title: String = "Hey Google 热词（国行开启）"
    override val summary: String =
        "对应 s24_google_hotword：privapp 权限 + 助手绑定 + Zygisk 原生灭屏唤醒，本页会逐项检查环境"
    override val iconRes: Int = R.drawable.ic_f_mic
    override val requiresRoot: Boolean = true

    override fun onEnable(ctx: com.zikai.qinghe.core.FeatureContext) {
        val r = HotwordOps.enable()
        last = r.message
        Logs.i("hotword", "enable -> ${r.ok}: ${r.message.replace("\n", " | ")}")
    }

    override fun onDisable(ctx: com.zikai.qinghe.core.FeatureContext) {
        val r = HotwordOps.disable()
        last = r.message
        Logs.i("hotword", "disable -> ${r.message}")
    }

    override fun liveStatus(ctx: com.zikai.qinghe.core.FeatureContext): String {
        val s = HotwordOps.summary()
        return if (last.isBlank()) s else "$s\n${last.take(180)}"
    }

    companion object {
        @Volatile
        private var last: String = ""
    }
}
