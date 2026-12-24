package com.zikai.qinghe.ui

import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.zikai.qinghe.R
import com.zikai.qinghe.core.RootShell
import com.zikai.qinghe.core.UiFeedback
import com.zikai.qinghe.features.wifi.NetUtil
import com.zikai.qinghe.features.wifi.WifiAccount
import com.zikai.qinghe.features.wifi.WifiAccounts
import com.zikai.qinghe.features.wifi.WifiAutoLoginService
import com.zikai.qinghe.features.wifi.WifiSuggester

/**
 * WiFi 账号管理：一个 SSID 一套账号，公司、宿舍各存一份，走到哪套自动用哪套。
 *
 * 单个页面两种形态（列表 / 编辑），不额外开 Activity —— 状态就一个对象，切起来简单。
 */
class WifiDetailActivity : BaseActivity() {

    @Volatile
    private var lastSysSyncAt = 0L
    private var justCreated = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showList()
    }

    override fun onResume() {
        super.onResume()
        UiFeedback.onResume()
        // 回到页面时刷新「已连接」状态，并让服务再检测一次范围内已保存的 WiFi
        if (!justCreated) showList() else justCreated = false
    }

    override fun onPause() {
        UiFeedback.onPause()
        super.onPause()
    }

    // ---------------- 列表 ----------------

    private fun showList() {
        // 系统里连接过的 WiFi 自动备份进账号库（root 读系统配置），有新条目时刷新列表
        val now = SystemClock.elapsedRealtime()
        if (now - lastSysSyncAt > 30_000L) {
            lastSysSyncAt = now
            Thread {
                val n = runCatching { WifiAccounts.syncFromSystem(this) }.getOrDefault(0)
                if (n > 0) runOnUiThread {
                    if (!isFinishing) {
                        UiFeedback.toast("已备份 $n 个连接过的 WiFi")
                        showList()
                    }
                }
            }.start()
        }

        val content = page()
        content.addView(Ui.pageHeader(this, "WiFi 账号") { finish() })

        val ssid = NetUtil.ssid(this)
        val accounts = WifiAccounts.loadAll(this)

        val top = Ui.Group(this)
        // 当前网络：一键把现在连着的这个网络加进来
        if (!ssid.isNullOrBlank()) {
            val exist = accounts.firstOrNull { it.key == ssid.trim().lowercase() }
            val row = Ui.settingRow(this, ssid, if (exist != null) "已保存 · 点击编辑" else "当前已连接 · 点击添加")
            row.addView(Ui.chevron(this))
            row.isClickable = true
            row.setOnClickListener {
                Ui.tap(row)
                showEditor(exist ?: WifiAccount(ssid = ssid, security = NetUtil.currentSecurityType(this), autoConnect = true), existing = exist != null)
            }
            top.addRow(row)
        }
        // 手动添加：扫描不到 / 隐藏 / 当前不在范围内的网络
        val addRow = Ui.settingRow(this, "添加网络", "手动填写扫描不到或隐藏的 WiFi")
        addRow.addView(Ui.chevron(this))
        addRow.isClickable = true
        addRow.setOnClickListener {
            Ui.tap(addRow)
            showEditor(WifiAccount(security = "wpa2", autoConnect = true), existing = false)
        }
        top.addRow(addRow)
        content.addView(top)

        content.addView(Ui.title(this, "范围内的已保存网络会自动连接；系统里连接过的 WiFi 会自动备份到这里（含密码）", 12f).apply {
            setTextColor(getColor(R.color.text_muted))
            typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
            setPadding(Ui.dp(this@WifiDetailActivity, 4f), 0, Ui.dp(this@WifiDetailActivity, 4f), Ui.dp(this@WifiDetailActivity, 14f))
        })

        if (accounts.isEmpty()) {
            content.addView(Ui.title(this, "还没有保存任何网络", 13f).apply {
                setTextColor(getColor(R.color.text_muted))
                gravity = Gravity.CENTER
                setPadding(0, Ui.dp(this@WifiDetailActivity, 34f), 0, 0)
            })
        } else {
            val group = Ui.Group(this)
            accounts.forEach { account ->
                // 蓝点 = 当前正连着的这个 WiFi；灰点 = 只是保存着、当前没连
                val connected = !ssid.isNullOrBlank() && account.ssid.isNotBlank() &&
                    account.key == ssid.trim().lowercase()
                val row = Ui.settingRow(
                    this,
                    account.ssid.ifBlank { "任意门户 WiFi" },
                    buildString {
                        if (account.login.isNotBlank()) {
                            append(account.login)
                            if (account.security == "open") append(" · 开放网络")
                        } else if (account.security == "open") {
                            append("开放网络")
                        } else {
                            append("仅 WiFi 密码")
                        }
                        if (account.ssid.isNotBlank()) append(if (connected) " · 当前已连接" else " · 自动连接")
                    }
                )
                val dot = View(this).apply {
                    background = Ui.rounded(
                        this@WifiDetailActivity,
                        if (connected) R.color.switch_on else R.color.surface_alt,
                        999f
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        Ui.dp(this@WifiDetailActivity, 10f), Ui.dp(this@WifiDetailActivity, 10f)
                    ).apply { marginEnd = Ui.dp(this@WifiDetailActivity, 10f) }
                }
                row.addView(dot, 0)
                if (connected) {
                    val chip = Ui.chip(this, "已连接", R.color.switch_on)
                    val lp = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = Ui.dp(this@WifiDetailActivity, 6f) }
                    row.addView(chip, lp)
                }
                row.addView(Ui.chevron(this))
                row.isClickable = true
                row.setOnClickListener {
                    Ui.tap(row)
                    showEditor(account, existing = true)
                }
                group.addRow(row)
            }
            content.addView(group)
        }

        mount(content)
        // 进页面就检测一次：范围内有已保存的 WiFi 就立刻尝试连接
        WifiAutoLoginService.kickAutoConnect(this)
    }

    private fun accountRow(account: WifiAccount): LinearLayout {
        val card = Ui.card(this)
        card.orientation = LinearLayout.HORIZONTAL
        card.gravity = Gravity.CENTER_VERTICAL

        val ok = account.ready
        card.addView(
            Ui.iconCircle(
                ctx = this, iconRes = R.drawable.ic_f_wifi,
                bgRes = if (ok) R.color.switch_on else R.color.surface_alt,
                tintRes = if (ok) R.color.on_accent else R.color.text_primary
            )
        )

        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(this@WifiDetailActivity, 14f), 0, 0, 0)
        }
        texts.addView(Ui.title(this, account.ssid.ifBlank { "任意门户 WiFi" }, 16f))
        val desc = buildString {
            append(account.login.ifBlank { "未填账号" })
            if (account.security == "open") append(" · 开放网络")
        }
        texts.addView(Ui.title(this, desc, 12.5f).apply {
            setTextColor(getColor(R.color.text_muted))
            typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
            setPadding(0, Ui.dp(this@WifiDetailActivity, 4f), 0, 0)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        card.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        card.addView(Ui.chip(this, if (account.ssid.isNotBlank()) "自动连" else "门户", R.color.switch_on))
        card.setOnClickListener {
            Ui.tap(card)
            showEditor(account, existing = true)
        }
        return card
    }

    // ---------------- 编辑 ----------------

    private fun showEditor(original: WifiAccount, existing: Boolean = false) {
        var account = original

        val content = page()
        content.addView(Ui.pageHeader(this, if (original.ssid.isBlank()) "新增网络" else "编辑网络") { showList() })

        val fSsid = field(content, "SSID（网络名）", original.ssid, InputType.TYPE_CLASS_TEXT)
        val fLogin = field(content, "账号（门户登录用，家庭 WiFi 可留空）", original.login, InputType.TYPE_CLASS_TEXT)
        val fPwd = field(content, "密码（WiFi 连接密码 / 门户密码）", original.password,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val etSsid = fSsid.edit
        val etLogin = fLogin.edit
        val etPwd = fPwd.edit

        // 网络类型：开放网络不需要密码
        val typeCard = Ui.card(this)
        typeCard.addView(Ui.title(this, "网络类型", 14f))
        val typeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, Ui.dp(this@WifiDetailActivity, 10f), 0, 0)
        }
        val chips = listOf("需要密码" to "wpa2", "开放网络" to "open")
        val chipViews = ArrayList<TextView>()
        chips.forEach { (label, value) ->
            val chip = Ui.chip(this, label, R.color.text_secondary).apply {
                textSize = 12f
                setPadding(Ui.dp(this@WifiDetailActivity, 14f), Ui.dp(this@WifiDetailActivity, 8f),
                    Ui.dp(this@WifiDetailActivity, 14f), Ui.dp(this@WifiDetailActivity, 8f))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = Ui.dp(this@WifiDetailActivity, 8f) }
                setOnClickListener {
                    Ui.tap(this)
                    account = account.copy(security = value)
                    refreshChips(chipViews, chips.map { it.second }, account.security)
                    fPwd.card.visibility = if (value == "open") View.GONE else View.VISIBLE
                }
            }
            chipViews.add(chip)
            typeRow.addView(chip)
        }
        typeCard.addView(typeRow)
        refreshChips(chipViews, chips.map { it.second }, account.security)
        fPwd.card.visibility = if (original.security == "open") View.GONE else View.VISIBLE
        content.addView(typeCard)

        var autoLogin = original.autoLogin
        content.addView(switchRow("自动登录", "联网后自动提交账号", autoLogin) { autoLogin = it; true })

        // 自动连接统一跟随主页总开关：保存的 WiFi（含仅密码的家庭网络）都会自动连
        content.addView(Ui.title(this, "保存后随总开关自动连接：WiFi 关闭会被自动打开，离开范围自动重连", 12f).apply {
            setTextColor(getColor(R.color.text_muted))
            typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
            setPadding(Ui.dp(this@WifiDetailActivity, 4f), Ui.dp(this@WifiDetailActivity, 2f),
                Ui.dp(this@WifiDetailActivity, 4f), Ui.dp(this@WifiDetailActivity, 8f))
        })

        val save = Ui.row(this).apply {
            setPadding(Ui.dp(this@WifiDetailActivity, 14f), Ui.dp(this@WifiDetailActivity, 15f),
                Ui.dp(this@WifiDetailActivity, 14f), Ui.dp(this@WifiDetailActivity, 15f))
            setOnClickListener {
                Ui.tap(this)
                val ssid = etSsid.text.toString().trim()
                if (ssid.isBlank()) {
                    UiFeedback.toast("SSID 不能为空")
                    return@setOnClickListener
                }
                val next = account.copy(
                    ssid = ssid,
                    login = etLogin.text.toString().trim(),
                    password = etPwd.text.toString(),
                    autoLogin = autoLogin,
                    autoConnect = true
                )
                // 改了 SSID 先把旧的那条删掉，避免留下空壳
                if (original.ssid.isNotBlank() && original.key != next.key) {
                    WifiAccounts.remove(this@WifiDetailActivity, original.key)
                }
                WifiAccounts.upsert(this@WifiDetailActivity, next)
                Thread { WifiSuggester.sync(this@WifiDetailActivity, force = true) }.start()
                if (WifiAutoLoginService.running) {
                    WifiAutoLoginService.stop(this@WifiDetailActivity)
                    WifiAutoLoginService.start(this@WifiDetailActivity)
                }
                UiFeedback.toast("已保存 $ssid")
                showList()
            }
        }
        save.addView(Ui.title(this, "保存", 15f).apply {
            setTextColor(getColor(R.color.switch_on))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
        })
        content.addView(save)

        if (existing && original.ssid.isNotBlank()) {
            val del = Ui.row(this).apply {
                setPadding(Ui.dp(this@WifiDetailActivity, 14f), Ui.dp(this@WifiDetailActivity, 15f),
                    Ui.dp(this@WifiDetailActivity, 14f), Ui.dp(this@WifiDetailActivity, 15f))
                setOnClickListener {
                    Ui.tap(this)
                    WifiAccounts.remove(this@WifiDetailActivity, original.key)
                    Thread { WifiSuggester.sync(this@WifiDetailActivity, force = true) }.start()
                    UiFeedback.toast("已删除")
                    showList()
                }
            }
            del.addView(Ui.title(this, "删除这套账号", 15f).apply {
                setTextColor(getColor(R.color.danger))
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                )
            })
            content.addView(del)
        }

        mount(content)
    }

    // ---------------- 小工具 ----------------

    private fun page(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(Ui.dp(this@WifiDetailActivity, Ui.PAD_H), Ui.topInset(this@WifiDetailActivity, 20f),
            Ui.dp(this@WifiDetailActivity, Ui.PAD_H), Ui.dp(this@WifiDetailActivity, 28f))
        setBackgroundColor(getColor(R.color.bg))
    }

    private fun mount(content: LinearLayout) {
        setContentView(ScrollView(this).apply {
            setBackgroundColor(getColor(R.color.bg))
            isVerticalScrollBarEnabled = false
            addView(Ui.wrapColumn(this@WifiDetailActivity, content))
        })
    }

    private class Field(val edit: EditText, val card: LinearLayout)

    private fun field(parent: LinearLayout, label: String, value: String, inputType: Int): Field {
        val card = Ui.card(this)
        card.addView(Ui.title(this, label, 12.5f).apply { setTextColor(getColor(R.color.text_muted)) })
        val et = EditText(this).apply {
            setText(value)
            this.inputType = inputType
            textSize = 15f
            setTextColor(getColor(R.color.text_primary))
            setHintTextColor(getColor(R.color.text_faint))
            setPadding(0, Ui.dp(this@WifiDetailActivity, 8f), 0, 0)
            background = null
            isSingleLine = true
        }
        card.addView(et)
        parent.addView(card)
        return Field(et, card)
    }

    private fun switchRow(
        title: String,
        desc: String,
        initial: Boolean,
        onChanged: (Boolean) -> Boolean
    ): LinearLayout {
        val row = Ui.rowH(this).apply {
            setPadding(Ui.dp(this@WifiDetailActivity, Ui.PAD_H), Ui.dp(this@WifiDetailActivity, Ui.PAD_V),
                Ui.dp(this@WifiDetailActivity, Ui.PAD_H), Ui.dp(this@WifiDetailActivity, Ui.PAD_V))
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, Ui.dp(this@WifiDetailActivity, 10f), 0)
        }
        texts.addView(Ui.title(this, title, 15f))
        texts.addView(Ui.title(this, desc, 12f).apply {
            setTextColor(getColor(R.color.text_muted))
            typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
            setPadding(0, Ui.dp(this@WifiDetailActivity, 3f), 0, 0)
        })
        row.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val toggle = Ui.toggle(this)
        toggle.setCheckedWithoutAnimation(initial)
        toggle.onCheckedChange = { checked ->
            if (!onChanged(checked)) toggle.setCheckedWithoutAnimation(!checked)
        }
        row.addView(toggle)
        return row
    }

    private fun refreshChips(chips: List<TextView>, values: List<String>, current: String) {
        chips.forEachIndexed { i, chip ->
            val on = values[i] == current
            chip.setTextColor(getColor(if (on) R.color.on_accent else R.color.text_secondary))
            chip.background = Ui.rounded(this, if (on) R.color.switch_on else R.color.surface_alt, 999f)
        }
    }
}
