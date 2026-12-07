package com.zikai.qinghe.ui

import android.os.Bundle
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

/**
 * WiFi 账号管理：一个 SSID 一套账号，公司、宿舍各存一份，走到哪套自动用哪套。
 *
 * 单个页面两种形态（列表 / 编辑），不额外开 Activity —— 状态就一个对象，切起来简单。
 */
class WifiDetailActivity : BaseActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showList()
    }

    override fun onResume() {
        super.onResume()
        UiFeedback.onResume()
    }

    override fun onPause() {
        UiFeedback.onPause()
        super.onPause()
    }

    // ---------------- 列表 ----------------

    private fun showList() {
        val content = page()
        content.addView(Ui.title(this, "WiFi 账号", 24f).apply {
            typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD)
        })
        content.addView(Ui.title(this, "按 SSID 保存，公司/宿舍走到哪用哪套", 13f).apply {
            setTextColor(getColor(R.color.text_muted))
            typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
            setPadding(0, Ui.dp(this@WifiDetailActivity, 8f), 0, 0)
        })
        content.addView(Ui.spacer(this, 16f))

        val ssid = NetUtil.ssid(this)
        val accounts = WifiAccounts.loadAll(this)

        // 当前网络：一键把现在连着的这个网络加进来
        if (!ssid.isNullOrBlank()) {
            val card = Ui.card(this)
            card.orientation = LinearLayout.HORIZONTAL
            card.gravity = Gravity.CENTER_VERTICAL
            card.addView(
                Ui.iconCircle(
                    ctx = this, iconRes = R.drawable.ic_f_wifi,
                    bgRes = R.color.switch_on, tintRes = R.color.on_accent
                )
            )
            val texts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(Ui.dp(this@WifiDetailActivity, 14f), 0, 0, 0)
            }
            texts.addView(Ui.title(this, ssid, 16f))
            val saved = accounts.any { it.key == ssid.trim().lowercase() }
            texts.addView(Ui.title(this, if (saved) "已保存 · 点击编辑" else "当前已连接 · 点击添加", 12.5f).apply {
                setTextColor(getColor(R.color.text_muted))
                typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
                setPadding(0, Ui.dp(this@WifiDetailActivity, 4f), 0, 0)
            })
            card.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            card.setOnClickListener {
                Ui.tap(card)
                val exist = accounts.firstOrNull { it.key == ssid.trim().lowercase() }
                showEditor(exist ?: WifiAccount(ssid = ssid, security = "open"), existing = exist != null)
            }
            content.addView(card)
        }

        if (accounts.isEmpty()) {
            content.addView(Ui.title(this, "还没有保存任何网络", 13f).apply {
                setTextColor(getColor(R.color.text_muted))
                gravity = Gravity.CENTER
                setPadding(0, Ui.dp(this@WifiDetailActivity, 34f), 0, 0)
            })
        } else {
            accounts.forEach { content.addView(accountRow(it)) }
        }

        mount(content)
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

        if (account.autoConnect) card.addView(Ui.chip(this, "自动连", R.color.switch_on))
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
        content.addView(Ui.title(this, if (original.ssid.isBlank()) "新增网络" else "编辑网络", 24f).apply {
            typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD)
        })
        content.addView(Ui.spacer(this, 16f))

        val fSsid = field(content, "SSID（网络名）", original.ssid, InputType.TYPE_CLASS_TEXT)
        val fLogin = field(content, "账号", original.login, InputType.TYPE_CLASS_TEXT)
        val fPwd = field(content, "密码", original.password,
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

        var autoConnect = original.autoConnect
        content.addView(switchRow("自动连接", "不在线时主动连这个网络（需 root）", autoConnect) { on ->
            if (on && !RootShell.isAvailable()) {
                UiFeedback.toast("需要 root 才能主动连网")
                false
            } else {
                autoConnect = on
                true
            }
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
                    autoConnect = autoConnect
                )
                // 改了 SSID 先把旧的那条删掉，避免留下空壳
                if (original.ssid.isNotBlank() && original.key != next.key) {
                    WifiAccounts.remove(this@WifiDetailActivity, original.key)
                }
                WifiAccounts.upsert(this@WifiDetailActivity, next)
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
        setPadding(Ui.dp(this@WifiDetailActivity, 18f), Ui.topInset(this@WifiDetailActivity, 26f),
            Ui.dp(this@WifiDetailActivity, 18f), Ui.dp(this@WifiDetailActivity, 28f))
        setBackgroundColor(getColor(R.color.bg))
    }

    private fun mount(content: LinearLayout) {
        setContentView(ScrollView(this).apply {
            setBackgroundColor(getColor(R.color.bg))
            isVerticalScrollBarEnabled = false
            addView(content)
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
            setPadding(Ui.dp(this@WifiDetailActivity, 18f), Ui.dp(this@WifiDetailActivity, 14f),
                Ui.dp(this@WifiDetailActivity, 18f), Ui.dp(this@WifiDetailActivity, 14f))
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
