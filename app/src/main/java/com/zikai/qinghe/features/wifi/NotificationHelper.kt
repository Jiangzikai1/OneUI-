package com.zikai.qinghe.features.wifi

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.zikai.qinghe.R
import com.zikai.qinghe.ui.MainActivity

/**
 * 前台服务的通知。
 *
 * 前台服务的通知是系统强制的，删不掉（删了就起不了服务）。所以这里做到「尽量无感」：
 *  - IMPORTANCE_MIN：不响、不振动、不弹窗、不点亮屏幕；
 *  - 静默 + 无徽标 + 无时间；
 *  - 内容固定为一行「运行中」，不再随登录成功/失败频繁改写。
 *
 * 需要告知用户的事件（登录成功、被顶号）改用 Toast，且只在应用前台时弹。
 *
 * 状态栏小图标按功能类型区分（iconRes）：WiFi 扇形 / 闪电 / 听筒 / 均衡器 / 盾牌 / 蓝牙，
 * 通知栏里一眼就能看出是哪一项功能在运行。频道沿用同一个（用户关掉「后台运行」即可整体静默）。
 */
object NotificationHelper {

    const val CHANNEL_ID = "wifi_portal_login"
    const val NOTIFICATION_ID = 1101

    fun ensureChannel(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "后台运行",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = null
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
                enableLights(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    fun build(
        ctx: Context,
        title: String,
        text: String,
        iconRes: Int = R.drawable.ic_stat_wifi
    ): Notification {
        val pi = PendingIntent.getActivity(
            ctx,
            0,
            Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(iconRes)
            .setContentTitle(title)
            .setContentText(text)
            // 不用 setOngoing(true)：那样在 Android 13+ 会让用户划不掉（NO_CLEAR），
            // 而前台服务通知是系统强制的 —— 想让它彻底消失只有两条路：
            //   1) 用户把它划掉（这里放开权限）
            //   2) 用户把这个频道关掉（channelSettings() 一键直达）
            .setOngoing(false)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(pi)
            .build()
    }

    /**
     * 直达本应用的通知频道设置。用户在这里把「后台运行」关掉后，
     * 前台服务照常运行，但通知栏彻底不再出现 —— 这是唯一合法的"无通知"路径。
     */
    fun channelSettings(ctx: Context): Intent =
        Intent(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, ctx.packageName)
            .putExtra(android.provider.Settings.EXTRA_CHANNEL_ID, CHANNEL_ID)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun update(
        ctx: Context,
        title: String,
        text: String,
        iconRes: Int = R.drawable.ic_stat_wifi
    ) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.notify(NOTIFICATION_ID, build(ctx, title, text, iconRes)) }
    }
}
