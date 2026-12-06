package com.zikai.qinghe.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.zikai.qinghe.R
import com.zikai.qinghe.core.Feature
import com.zikai.qinghe.core.FeatureManager
import com.zikai.qinghe.core.LspState
import com.zikai.qinghe.core.RootShell
import com.zikai.qinghe.core.UiFeedback
import com.zikai.qinghe.features.wifi.NetUtil
import com.zikai.qinghe.features.wifi.NotificationHelper
import com.zikai.qinghe.features.wifi.WifiAutoLoginService

class MainActivity : Activity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvBadge: View
    private lateinit var tvLastEvent: TextView
    private lateinit var listFeatures: LinearLayout
    private lateinit var listSystem: LinearLayout
    private val ui = Handler(Looper.getMainLooper())

    /** 每张卡片的实时状态 chip，刷新时只改文字，不重建列表（否则点开关会卡一下） */
    private val liveChips = HashMap<String, TextView>()

    /** 激活条件：root 可用 / LSP 已注入。未激活时，依赖它们的开关一律不可点。 */
    @Volatile
    private var rootOk = false

    @Volatile
    private var lspOk = false

    private val refreshTask = object : Runnable {
        override fun run() {
            refreshStatus()
            ui.postDelayed(this, 5000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        tvStatus = findViewById(R.id.tvStatus)
        tvBadge = findViewById(R.id.tvBadge)
        tvLastEvent = findViewById(R.id.tvLastEvent)
        listFeatures = findViewById(R.id.listFeatures)
        listSystem = findViewById(R.id.listSystem)

        requestNeededPermissions()
        renderFeatures()
        renderSystem()
        // 只有存在已开启的功能时才恢复后台，否则什么也不做
        runCatching { FeatureManager.startEnabledFeatures() }
        runCatching { FeatureManager.syncBackgroundPolicy() }
    }

    override fun onResume() {
        super.onResume()
        UiFeedback.onResume()
        renderFeatures()
        ui.removeCallbacks(refreshTask)
        ui.post(refreshTask)
    }

    override fun onPause() {
        UiFeedback.onPause()
        ui.removeCallbacks(refreshTask)
        super.onPause()
    }

    override fun onDestroy() {
        ui.removeCallbacks(refreshTask)
        val idle = !FeatureManager.anyEnabled()
        if (isFinishing) runCatching { FeatureManager.syncBackgroundPolicy() }
        super.onDestroy()
        // 一个开关都没开时，退出即结束进程：不留空壳、不等系统回收
        if (isFinishing && idle) {
            android.os.Process.killProcess(android.os.Process.myPid())
        }
    }

    // ---------------- 功能列表 ----------------

    private fun activated(f: Feature): Boolean {
        if (f.requiresRoot && !rootOk) return false
        if (f.requiresLsp && !lspOk) return false
        return true
    }

    private fun needText(f: Feature): String = when {
        f.requiresRoot && f.requiresLsp -> "需要 root + LSP"
        f.requiresLsp -> "需要 LSP"
        f.requiresRoot -> "需要 root"
        else -> ""
    }

    private fun toastWhy(f: Feature) {
        val msg = when {
            f.requiresRoot && !rootOk -> "未激活：先在 KernelSU / 管理器里给「OneUI 轻盒」授权 root"
            f.requiresLsp && !lspOk -> "未激活：LSPosed / Vector 尚未注入本应用"
            else -> "未激活"
        }
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun renderFeatures() {
        listFeatures.removeAllViews()
        liveChips.clear()
        FeatureManager.all().forEach { feature ->
            val ctx = this
            val ok = activated(feature)
            val card = Ui.card(ctx)
            card.alpha = if (ok) 1f else 0.5f
            val head = Ui.horizontal(ctx)

            val title = Ui.title(ctx, feature.title, 15f)
            head.addView(
                title,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )

            if (feature.hasToggle) {
                val sw = Ui.toggle(ctx)
                sw.setCheckedWithoutAnimation(FeatureManager.isEnabled(feature))
                sw.isEnabled = ok
                sw.onCheckedChange = { checked ->
                    if (!activated(feature)) {
                        sw.setCheckedWithoutAnimation(!checked)
                        toastWhy(feature)
                    } else {
                        FeatureManager.setEnabled(feature, checked)
                        refreshChip(feature)
                        ui.postDelayed({ refreshChip(feature) }, 700)
                    }
                }
                head.addView(sw)
            } else {
                head.addView(Ui.chip(ctx, if (ok) "工具" else needText(feature), R.color.text_muted))
            }
            card.addView(head)

            // 卡片只留「标题 + 开关 + 一行状态」，说明文字全部去掉
            val open = if (ok) feature.detailIntent(ctx) else null
            if (open != null) {
                val openDetail = { startActivity(open); Unit }
                card.setOnClickListener { openDetail() }
            } else if (!ok) {
                card.setOnClickListener { toastWhy(feature) }
            }

            val live = feature.liveStatus(FeatureManager.context())
            if (live.isNotBlank()) {
                val line = Ui.horizontal(ctx)
                line.setPadding(0, Ui.dp(ctx, 9f), 0, 0)
                val chip = Ui.chip(ctx, live.lineSequence().first().take(48), R.color.text_muted)
                line.addView(chip)
                card.addView(line)
                liveChips[feature.id] = chip
            }
            listFeatures.addView(card)
        }
    }

    private fun refreshChip(feature: Feature) {
        val chip = liveChips[feature.id] ?: return
        val t = feature.liveStatus(FeatureManager.context())
        val first = t.lineSequence().firstOrNull().orEmpty().take(48)
        if (first.isNotBlank() && chip.text != first) chip.text = first
    }

    private fun refreshAllChips() {
        FeatureManager.all().forEach { refreshChip(it) }
    }

    private fun renderSystem() {
        listSystem.removeAllViews()
        val diag = Ui.row(this)
        val body = Ui.title(this, "Root 诊断", 14f)
        diag.addView(body)
        diag.setOnClickListener {
            body.text = "探测中…"
            Thread {
                val p = RootShell.probe(force = true)
                ui.post {
                    applyBadge(p.ok)
                    body.text = if (p.ok) "Root 正常" else "Root 未授权"
                    UiFeedback.toast(p.detail.lineSequence().first())
                }
            }.start()
        }
        listSystem.addView(diag)

        addSysRow("隐藏后台通知") {
            runCatching {
                startActivity(NotificationHelper.channelSettings(this))
                UiFeedback.toast("把「后台运行」关掉即可，功能不受影响")
            }.onFailure { UiFeedback.toast("无法打开通知设置") }
        }

        addSysRow("运行日志") {
            startActivity(Intent(this, LogActivity::class.java))
        }
    }

    private fun addSysRow(title: String, onClick: () -> Unit) {
        val row = Ui.row(this)
        row.addView(Ui.title(this, title, 14f))
        row.setOnClickListener { onClick() }
        listSystem.addView(row)
    }

    // ---------------- 状态 ----------------

    private fun refreshStatus() {
        Thread {
            val root = RootShell.isAvailable()
            val lsp = LspState.isActive(this)
            runCatching { FeatureManager.syncBackgroundPolicy() }
            val ssid = NetUtil.ssid(this)
            val running = WifiAutoLoginService.running
            val lspText = LspState.describe(this)
            val text = "LSP $lspText · 服务 ${if (running) "运行中" else "未运行"} · WiFi ${ssid ?: "未知"}"
            val last = WifiAutoLoginService.lastEvent
            ui.post {
                val activationChanged = rootOk != root || lspOk != lsp
                rootOk = root
                lspOk = lsp
                tvStatus.text = text
                tvLastEvent.text = "最近事件：$last"
                applyBadge(root)
                // 只有激活状态变了才需要重建列表；平时只改文字
                if (activationChanged) renderFeatures() else refreshAllChips()
            }
        }.start()
    }

    /** 右上角只有一个圆点：在线是绿点（带淡绿光晕），未激活是灰点 */
    private fun applyBadge(root: Boolean) {
        val outer = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(getColor(if (root) R.color.online_soft else R.color.surface_alt))
        }
        val inner = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(getColor(if (root) R.color.online else R.color.text_faint))
        }
        val layered = LayerDrawable(arrayOf(outer, inner))
        val inset = Ui.dp(this, 3f)
        layered.setLayerInset(1, inset, inset, inset, inset)
        tvBadge.background = layered
    }

    // ---------------- 权限 ----------------

    /**
     * 读 SSID 的权限：Android 13+ 只要 NEARBY_WIFI_DEVICES（Manifest 已声明 neverForLocation），
     * Android 12 及以下才需要位置权限。绝不为了非位置用途去申请定位。
     */
    private fun requestNeededPermissions() {
        val need = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 33) {
            need.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            need.add(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            need.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val missing = need.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            runCatching { requestPermissions(missing.toTypedArray(), 100) }
        }
    }
}
