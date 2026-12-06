package com.zikai.qinghe.ui

import android.app.Activity
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.zikai.qinghe.R
import com.zikai.qinghe.core.FeatureManager
import com.zikai.qinghe.core.Logs
import com.zikai.qinghe.features.wifi.NetUtil
import com.zikai.qinghe.features.wifi.PortalClient
import com.zikai.qinghe.features.wifi.PortalClient.Result
import com.zikai.qinghe.features.wifi.ProfileStore
import com.zikai.qinghe.features.wifi.WifiAutoLoginService
import com.zikai.qinghe.features.wifi.WifiProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class WifiDetailActivity : Activity() {

    private lateinit var tvCurrent: TextView
    private lateinit var etSsid: EditText
    private lateinit var cbAny: CheckBox
    private lateinit var etUser: EditText
    private lateinit var etPass: EditText
    private lateinit var cbRemember: CheckBox
    private lateinit var swEnable: Switch
    private lateinit var btnSave: Button
    private lateinit var btnTest: Button
    private lateinit var btnLogout: Button
    private lateinit var tvResult: TextView

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ui = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_wifi)

        tvCurrent = findViewById(R.id.tvCurrent)
        etSsid = findViewById(R.id.etSsid)
        cbAny = findViewById(R.id.cbAny)
        etUser = findViewById(R.id.etUser)
        etPass = findViewById(R.id.etPass)
        cbRemember = findViewById(R.id.cbRemember)
        swEnable = findViewById(R.id.swEnable)
        btnSave = findViewById(R.id.btnSave)
        btnTest = findViewById(R.id.btnTest)
        btnLogout = findViewById(R.id.btnLogout)
        tvResult = findViewById(R.id.tvResult)

        bindFeatureSwitch()
        loadProfile()
        loadCurrentSsid()

        btnSave.setOnClickListener {
            if (saveProfile(notify = true)) {
                tvResult.text = "配置已保存。若开启自动登录，连上该 WiFi 后会自动尝试。"
                render()
            }
        }
        btnTest.setOnClickListener { runLogin() }
        btnLogout.setOnClickListener { runLogout() }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun bindFeatureSwitch() {
        val feature = FeatureManager.byId(WIFI_FEATURE_ID) ?: return
        swEnable.isChecked = FeatureManager.isEnabled(feature)
        swEnable.setOnCheckedChangeListener { _, checked ->
            FeatureManager.setEnabled(feature, checked)
            render()
        }
    }

    private fun loadProfile() {
        val p = ProfileStore.load(this) ?: return
        etSsid.setText(p.ssid)
        cbAny.isChecked = p.matchAny
        etUser.setText(p.login)
        etPass.setText(p.password)
        cbRemember.isChecked = p.remember
    }

    private fun loadCurrentSsid() {
        Thread {
            val ssid = NetUtil.ssid(this)
            ui.post {
                tvCurrent.text = "当前 WiFi：${ssid ?: "SSID 读不到（不影响“匹配任意”模式）"}"
                if (etSsid.text.isBlank() && ssid != null) etSsid.setText(ssid)
            }
        }.start()
    }

    private fun saveProfile(notify: Boolean): Boolean {
        val login = etUser.text.toString().trim()
        val pass = etPass.text.toString()
        if (login.isBlank()) {
            toast("请填写账号")
            return false
        }
        if (pass.isBlank()) {
            toast("请填写密码")
            return false
        }
        val any = cbAny.isChecked
        val ssid = etSsid.text.toString().trim()
        if (!any && ssid.isBlank()) {
            toast("请填写 WiFi 名称，或勾选“匹配任意”")
            return false
        }
        ProfileStore.save(
            this,
            WifiProfile(
                ssid = if (any) "" else ssid,
                matchAny = any,
                login = login,
                password = pass,
                remember = cbRemember.isChecked
            )
        )
        if (notify) toast("已保存")
        return true
    }

    private fun runLogin() {
        if (!saveProfile(notify = false)) return
        val cm = getSystemService(ConnectivityManager::class.java)
        tvResult.text = "正在探测门户并尝试登录…"
        btnTest.isEnabled = false
        scope.launch {
            val net = NetUtil.wifiNetwork(cm)
            val result = PortalClient(applicationContext).login(net)
            ui.post {
                btnTest.isEnabled = true
                tvResult.text = format(result)
                render()
            }
        }
    }

    private fun runLogout() {
        val cm = getSystemService(ConnectivityManager::class.java)
        tvResult.text = "正在请求门户登出…"
        btnLogout.isEnabled = false
        scope.launch {
            val net = NetUtil.wifiNetwork(cm)
            val result = PortalClient(applicationContext).logout(net)
            ui.post {
                btnLogout.isEnabled = true
                tvResult.text = format(result)
            }
        }
    }

    private fun format(r: Result): String = buildString {
        append(if (r.ok) "✅ 成功" else "❌ 失败")
        append(" · ")
        append(r.message)
        if (r.detail.isNotBlank()) {
            append("\n\n——— 过程 ———\n")
            append(r.detail.trim())
        }
    }

    private fun render() {
        val feature = FeatureManager.byId(WIFI_FEATURE_ID)
        if (feature != null) {
            val text = feature.liveStatus(FeatureManager.context())
            if (text.isNotBlank()) {
                tvCurrent.text = "当前 WiFi：${NetUtil.ssid(this) ?: "未知"}\n服务：$text"
            }
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    companion object {
        private const val WIFI_FEATURE_ID = "wifi_autologin"
    }
}
