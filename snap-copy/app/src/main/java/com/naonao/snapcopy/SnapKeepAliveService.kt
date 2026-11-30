package com.naonao.snapcopy

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder

/**
 * 前台保活服务：总开关打开就起来，关掉就停。
 * 本身不做事，只挂一个常驻通知，并通知无障碍服务加上/撤掉边缘悬浮层。
 * 边缘层和手势识别都在 SnapAccessibilityService 里。
 */
class SnapKeepAliveService : Service() {

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                "snapcopy",
                "SnapCopy",
                NotificationManager.IMPORTANCE_LOW
            )
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // v2：通知栏里加一个“截屏”按钮。边缘手柄关掉后，截屏就走这里、
        // 悬浮小图上的“截屏”、或 App 里的“立即截屏”。
        val shotIntent = PendingIntent.getBroadcast(
            this,
            0,
            Intent(SnapAccessibilityService.ACTION_SCREENSHOT_NOW)
                .setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, "snapcopy")
            .setContentTitle("SnapCopy 运行中")
            .setContentText("手柄向内滑截屏，长按出手柄菜单")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .addAction(android.R.drawable.ic_menu_camera, "截屏", shotIntent)
            .setOngoing(true)
            .build()
        startForeground(1, notification)
        SnapAccessibilityService.setOverlayEnabled(this, true)
        return START_STICKY
    }

    override fun onDestroy() {
        SnapAccessibilityService.setOverlayEnabled(this, false)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
