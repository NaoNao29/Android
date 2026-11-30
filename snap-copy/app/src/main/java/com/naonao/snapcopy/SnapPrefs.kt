package com.naonao.snapcopy

import android.content.Context
import android.content.SharedPreferences
import java.io.File

/**
 * 全部设置都存在 SharedPreferences 里，触发时每次现读现用，
 * 所以改设置立即生效，不用重启 App、不用重启手机。
 */
object SnapPrefs {
    const val FILE = "snapcopy_prefs"
    const val CURSOR_FILE = "cursor_prefs"

    const val KEY_MASTER = "master_enabled"
    const val KEY_REGION_MODE = "region_mode" // ask | full_crop | draw_rect
    const val KEY_EDGE_SIDE = "edge_side" // left | right | both
    const val KEY_EDGE_WIDTH_DP = "edge_width_dp"
    const val KEY_THRESHOLD = "gesture_threshold"
    const val KEY_LONG_PRESS_MS = "long_press_ms"
    const val KEY_CURSOR_ENABLED = "cursor_enabled"
    const val KEY_CURSOR_DURATION_MS = "cursor_duration_ms"

    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun cursorPrefs(context: Context): SharedPreferences =
        context.getSharedPreferences(CURSOR_FILE, Context.MODE_PRIVATE)

    fun isMasterEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_MASTER, false)

    fun setMasterEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_MASTER, value).apply()
    }

    fun regionMode(context: Context): String =
        prefs(context).getString(KEY_REGION_MODE, "ask") ?: "ask"

    fun setRegionMode(context: Context, value: String) {
        prefs(context).edit().putString(KEY_REGION_MODE, value).apply()
    }

    fun edgeSide(context: Context): String =
        prefs(context).getString(KEY_EDGE_SIDE, "both") ?: "both"

    fun setEdgeSide(context: Context, value: String) {
        prefs(context).edit().putString(KEY_EDGE_SIDE, value).apply()
    }

    fun edgeWidthDp(context: Context): Int =
        prefs(context).getInt(KEY_EDGE_WIDTH_DP, 24)

    fun setEdgeWidthDp(context: Context, value: Int) {
        prefs(context).edit().putInt(KEY_EDGE_WIDTH_DP, value.coerceIn(12, 48)).apply()
    }

    fun gestureThreshold(context: Context): Float =
        prefs(context).getFloat(KEY_THRESHOLD, 2.0f)

    fun setGestureThreshold(context: Context, value: Float) {
        prefs(context).edit().putFloat(KEY_THRESHOLD, value.coerceIn(1.0f, 5.0f)).apply()
    }

    fun longPressMs(context: Context): Int =
        prefs(context).getInt(KEY_LONG_PRESS_MS, 400)

    fun setLongPressMs(context: Context, value: Int) {
        prefs(context).edit().putInt(KEY_LONG_PRESS_MS, value.coerceIn(200, 800)).apply()
    }

    fun isCursorEnabled(context: Context): Boolean =
        cursorPrefs(context).getBoolean(KEY_CURSOR_ENABLED, false)

    fun setCursorEnabled(context: Context, value: Boolean) {
        cursorPrefs(context).edit().putBoolean(KEY_CURSOR_ENABLED, value).apply()
        makeCursorPrefsWorldReadable(context)
    }

    fun cursorDurationMs(context: Context): Int =
        cursorPrefs(context).getInt(KEY_CURSOR_DURATION_MS, 120)

    fun setCursorDurationMs(context: Context, value: Int) {
        cursorPrefs(context).edit().putInt(KEY_CURSOR_DURATION_MS, value.coerceIn(60, 250)).apply()
        makeCursorPrefsWorldReadable(context)
    }

    /**
     * LSPosed 模块跑在别的 App 进程里，读本 App 的 cursor_prefs 需要文件全局可读。
     * Android 7+ 之后 MODE_WORLD_READABLE 会直接抛异常，所以用 root 改权限：
     * shared_prefs 目录 755、cursor_prefs.xml 644。设备已 root，这是常规做法。
     * 改失败也不影响截屏主功能，只影响光标模块读配置。
     */
    fun makeCursorPrefsWorldReadable(context: Context) {
        try {
            val dir = File(context.applicationInfo.dataDir, "shared_prefs")
            val file = File(dir, "$CURSOR_FILE.xml")
            if (!file.exists()) {
                cursorPrefs(context).edit().putBoolean(KEY_CURSOR_ENABLED, false).apply()
            }
            val proc = Runtime.getRuntime().exec(
                arrayOf(
                    "su", "-c",
                    "chmod 755 ${context.applicationInfo.dataDir} $dir; chmod 644 $file"
                )
            )
            proc.waitFor()
        } catch (_: Exception) {
            // 忽略：无 root 时光标模块读不到配置，默认不生效而已
        }
    }
}
