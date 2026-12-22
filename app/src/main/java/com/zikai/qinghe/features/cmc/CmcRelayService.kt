package com.zikai.qinghe.features.cmc

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import com.zikai.qinghe.R
import com.zikai.qinghe.core.FeatureManager
import com.zikai.qinghe.core.Logs
import com.zikai.qinghe.core.RootShell
import com.zikai.qinghe.features.wifi.NotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * 跨设备通话 relay 服务（对应模块 s24_cmc_push_route 的 service.sh）。
 *
 * 监听 127.0.0.1:55329/55330，把 Samsung Push 的连接转发到可用 broker IP:5229。
 * 规则与 relay 只在开关打开时存在，关闭/降级时自动清理。
 */
class CmcRelayService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val listeners = mutableListOf<ServerSocket>()
    private var pumpJobs = mutableListOf<Job>()
    private var lastTargets: List<String> = emptyList()

    override fun onCreate() {
        super.onCreate()
        NotificationHelper.ensureChannel(this)
        startForeground(
            NotificationHelper.NOTIFICATION_ID + 1,
            NotificationHelper.build(
                this, "跨设备通话路由", "正在监听 Samsung Push", R.drawable.ic_stat_call
            )
        )
        running = true
        scope.launch { loop() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val enabled = runCatching {
            FeatureManager.byId("cmc_route")?.let { FeatureManager.isEnabled(it) } ?: false
        }.getOrDefault(false)
        if (!enabled) {
            Logs.i("cmc", "开关未开启，服务自行退出")
            stopSelf()
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // 开关关掉后不留后台；开关开着时由用户主动划掉任务也不应静默中断转发
        if (!runCatching {
                FeatureManager.byId("cmc_route")?.let { FeatureManager.isEnabled(it) } ?: false
            }.getOrDefault(false)
        ) {
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        running = false
        cleanup()
        scope.cancel()
        state = "已停止，规则已清理"
        super.onDestroy()
    }

    private suspend fun loop() {
        while (scope.isActive) {
            if (!RootShell.isAvailable()) {
                state = "需要 root"
                cleanup()
                delay(30_000)
                continue
            }
            val uid = CmcOps.pushUid()
            val targets = CmcOps.upstreams()
            if (uid == null || targets.isEmpty()) {
                state = if (uid == null) "未找到 com.sec.spp.push" else "Push 未记录 broker 地址"
                cleanup()
                delay(15_000)
                continue
            }
            if (targets != lastTargets) {
                cleanup()
                if (startRelay(targets) && CmcOps.applyRules(uid, targets)) {
                    lastTargets = targets
                    state = "relay 活动 → ${targets.size} 个 broker"
                    Logs.i("cmc", "relay 已就绪：$targets")
                } else {
                    cleanup()
                    state = "启动失败（iptables 或端口占用）"
                }
            }
            delay(10_000)
        }
    }

    private fun startRelay(targets: List<String>): Boolean {
        return runCatching {
            targets.take(2).forEachIndexed { index, ip ->
                val port = CmcOps.PORT_FIRST + index
                val server = ServerSocket(port, 8, InetAddress.getByName("127.0.0.1"))
                listeners += server
                pumpJobs += scope.launch(Dispatchers.IO) { acceptLoop(server, ip) }
            }
            true
        }.getOrElse {
            Logs.e("cmc", "relay 启动失败: ${it.message}")
            false
        }
    }

    private fun acceptLoop(server: ServerSocket, upstreamIp: String) {
        while (!server.isClosed) {
            val client = runCatching { server.accept() }.getOrNull() ?: break
            scope.launch(Dispatchers.IO) { pump(client, upstreamIp) }
        }
    }

    private fun pump(client: Socket, upstreamIp: String) {
        var upstream: Socket? = null
        try {
            upstream = Socket().apply {
                connect(java.net.InetSocketAddress(upstreamIp, CmcOps.BROKER_PORT), 12_000)
            }
            val up = upstream
            scope.launch(Dispatchers.IO) { transfer(client.getInputStream(), up.getOutputStream()) }
            transfer(up.getInputStream(), client.getOutputStream())
        } catch (e: Exception) {
            Logs.w("cmc", "转发失败: ${e.message}")
        } finally {
            runCatching { upstream?.close() }
            runCatching { client.close() }
        }
    }

    private fun transfer(input: InputStream, output: java.io.OutputStream) {
        try {
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                output.write(buf, 0, n)
                output.flush()
            }
        } catch (_: Exception) {
        } finally {
            runCatching { output.close() }
        }
    }

    private fun cleanup() {
        listeners.forEach { runCatching { it.close() } }
        listeners.clear()
        pumpJobs.forEach { it.cancel() }
        pumpJobs.clear()
        if (lastTargets.isNotEmpty()) {
            CmcOps.clearRules()
            lastTargets = emptyList()
        }
    }

    companion object {
        @Volatile
        var running: Boolean = false

        @Volatile
        var state: String = "未启动"

        fun start(ctx: Context) {
            val intent = Intent(ctx, CmcRelayService::class.java)
            runCatching { ctx.startForegroundService(intent) }
                .onFailure { Logs.e("cmc", "启动失败: ${it.message}") }
        }

        fun stop(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, CmcRelayService::class.java)) }
        }
    }
}
