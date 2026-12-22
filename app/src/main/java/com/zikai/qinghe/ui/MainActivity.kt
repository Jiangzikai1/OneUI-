package com.zikai.qinghe.ui

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.zikai.qinghe.R
import com.zikai.qinghe.core.DingTalk
import com.zikai.qinghe.core.Feature
import com.zikai.qinghe.core.FeatureManager
import com.zikai.qinghe.core.LspState
import com.zikai.qinghe.core.RootShell
import com.zikai.qinghe.core.UiFeedback
import com.zikai.qinghe.features.keepalive.KeepAlive
import com.zikai.qinghe.features.keepalive.SipGuard
import com.zikai.qinghe.features.wifi.NetUtil
import com.zikai.qinghe.features.wifi.WifiAutoLoginService

/**
 * 主界面，One UI 8 的版式：
 *   居中大标题 + 副标题 → 一列大圆角胶囊卡（左圆形图标 / 标题+副标题 / 右侧开关）→ 底部版本号
 *
 * 全是代码构建，不用 XML：这些控件全靠主题色和圆角参数驱动，
 * 写死在布局里反而要在两套 values 里同步维护。
 */
class MainActivity : BaseActivity() {

    private lateinit var tvBadge: View
    private lateinit var tvActivation: TextView
    private lateinit var tvStatusLine: TextView
    private lateinit var tvVersion: TextView
    private lateinit var listFeatures: LinearLayout
    private val ui = Handler(Looper.getMainLooper())

    private lateinit var dotLinphone: View
    private lateinit var dotVsa: View
    private lateinit var dotShizuku: View
    private lateinit var lbLinphone: TextView
    private lateinit var lbVsa: TextView
    private lateinit var lbShizuku: TextView

    private val sipListener: (SipGuard.SipStatus) -> Unit = { st ->
        ui.post { if (!isFinishing) applySipStatus(st) }
    }

    /** 每张卡的副标题（运行态显示实时状态），刷新时只改文字不重建 */
    private val liveSubs = HashMap<String, TextView>()

    /** 每张卡的圆形图标 + 上次着色状态：开关切换时即时变色，不用整页重建 */
    private val liveIcons = HashMap<String, FrameLayout>()
    private val liveIconActive = HashMap<String, Boolean>()

    @Volatile private var rootOk = false
    @Volatile private var lspOk = false

    /** root 探测是否已经出结果：没出结果前不要把开关锁死 */
    @Volatile private var rootProbed = false

    private val refreshTask = object : Runnable {
        override fun run() {
            refreshStatus()
            ui.postDelayed(this, 5000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildLayout())

        requestNeededPermissions()
        renderFeatures()
        runCatching { FeatureManager.startEnabledFeatures(onlyMissing = true) }
        runCatching { FeatureManager.syncBackgroundPolicy() }
    }

    override fun onResume() {
        super.onResume()
        UiFeedback.onResume()
        renderFeatures()
        SipGuard.addListener(sipListener)
        applySipStatus(SipGuard.status)
        SipGuard.refreshNow(applicationContext)
        ui.removeCallbacks(refreshTask)
        ui.post(refreshTask)
    }

    override fun onPause() {
        SipGuard.removeListener(sipListener)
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
        if (isFinishing && idle) android.os.Process.killProcess(android.os.Process.myPid())
    }

    // ---------------- 版式 ----------------

    private fun buildLayout(): View {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(this@MainActivity, Ui.PAD_H), Ui.topInset(this@MainActivity, 104f),
                Ui.dp(this@MainActivity, Ui.PAD_H), Ui.dp(this@MainActivity, 28f))
            setBackgroundColor(getColor(R.color.bg))
        }

