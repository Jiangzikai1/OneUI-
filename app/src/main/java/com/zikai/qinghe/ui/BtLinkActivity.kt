package com.zikai.qinghe.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.zikai.qinghe.R
import com.zikai.qinghe.core.FeatureManager
import com.zikai.qinghe.core.UiFeedback
import com.zikai.qinghe.features.btlink.BtLinkFeature
import com.zikai.qinghe.features.btlink.BtLinkStore

/**
 * 蓝牙联动配置，只有三项：选设备、看目标应用、保存。
 */
class BtLinkActivity : Activity() {

    private lateinit var tvDevice: TextView
    private lateinit var etPkg: EditText

    private var pickedMac: String = ""
    private var pickedName: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val cfg = BtLinkStore.load(this)
        pickedMac = cfg.mac
        pickedName = cfg.name

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(this@BtLinkActivity, 18f), Ui.dp(this@BtLinkActivity, 26f),
                Ui.dp(this@BtLinkActivity, 18f), Ui.dp(this@BtLinkActivity, 28f))
            setBackgroundColor(getColor(R.color.bg))
        }

        root.addView(Ui.title(this, "蓝牙联动", 22f))
        root.addView(Ui.body(this, "连上后关闭音效，断开后恢复").apply {
            setPadding(0, Ui.dp(this@BtLinkActivity, 4f), 0, 0)
        })

        // 设备选择
        val deviceRow = Ui.row(this).apply { setPadding(Ui.dp(this@BtLinkActivity, 14f),
            Ui.dp(this@BtLinkActivity, 16f), Ui.dp(this@BtLinkActivity, 14f),
            Ui.dp(this@BtLinkActivity, 16f)) }
        deviceRow.addView(Ui.title(this, "目标蓝牙设备", 14f))
        tvDevice = Ui.body(this, if (pickedMac.isBlank()) "未选择" else displayName())
        deviceRow.addView(tvDevice)
        deviceRow.setOnClickListener { pickDevice() }
        root.addView(deviceRow)

        // 目标应用
        val appRow = Ui.row(this).apply { setPadding(Ui.dp(this@BtLinkActivity, 14f),
            Ui.dp(this@BtLinkActivity, 16f), Ui.dp(this@BtLinkActivity, 14f),
            Ui.dp(this@BtLinkActivity, 16f)) }
        appRow.addView(Ui.title(this, "目标应用", 14f))
        etPkg = EditText(this).apply {
            setText(cfg.pkg)
            textSize = 13f
            setTextColor(getColor(R.color.text_secondary))
            setPadding(0, Ui.dp(this@BtLinkActivity, 6f), 0, 0)
            background = null
        }
        appRow.addView(etPkg)
        root.addView(appRow)

        val save = Ui.row(this).apply {
            setPadding(Ui.dp(this@BtLinkActivity, 14f), Ui.dp(this@BtLinkActivity, 15f),
                Ui.dp(this@BtLinkActivity, 14f), Ui.dp(this@BtLinkActivity, 15f))
            setOnClickListener { doSave() }
        }.also {
            it.addView(Ui.title(this, "保存", 14f).apply {
                setTextColor(getColor(R.color.switch_on))
                gravity = android.view.Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            })
        }
        root.addView(save)

        setContentView(root)
        ensureBtPermission()
    }

    override fun onResume() {
        super.onResume()
        UiFeedback.onResume()
    }

    override fun onPause() {
        UiFeedback.onPause()
        super.onPause()
    }

    private fun displayName(): String =
        pickedName.ifBlank { pickedMac }.let { if (pickedName.isBlank()) it else "$it (${pickedMac})" }

    private fun doSave() {
        val pkg = etPkg.text.toString().trim().ifBlank { BtLinkStore.DEFAULT_PKG }
        BtLinkStore.save(this, BtLinkStore.Config(pickedMac, pickedName, pkg, BtLinkStore.DEFAULT_ACTIVITY))
        // 开关开着就立刻重启服务，让新配置生效
        val f = FeatureManager.byId("bt_link")
        if (f != null && FeatureManager.isEnabled(f)) {
            com.zikai.qinghe.features.btlink.BtLinkService.stop(this)
            com.zikai.qinghe.features.btlink.BtLinkService.start(this)
        }
        UiFeedback.toast("已保存")
        finish()
    }

    private fun ensureBtPermission() {
        if (Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            runCatching {
                requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 201)
            }
        }
    }

    private fun pickDevice() {
        val adapter = BluetoothAdapter.getDefaultAdapter()
        if (adapter == null) {
            UiFeedback.toast("此设备不支持蓝牙")
            return
        }
        if (Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            UiFeedback.toast("请先允许蓝牙权限")
            ensureBtPermission()
            return
        }
        val bonded = runCatching { adapter.bondedDevices?.toList().orEmpty() }.getOrElse {
            UiFeedback.toast("读取蓝牙列表失败")
            emptyList()
        }
        if (bonded.isEmpty()) {
            UiFeedback.toast("没有已配对的设备")
            return
        }
        val names = bonded.map { "${it.name ?: "未知设备"}\n${it.address}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("选择设备")
            .setItems(names) { _, which ->
                val d: BluetoothDevice = bonded[which]
                pickedMac = d.address
                pickedName = d.name ?: ""
                tvDevice.text = displayName()
            }
            .setNegativeButton("取消", null)
            .show()
    }
}
