package com.zikai.qinghe.features.eq

import android.app.Service
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothProfile
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.zikai.qinghe.R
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
    private var deviceCallback: AudioDeviceCallback? = null

    override fun onCreate() {
        super.onCreate()
        engine = EqEngine()
        NotificationHelper.ensureChannel(this)
        startForeground(
            NotificationHelper.NOTIFICATION_ID + 3,
            NotificationHelper.build(this, "扬声器均衡", "运行中", R.drawable.ic_stat_eq)
        )
        running = true
        listenAudioRoute()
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
        deviceCallback?.let {
            runCatching { (getSystemService(AudioManager::class.java)).unregisterAudioDeviceCallback(it) }
        }
        deviceCallback = null
        runCatching { engine.release() }
        Logs.i("eq", "服务停止，均衡已还原")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun applyNow(notify: Boolean) {
        val profile = EqStore.load(this)
        val ext = externalRouteType()
        if (ext != null) {
            engine.release()
            state = "$ext · 原厂"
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

    /**
     * 当前声音是否走了"外部输出"（蓝牙 / BLE / 音频分享 / 有线 / USB）。
     *
     * 之前用 `BluetoothAdapter.getProfileConnectionState(A2DP)`：Android 12+ 需要
     * BLUETOOTH_CONNECT 权限，没授权时抛 SecurityException 被吞掉 → 永远 false
     * → 蓝牙连着也照样挂均衡器。
     *
     * 现在读 AudioManager 的输出设备列表（**零权限**），并把类型列全：
     * A2DP、BLE 耳机/音箱、BLE 广播（手机把耳机"分享"给平板走的就是这类）、
     * SCO、助听器、有线、USB、REMOTE_SUBMIX。哪一个命中都算外部输出。
     */
    private fun externalRouteType(): String? {
        val am = getSystemService(AudioManager::class.java) ?: return null
        val hit = runCatching {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { d ->
                d.type in EXTERNAL_TYPES
            }
        }.getOrNull()
        if (hit != null) return typeName(hit.type)

        // 有些机型（尤其音频分享场景）设备列表里看不到，只能靠这两个老接口兜底
        val legacy = runCatching {
            if (am.isBluetoothA2dpOn) "A2DP" else if (am.isBluetoothScoOn) "SCO" else null
        }.getOrNull()
        return legacy
    }

    private fun typeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "蓝牙音频"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "蓝牙通话"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "BLE 耳机"
        AudioDeviceInfo.TYPE_BLE_SPEAKER -> "BLE 音箱"
        AudioDeviceInfo.TYPE_HEARING_AID -> "助听器"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "有线耳机"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "有线耳麦"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB 耳机"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB 音频"
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "音频分享"
        AudioDeviceInfo.TYPE_DOCK -> "底座"
        33 -> "BLE 广播"   // TYPE_BLE_BROADCAST（API 33）
        else -> "外部输出($type)"
    }

    private val EXTERNAL_TYPES: Set<Int> = buildSet {
        add(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        add(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        add(AudioDeviceInfo.TYPE_BLE_HEADSET)
        add(AudioDeviceInfo.TYPE_BLE_SPEAKER)
        add(AudioDeviceInfo.TYPE_HEARING_AID)
        add(AudioDeviceInfo.TYPE_WIRED_HEADPHONES)
        add(AudioDeviceInfo.TYPE_WIRED_HEADSET)
        add(AudioDeviceInfo.TYPE_USB_HEADSET)
        add(AudioDeviceInfo.TYPE_USB_DEVICE)
        add(AudioDeviceInfo.TYPE_REMOTE_SUBMIX)
        add(AudioDeviceInfo.TYPE_DOCK)
        add(33) // TYPE_BLE_BROADCAST
    }

    /** 音频路由变化（插拔耳机、连上/断开蓝牙）立刻重新判定，不依赖蓝牙广播权限 */
    private fun listenAudioRoute() {
        val am = getSystemService(AudioManager::class.java) ?: return
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                applyNow(notify = false)
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                applyNow(notify = false)
            }
        }
        runCatching { am.registerAudioDeviceCallback(cb, null) }
            .onSuccess { deviceCallback = cb }
            .onFailure { Logs.w("eq", "注册音频路由回调失败: ${it.message}") }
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