        // 标题区：居中大标题 + 副标题 + 下面一行激活状态小字（原来挂在右上角，破坏了整块留白）
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(Ui.dp(this@MainActivity, 12f), 0, Ui.dp(this@MainActivity, 12f), 0)
        }
        titles.addView(Ui.title(this, "OneUI 轻盒", 32f).apply {
            gravity = Gravity.CENTER
            // 参考图那种"重"靠字重撑起来，sans-serif-medium 会显得发飘
            typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD)
        })
        val badgeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, Ui.dp(this@MainActivity, 16f), 0, 0)
        }
        tvBadge = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(getColor(R.color.text_faint))
            }
            layoutParams = LinearLayout.LayoutParams(
                Ui.dp(this@MainActivity, 6f), Ui.dp(this@MainActivity, 6f)
            ).apply { marginEnd = Ui.dp(this@MainActivity, 6f) }
        }
        badgeRow.addView(tvBadge)
        tvActivation = Ui.title(this, "未激活", 11.5f).apply {
            setTextColor(getColor(R.color.text_muted))
            typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
        }
        badgeRow.addView(tvActivation)
        titles.addView(badgeRow)
        content.addView(titles)

        content.addView(
            sipStatusCard(),
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = Ui.dp(this@MainActivity, 20f) }
        )
        content.addView(Ui.spacer(this, 56f))

        listFeatures = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(listFeatures)

        // 「设置」入口：诊断 / 日志 / 通知收在一张卡的弹窗里，首页保持干净
        content.addView(otherCard())

        tvVersion = Ui.title(this, "", 11f).apply {
            setTextColor(getColor(R.color.text_faint))
            gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
            setPadding(0, Ui.dp(this@MainActivity, 26f), 0, 0)
        }
        content.addView(tvVersion)

        return ScrollView(this).apply {
            setBackgroundColor(getColor(R.color.bg))
            isVerticalScrollBarEnabled = false
            addView(Ui.wrapColumn(this@MainActivity, content))
        }
    }

    // ---------------- SIP 在线状态（小绿点） ----------------

    private fun sipStatusCard(): LinearLayout {
        val card = Ui.card(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                Ui.dp(this@MainActivity, 8f), Ui.dp(this@MainActivity, 12f),
                Ui.dp(this@MainActivity, 8f), Ui.dp(this@MainActivity, 12f)
            )
        }
        card.addView(
            sipItem("Linphone", { dotLinphone = it }, { lbLinphone = it }),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        card.addView(
            sipItem("Voice SIP Agent", { dotVsa = it }, { lbVsa = it }),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        card.addView(
            sipItem("Shizuku (root)", { dotShizuku = it }, { lbShizuku = it }),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        return card
    }

    private fun sipItem(
        label: String,
        onDot: (View) -> Unit,
        onLabel: (TextView) -> Unit
    ): LinearLayout {
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val dot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(getColor(R.color.text_faint))
            }
            layoutParams = LinearLayout.LayoutParams(
                Ui.dp(this@MainActivity, 7f), Ui.dp(this@MainActivity, 7f)
            ).apply { marginEnd = Ui.dp(this@MainActivity, 5f) }
        }
        val text = Ui.title(this, label, 11.5f).apply {
            setTextColor(getColor(R.color.text_muted))
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            maxLines = 1
        }
        cell.addView(dot)
        cell.addView(text)
        onDot(dot)
        onLabel(text)
        return cell
    }

    private fun applySipStatus(st: SipGuard.SipStatus) {
        if (!::dotLinphone.isInitialized) return
        paintSipDot(dotLinphone, lbLinphone, st.linphone)
        paintSipDot(dotVsa, lbVsa, st.vsa)
        paintSipDot(dotShizuku, lbShizuku, st.shizuku)
    }

    /** 在线=绿点，离线/未探测=灰点 */
    private fun paintSipDot(dot: View, label: TextView, online: Boolean?) {
        val on = online == true
        (dot.background as? GradientDrawable)?.setColor(
            getColor(if (on) R.color.online else R.color.text_faint)
        )
        label.setTextColor(getColor(if (on) R.color.text_secondary else R.color.text_muted))
    }

    private fun otherCard(): LinearLayout {
        val card = Ui.card(this)
        card.orientation = LinearLayout.HORIZONTAL
        card.gravity = Gravity.CENTER_VERTICAL
        card.setOnClickListener {
            Ui.tap(card)
            showOtherSheet()
        }

        card.addView(
            Ui.iconCircle(
                ctx = this,
                iconRes = R.drawable.ic_f_gear,
                bgRes = R.color.surface_alt,
                tintRes = R.color.text_primary
            )
        )

        val texts = LinearLayout(this)
        texts.orientation = LinearLayout.VERTICAL
        texts.setPadding(Ui.dp(this, 14f), 0, 0, 0)
        texts.addView(Ui.title(this, "设置", 17f))

        val status = Ui.title(this, "Root 诊断 · 运行日志 · 钉钉推送", 12.5f)
        status.setTextColor(getColor(R.color.text_muted))
        status.typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
        status.setPadding(0, Ui.dp(this, 4f), 0, 0)
        status.maxLines = 1
        status.ellipsize = android.text.TextUtils.TruncateAt.END
        tvStatusLine = status
        texts.addView(status)

        card.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val chevron = Ui.title(this, "\u203a", 20f)
        chevron.setTextColor(getColor(R.color.text_faint))
        card.addView(chevron)
        return card
    }

    private fun showOtherSheet() {
        val mode = com.zikai.qinghe.core.AppTheme.mode(this)
        val keepStatus = KeepAlive.statusText(this)
        val dingSet = DingTalk.isConfigured(this)
        val items = arrayOf(
            "值守状态：$keepStatus",
            "外观：" + com.zikai.qinghe.core.AppTheme.label(mode) + "（点击切换）",
            "GitHub 项目页面：github.com/Jiangzikai1/OneUI-",
            "钉钉机器人：" + (if (dingSet) "已配置（点击修改）" else "未配置（点击设置）"),
            "Root 诊断",
            "运行日志"
        )
        AlertDialog.Builder(this)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> UiFeedback.toast("无人值守：$keepStatus\n默认常驻运行，无法关闭")
                    1 -> {
                        com.zikai.qinghe.core.AppTheme.setMode(
                            this, com.zikai.qinghe.core.AppTheme.next(mode)
                        )
                        recreate()
                    }
                    2 -> openGithubDownload()
                    3 -> showDingTalkDialog()
                    4 -> diagnoseRoot()
                    5 -> startActivity(Intent(this, LogActivity::class.java))
                }
            }
            .show()
    }

    /** 钉钉机器人 Webhook 配置：地址 + 可选加签密钥，支持测试发送 */
    private fun showDingTalkDialog() {
        val pad = Ui.dp(this, 20f)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, Ui.dp(this@MainActivity, 8f), pad, 0)
        }
        val etUrl = EditText(this).apply {
            hint = "https://oapi.dingtalk.com/robot/send?access_token=..."
            setText(DingTalk.webhookUrl(this@MainActivity))
            textSize = 13.5f
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        val etSecret = EditText(this).apply {
            hint = "加签密钥（可选，SEC 开头）"
            setText(DingTalk.secret(this@MainActivity))
            textSize = 13.5f
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val hint = TextView(this).apply {
            text = "每小时整点推送一次当前状态；Linphone / Voice SIP Agent / Shizuku 任一掉线时立即推送。\n断网恢复时推送断网时段与期间来电，随后第 3、6 分钟各再推一次当前状态。\n内容：当前电量、充电状态（旁路/充电中/未充电）、SIP 状态。\n机器人安全设置选「自定义关键词」填：SIP；选「加签」则填上方密钥。"
            textSize = 11.5f
            setTextColor(getColor(R.color.text_muted))
            setPadding(0, Ui.dp(this@MainActivity, 8f), 0, 0)
        }
        container.addView(
            etUrl,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = Ui.dp(this@MainActivity, 4f) }
        )
        container.addView(
            etSecret,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        container.addView(hint)
        AlertDialog.Builder(this)
            .setTitle("钉钉机器人 Webhook")
            .setView(container)
            .setPositiveButton("保存") { _, _ ->
                val url = etUrl.text.toString().trim()
                val secret = etSecret.text.toString().trim()
                if (url.isNotEmpty() && !url.startsWith("http")) {
                    UiFeedback.toast("地址需以 http:// 或 https:// 开头")
                } else {
                    DingTalk.save(this, url, secret)
                    UiFeedback.toast(if (url.isEmpty()) "已清除钉钉机器人配置" else "已保存钉钉机器人配置")
                }
            }
            .setNeutralButton("测试发送") { _, _ ->
                val url = etUrl.text.toString().trim()
                val secret = etSecret.text.toString().trim()
                if (!url.startsWith("http")) {
                    UiFeedback.toast("请先填写 Webhook 地址")
                } else {
                    DingTalk.save(this, url, secret)
                    UiFeedback.toast("正在发送测试消息…")
                    Thread {
                        val st = SipGuard.status
                        val content = SipGuard.buildStatusMessage(
                            applicationContext,
                            st.linphone != false,
                            st.vsa != false,
                            st.shizuku != false
                        )
                        val ok = runCatching {
                            DingTalk.sendNow(applicationContext, content)
                        }.getOrDefault(false)
                        ui.post {
                            UiFeedback.toast(if (ok) "测试消息已发送" else "发送失败，请检查网络、地址、关键词或加签")
                        }
                    }.start()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 点击设置里的 GitHub 入口：固定跳转项目主页，后续任何版本迭代都不会失效 */
    private fun openGithubDownload() {
        val url = "https://github.com/Jiangzikai1/OneUI-"
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            UiFeedback.toast("正在打开 GitHub 项目页面")
        }.onFailure { UiFeedback.toast("无法打开浏览器") }
    }

    // ---------------- 功能列表 ----------------

    private fun activated(f: Feature): Boolean {
        // LSP 只是"门户抓取"那一条链路的增强手段，不该拿来锁死别的功能
        if (f.requiresRoot && rootProbed && !rootOk) return false
        return true
    }

    private fun needText(f: Feature): String = when {
        f.requiresRoot && f.requiresLsp -> "需要 root + LSP"
        f.requiresLsp -> "需要 LSP"
        f.requiresRoot -> "需要 root"
        else -> ""
    }

    private fun toastWhy(f: Feature, detail: String = "") {
        val base = when {
            f.requiresRoot && !rootOk -> "要 root 才能生效：先在 KernelSU / 管理器里授权「OneUI 轻盒」"
            else -> "环境未就绪"
        }
        val msg = if (detail.isBlank()) base else "$base\n${detail.lineSequence().first().take(60)}"
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    private fun renderFeatures() {
        listFeatures.removeAllViews()
        liveSubs.clear()
        liveIcons.clear()
        liveIconActive.clear()

        FeatureManager.all().forEach { feature ->
            val ok = activated(feature)
            val locked = FeatureManager.isLocked(feature)
            val enabled = FeatureManager.isEnabled(feature) || locked

            val card = Ui.card(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                // 不再整体压暗：置灰的开关会被理解成"不允许"，改成只让副标题提示缺什么
                alpha = 1f
            }

            // 开启时蓝底白图标，关闭时灰底白图标 —— 参考图就是这个逻辑
            val icon = Ui.iconCircle(
                ctx = this,
                iconRes = if (feature.iconRes != 0) feature.iconRes else R.drawable.ic_f_gear,
                bgRes = if (enabled && ok) R.color.switch_on else R.color.surface_alt,
                tintRes = if (enabled && ok) R.color.on_accent else R.color.text_primary
            )
            card.addView(icon)
            liveIcons[feature.id] = icon
            liveIconActive[feature.id] = enabled && ok

            val texts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(Ui.dp(this@MainActivity, 14f), 0, Ui.dp(this@MainActivity, 10f), 0)
            }
            val titleRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            titleRow.addView(Ui.title(this, feature.title, 17f).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            if (locked) {
                titleRow.addView(Ui.chip(this, "已锁定", R.color.switch_on).apply {
                    setTextColor(getColor(R.color.switch_on))
                }, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = Ui.dp(this@MainActivity, 8f) })
            }
            texts.addView(titleRow)

            val sub = Ui.title(this, subTextOf(feature), 12.5f).apply {
                setTextColor(getColor(if (ok) R.color.text_muted else R.color.text_faint))
                typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
                setPadding(0, Ui.dp(this@MainActivity, 4f), 0, 0)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            texts.addView(sub)
            liveSubs[feature.id] = sub
            card.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

            if (feature.hasToggle) {
                val sw = Ui.toggle(this)
                sw.setCheckedWithoutAnimation(enabled)
                // 未锁定时永远可点：环境不齐也允许开，缺什么由副标题和 Toast 说明。
                // 已锁定：开关直接禁用并置灰，点不动，只能长按卡片解除锁定。
                sw.isEnabled = !locked
                sw.alpha = if (locked) 0.45f else 1f
                sw.onCheckedChange = { checked ->
                    if (!checked && FeatureManager.isLocked(feature)) {
                        // 兜底：已锁定功能不允许用开关关闭
                        sw.setCheckedWithoutAnimation(true)
                    } else {
                        FeatureManager.setEnabled(feature, checked)
                        if (checked && !activated(feature)) toastWhy(feature)
                        refreshCard(feature)
                        ui.postDelayed({ refreshCard(feature) }, 700)
                    }
                }
                card.addView(sw)
            } else {
                card.addView(Ui.chip(this, if (ok) "工具" else needText(feature), R.color.text_muted))
            }

            val open = feature.detailIntent(this)
            when {
                open != null -> card.setOnClickListener {
                    Ui.tap(card)
                    startActivity(open)
                }
                else -> card.setOnClickListener {
                    Ui.tap(card)
                    val live = runCatching { feature.liveStatus(FeatureManager.context()) }.getOrDefault("")
                    toastWhy(feature, live)
                }
            }
            // 防呆锁定：长按功能卡片弹出「强制开启并锁定 / 解除锁定」
            card.isLongClickable = true
            card.setOnLongClickListener {
                Ui.tap(card)
                showLockDialog(feature)
                true
            }
            listFeatures.addView(card)
        }

        refreshStatus()
    }

    /** 长按功能卡片：确认后强制开启并锁定；已锁定的再次长按可解除锁定 */
    private fun showLockDialog(feature: Feature) {
        val locked = FeatureManager.isLocked(feature)
        if (!locked) {
            AlertDialog.Builder(this)
                .setTitle("强制开启并锁定「${feature.title}」？")
                .setMessage("锁定后该功能会保持强制开启：\n• 点击开关无法关闭，会提示已锁定；\n• 只能长按卡片解除锁定；\n• 手机重启、应用更新或后台被杀后，保活会自动把它重新拉起并继续生效。")
                .setPositiveButton("锁定") { _, _ ->
                    FeatureManager.setLocked(feature, true)
                    renderFeatures()
                    UiFeedback.toast("已强制开启并锁定「${feature.title}」")
                }
                .setNegativeButton("取消", null)
                .show()
        } else {
            AlertDialog.Builder(this)
                .setTitle("解除锁定「${feature.title}」？")
                .setMessage("解除后可以正常使用开关手动关闭该功能；已开启状态保持不变。")
                .setPositiveButton("解除锁定") { _, _ ->
                    FeatureManager.setLocked(feature, false)
                    renderFeatures()
                    UiFeedback.toast("已解除锁定「${feature.title}」")
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun subTextOf(feature: Feature): String {
        val ok = activated(feature)
        val enabled = FeatureManager.isEnabled(feature)
        val live = runCatching { feature.liveStatus(FeatureManager.context()) }.getOrDefault("")
        return when {
            !ok -> needText(feature).ifBlank { feature.summary }
            enabled && live.isNotBlank() -> live.lineSequence().first().take(15)
            else -> feature.summary
        }.take(52)
    }

    private fun refreshCard(feature: Feature) {
        val sub = liveSubs[feature.id] ?: return
        val text = subTextOf(feature)
        if (sub.text != text) sub.text = text
        // 图标底色/图标色与开关状态实时同步：开启蓝底白图标，关闭灰底描边
        val icon = liveIcons[feature.id] ?: return
        val active = (FeatureManager.isEnabled(feature) || FeatureManager.isLocked(feature)) && activated(feature)
        if (liveIconActive[feature.id] != active) {
            val bg = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(getColor(if (active) R.color.switch_on else R.color.surface_alt))
                if (!active) setStroke(maxOf(1, Ui.dp(this@MainActivity, 0.8f)), getColor(R.color.divider))
            }
            icon.background = bg
            (icon.getChildAt(0) as? ImageView)?.imageTintList = ColorStateList.valueOf(
                getColor(if (active) R.color.on_accent else R.color.text_primary)
            )
            liveIconActive[feature.id] = active
        }
    }

    private fun refreshAllCards() {
        FeatureManager.all().forEach { refreshCard(it) }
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
            // 设置卡的副标题只放"一句话状态"，太长就截断，避免出现省略号
            val lspShort = lspText.substringBefore("（")
            val keepShort = if (com.zikai.qinghe.features.keepalive.KeepAliveService.running) "值守中" else "值守启动"
            val line = "$keepShort · LSP $lspShort" + (ssid?.takeIf { it.isNotBlank() }?.let { " · ${it.take(12)}" } ?: "")
            ui.post {
                val activationChanged = !rootProbed || rootOk != root || lspOk != lsp
                rootOk = root
                lspOk = lsp
                rootProbed = true
                tvStatusLine.text = line.take(30)
                tvVersion.text = "OneUI 轻盒 · ${versionName()}"
                applyBadge(root)
                if (activationChanged) renderFeatures() else refreshAllCards()
            }
        }.start()
    }

    /** 标题下方的激活状态：绿点 + "已激活"，灰点 + "未激活" */
    private fun applyBadge(root: Boolean) {
        (tvBadge.background as? GradientDrawable)?.setColor(
            getColor(if (root) R.color.online else R.color.text_faint)
        )
        tvActivation.text = if (root) "已激活" else "未激活"
        tvActivation.setTextColor(getColor(if (root) R.color.online else R.color.text_muted))
    }

    private fun diagnoseRoot() {
        UiFeedback.toast("探测中…")
        Thread {
            val p = RootShell.probe(force = true)
            ui.post {
                applyBadge(p.ok)
                UiFeedback.toast(p.detail.lineSequence().first())
            }
        }.start()
    }

    private fun versionName(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
    }.getOrDefault("")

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
        val missing = need.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            runCatching { requestPermissions(missing.toTypedArray(), 100) }
        }
    }
}
