package com.clipdown.app.sync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.clipdown.app.ui.MainActivity

/**
 * 轻量级前台服务：在局域网同步开启期间保活 [SyncServer]，
 * 防止切后台或 Doze 模式中断监听套接字，并提供通知栏一键停止入口。
 */
class SyncForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundCompat()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()
        if (intent?.action == ACTION_STOP) {
            SyncManager.stopServer()
            stopForegroundCompat()
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopForegroundCompat()
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm?.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_SYNC,
                    "跨端局域网同步",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "保持手机与电脑扩展之间的局域网同步连接"
                    setShowBadge(false)
                }
            )
        }

        val notification = buildNotification()
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST
        } else {
            0
        }
        runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
        }
    }

    private fun stopForegroundCompat() {
        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            MainActivity.intent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, SyncForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val ip = SyncManager.localIp.value
        val port = SyncManager.port.value
        val contentText = if (!ip.isNullOrBlank()) {
            "局域网服务运行中：http://$ip:$port"
        } else {
            "局域网同步服务运行中（等待 Wi-Fi 连接）"
        }

        return NotificationCompat.Builder(this, CHANNEL_SYNC)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("ClipDown 跨端同步")
            .setContentText(contentText)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止服务", stopIntent)
            .build()
    }

    companion object {
        const val CHANNEL_SYNC = "clipdown_lan_sync"
        const val NOTIFICATION_ID = 9201
        const val ACTION_STOP = "com.clipdown.app.sync.ACTION_STOP"

        fun start(context: Context) {
            runCatching {
                val app = context.applicationContext
                ContextCompat.startForegroundService(app, Intent(app, SyncForegroundService::class.java))
            }
        }

        fun stop(context: Context) {
            runCatching {
                val app = context.applicationContext
                app.stopService(Intent(app, SyncForegroundService::class.java))
            }
        }
    }
}
