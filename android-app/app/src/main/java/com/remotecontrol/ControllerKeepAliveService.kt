package com.remotecontrol

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder

/**
 * 控制端连接保持服务。
 *
 * 只要还在控制远程设备就挂一条常驻通知，让应用切到后台后不被系统冻结或回收，
 * 否则后台几十秒后 WebSocket 停止心跳，中继服务器会判定连接已死并断开。
 */
class ControllerKeepAliveService : Service() {

    companion object {
        private const val CHANNEL_ID = "remote_control_keepalive"
        private const val NOTIFICATION_ID = 1001
        private const val EXTRA_SERVER_URL = "serverUrl"
        private const val EXTRA_DEVICE_NAME = "deviceName"

        fun start(context: Context, serverUrl: String, deviceName: String) {
            val intent = Intent(context, ControllerKeepAliveService::class.java).apply {
                putExtra(EXTRA_SERVER_URL, serverUrl)
                putExtra(EXTRA_DEVICE_NAME, deviceName)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ControllerKeepAliveService::class.java))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val deviceName = intent?.getStringExtra(EXTRA_DEVICE_NAME).orEmpty()
        val serverUrl = intent?.getStringExtra(EXTRA_SERVER_URL).orEmpty()
        startForeground(NOTIFICATION_ID, buildNotification(deviceName, serverUrl))
        return START_STICKY
    }

    private fun buildNotification(deviceName: String, serverUrl: String): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "远程控制连接",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "保持远程控制连接，切到后台也不会断开"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)

        val openIntent = Intent(this, ControllerActivity::class.java).apply {
            putExtra(ControllerActivity.EXTRA_SERVER_URL, serverUrl)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (deviceName.isNotEmpty()) "正在控制 $deviceName" else "远程控制进行中"
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText("连接保持中，切到其他应用也不会断开")
            .setSmallIcon(R.drawable.ic_launcher)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .build()
    }
}
