package com.naonao.snapcopy

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 开机后只恢复总开关的状态（把前台服务拉起来），不强制重启、不自动改任何设置。 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        // v4.0：开机就重写一份光标配置到 /data/local/tmp，免得 hook 读不到。
        SnapPrefs.writeCursorJson(context)
        if (!SnapPrefs.isMasterEnabled(context)) return
        try {
            context.startForegroundService(Intent(context, SnapKeepAliveService::class.java))
        } catch (_: Exception) {
            // 开机时系统可能暂时不让拉前台服务，等用户进 App 再拉也行
        }
    }
}
