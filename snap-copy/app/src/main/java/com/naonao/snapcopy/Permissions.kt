package com.naonao.snapcopy

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * v2.0 权限直达：每个权限行都是可点的，点一下直接跳到对应的设置页，
 * 不再只弹 Toast 说“去开启”。
 *
 * - root：打开 KernelSU App（me.weishu.kernelsu / com.kernel.su 都试）
 * - 无障碍：系统无障碍设置页
 * - 悬浮窗：本 App 的悬浮窗授权页
 * - LSPosed：打开 LSPosed 管理器（org.lsposed.manager）
 * - 通知：本 App 的通知设置页
 */
object Permissions {

    fun isRoot(context: Context): Boolean = ScreenshotHelper.hasRoot()

    fun isAccessibilityEnabled(context: Context): Boolean {
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.contains("${context.packageName}/${SnapAccessibilityService::class.java.name}")
    }

    fun canDrawOverlays(context: Context): Boolean = Settings.canDrawOverlays(context)

    fun isLsposedInstalled(context: Context): Boolean =
        context.packageManager.getLaunchIntentForPackage("org.lsposed.manager") != null

    fun isKernelSuInstalled(context: Context): Boolean =
        context.packageManager.getLaunchIntentForPackage("me.weishu.kernelsu") != null ||
            context.packageManager.getLaunchIntentForPackage("com.kernel.su") != null

    fun areNotificationsEnabled(context: Context): Boolean {
        return try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.areNotificationsEnabled()
        } catch (_: Exception) {
            true
        }
    }

    /** 打开 KernelSU App，两个包名都试；都没装返回 false，调用方弹提示。 */
    fun openKernelSu(context: Context): Boolean {
        for (pkg in listOf("me.weishu.kernelsu", "com.kernel.su")) {
            val intent = context.packageManager.getLaunchIntentForPackage(pkg)
            if (intent != null) {
                try {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                    return true
                } catch (_: Exception) {
                }
            }
        }
        return false
    }

    fun openAccessibilitySettings(context: Context) {
        try {
            context.startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
        }
    }

    fun openOverlaySettings(context: Context) {
        try {
            context.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${context.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
        }
    }

    /** 打开 LSPosed 管理器；没装返回 false，调用方给文字指引。 */
    fun openLsposed(context: Context): Boolean {
        val intent = context.packageManager
            .getLaunchIntentForPackage("org.lsposed.manager")
        if (intent != null) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                return true
            } catch (_: Exception) {
            }
        }
        return false
    }

    fun openNotificationSettings(context: Context) {
        try {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                }
            } else {
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:${context.packageName}")
                }
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (_: Exception) {
        }
    }

    fun openAppDetails(context: Context) {
        try {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:${context.packageName}")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        } catch (_: Exception) {
        }
    }
}
