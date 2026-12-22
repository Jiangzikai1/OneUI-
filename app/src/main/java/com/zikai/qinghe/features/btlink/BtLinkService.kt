package com.zikai.qinghe.features.btlink

import android.app.Service
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.zikai.qinghe.R
import com.zikai.qinghe.core.FeatureManager
import com.zikai.qinghe.core.Logs
import com.zikai.qinghe.core.RootShell
import com.zikai.qinghe.core.UiFeedback
import com.zikai.qinghe.features.wifi.NotificationHelper

/**
 * 监听蓝牙音频连接状态，按指定设备切换目标应用。
 *
 * 为什么是 force-stop / am start：HXaudio 只暴露了 MainActivity 和一个 Quick Settings Tile，
 * 没有任何 exported receiver 或 service 让外部触发它的开关，所以只能用最直接的办法
 * —— 连上就整进程停掉（音效随之消失），断开就把它拉起来（音效恢复）。
 */
class BtLinkService : Service() {

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED) return
            val device: BluetoothDevice? = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
            handle(device?.address.orEmpty(), device?.name.orEmpty(), state)
        }
    }

    @Volatile
    private var lastState: String = "等待蓝牙事件"

    override fun onCreate() {
        super.onCreate()
        NotificationHelper.ensureChannel(this)
        startForeground(
            NotificationHelper.NOTIFICATION_ID + 5,
            NotificationHelper.build(this, "蓝牙联动", "运行中", R.drawable.ic_stat_bt)
        )
        running = true
        runCatching {
            ContextCompat.registerReceiver(
                this,
                receiver,
                IntentFilter(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }.onFailure { Logs.e("btlink", "注册蓝牙广播失败: ${it.message}") }

        // 启动时先按当前状态对齐一次（可能开机时耳机就已经连着）
        runCatching { syncNow() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val enabled = runCatching {
            FeatureManager.byId("bt_link")?.let { FeatureManager.isEnabled(it) } ?: false
        }.getOrDefault(false)
        if (!enabled) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        runCatching { unregisterReceiver(receiver) }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun handle(mac: String, name: String, state: Int) {
        val cfg = BtLinkStore.load(this)
        if (!cfg.ready) {
            lastState = "未选择设备"
            return
        }
        if (!mac.equals(cfg.mac, ignoreCase = true)) return

        when (state) {
            BluetoothProfile.STATE_CONNECTED -> {
                lastState = "已连接 $name，已关闭音效"
                Logs.i("btlink", "目标设备已连接，停止 ${cfg.pkg}")
                stopTarget(cfg.pkg)
                UiFeedback.toast("已连接 ${name.ifBlank { "蓝牙设备" }}，音效已关闭")
            }

            BluetoothProfile.STATE_DISCONNECTED -> {
                lastState = "已断开，已恢复音效"
                Logs.i("btlink", "目标设备已断开，启动 ${cfg.activity}")
                startTarget(cfg.activity)
                UiFeedback.toast("蓝牙已断开，音效已恢复")
            }
        }
    }

    /** 对齐当前实际状态：已连着就关，没连就开 */
    private fun syncNow() {
        val cfg = BtLinkStore.load(this)
        if (!cfg.ready) {
            lastState = "未选择设备"
            return
        }
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return
        val connected = runCatching {
            adapter.getProfileConnectionState(BluetoothProfile.A2DP) == BluetoothProfile.STATE_CONNECTED
        }.getOrDefault(false)
        val bonded = runCatching {
            adapter.bondedDevices?.firstOrNull { it.address.equals(cfg.mac, ignoreCase = true) }
        }.getOrNull()

        if (connected && bonded != null) {
            stopTarget(cfg.pkg)
            lastState = "已连接 ${cfg.name}，音效已关闭"
        } else {
            startTarget(cfg.activity)
            lastState = "未连接，音效已开启"
        }
    }

    private fun stopTarget(pkg: String) {
        if (pkg.isBlank()) return
        RootShell.exec("am force-stop $pkg")
    }

    private fun startTarget(activity: String) {
        if (activity.isBlank()) return
        RootShell.exec("am start -n $activity --activity-no-animation")
    }

    companion object {
        @Volatile
        var running: Boolean = false

        @Volatile
        var state: String = "未启动"

        fun start(ctx: Context) {
            runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, BtLinkService::class.java)) }
        }

        fun stop(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, BtLinkService::class.java)) }
        }
    }
}
