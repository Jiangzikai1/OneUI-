package com.zikai.qinghe.features.eq

import android.app.Service
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.zikai.qinghe.core.FeatureManager
import com.zikai.qinghe.core.Logs
import com.zikai.qinghe.core.UiFeedback
import com.zikai.qinghe.features.wifi.NotificationHelper

/**
 * 扬声器均衡器的常驻服务。
 *
 * 必须常驻的原因：AudioEffect 绑在进程上，进程一死效果就没了。
 * 所以这个功能 needsBackground = true —— 开关一关服务立刻停、效果立刻还原。
 *
 * 蓝牙策略：连上 A2DP 就 release，断开再挂回来。是彻底摘掉，不是把增益清零，
 * 这样耳机 / 车机走的就是纯原厂链路。
 */
class SpeakerEqService : Service() {

    private lateinit var engine: EqEngine
    private var receiver: BroadcastReceiver? = null

    override fun onCreate() {
        super.onCreate()
        engine = EqEngine()
        NotificationHelper.ensureChannel(this)
        startForeground(
            NotificationHelper.NOTIFICATION_ID + 3,
            NotificationHelper.build(this, "扬声器均衡", "运行中")
        )
        running = true
        listenBluetooth()
        applyNow(notify = false)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val enabled = runCatching {
            FeatureManager.byId(FEATURE_ID)?.let { FeatureManager.isEnabled(it) } ?: false
        }.getOrDefault(false)
        if (!enabled) {
            stopSelf()
            return START_NOT_STICKY
        }
        // 详情页调速后会再 start 一次，这里就地更新参数
        applyNow(notify = intent?.getBooleanExtra(EXTRA_SILENT, true) != true)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        receiver?.let { runCatching { unregisterReceiver(it) } }
        receiver = null
        runCatching { engine.release() }
        Logs.i("eq", "服务停止，均衡已还原")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun applyNow(notify: Boolean) {
        val profile = EqStore.load(this)
        if (btConnected()) {
            engine.release()
            state = "蓝牙已连接 · 原厂"
            return
        }
        val ok = engine.set(profile)
        state = when {
            !ok -> "挂载失败" + (engine.error.takeIf { it.isNotBlank() }?.let { "：${it.take(24)}" } ?: "")
            !profile.effective -> profile.describe()
            else -> "${engine.mode} · ${profile.describe()}"
        }
        if (notify) UiFeedback.toast(if (ok) profile.describe() else "均衡挂载失败")
        Logs.i("eq", "应用均衡 ${profile.describe()} -> $state")
    }

    private fun btConnected(): Boolean {
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return false
        return runCatching {
            adapter.getProfileConnectionState(BluetoothProfile.A2DP) == BluetoothProfile.STATE_CONNECTED
        }.getOrDefault(false)
    }

    private fun listenBluetooth() {
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED) return
                val st = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                if (st != BluetoothProfile.STATE_CONNECTED && st != BluetoothProfile.STATE_DISCONNECTED) return
                applyNow(notify = true)
            }
        }
        runCatching {
            ContextCompat.registerReceiver(
                this, r,
                IntentFilter(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }.onSuccess { receiver = r }
            .onFailure { Logs.e("eq", "注册蓝牙广播失败: ${it.message}") }
    }

    companion object {

        const val FEATURE_ID = "speaker_eq"
        private const val EXTRA_SILENT = "silent"

        @Volatile
        var running: Boolean = false
            private set

        @Volatile
        var state: String = "未启动"
            private set

        fun start(ctx: Context) {
            runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, SpeakerEqService::class.java)) }
        }

        fun stop(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, SpeakerEqService::class.java)) }
        }

        /** 参数改了：让服务就地更新（静默，不弹提示） */
        fun refresh(ctx: Context) {
            if (!running) return
            runCatching {
                val i = Intent(ctx, SpeakerEqService::class.java).putExtra(EXTRA_SILENT, true)
                ContextCompat.startForegroundService(ctx, i)
            }
        }
    }
}
