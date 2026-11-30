package com.naonao.snapcopy

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import java.io.File

/**
 * 全部设置都存在 SharedPreferences 里，触发时每次现读现用，
 * 所以改设置立即生效，不用重启 App、不用重启手机。
 *
 * v2.0 改动：
 * - 手势阈值改成 0.50–0.95（默认 0.75），对应新 $1 识别器的 0~1 分数。
 * - 光标配置不再只靠 XSharedPreferences：每次改开关/速度都同时写一份
 *   JSON 到 App 外部文件目录和 /data/local/tmp（su chmod 644），
 *   CursorHook 优先读 JSON，读不到才回退 XSharedPreferences，
 *   什么都读不到就默认开启 120ms，模块再也不会悄悄不生效。
 */
object SnapPrefs {
    const val FILE = "snapcopy_prefs"
    const val CURSOR_FILE = "cursor_prefs"

    const val KEY_MASTER = "master_enabled"
    const val KEY_REGION_MODE = "region_mode" // ask | full_crop | draw_rect
    const val KEY_EDGE_SIDE = "edge_side" // left | right | both | off
    const val KEY_EDGE_WIDTH_DP = "edge_width_dp"
    const val KEY_HANDLE_WIDTH_DP = "handle_width_dp"
    const val KEY_HANDLE_Y_FRAC = "handle_y_frac"
    const val KEY_THRESHOLD = "gesture_threshold"
    const val KEY_LONG_PRESS_MS = "long_press_ms"
    const val KEY_CURSOR_ENABLED = "cursor_enabled"
    const val KEY_CURSOR_DURATION_MS = "cursor_duration_ms"
    const val KEY_PIN_OPACITY = "pin_opacity"

    const val CURSOR_JSON_NAME = "cursor.json"
    const val CURSOR_JSON_TMP = "/data/local/tmp/snapcopy_cursor.json"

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

    /**
     * v2：边缘触发不再是整屏高的条，是小手柄。
     * side：left | right | both | off（off = 关闭边缘触发，
     * 截屏走通知栏 / 悬浮小图 / App 内按钮）。
     * 旧的 edge_width_dp 不再用，留着不删。
     */
    fun edgeSide(context: Context): String =
        prefs(context).getString(KEY_EDGE_SIDE, "both") ?: "both"

    fun setEdgeSide(context: Context, value: String) {
        prefs(context).edit().putString(KEY_EDGE_SIDE, value).apply()
    }

    /** 手柄宽度 dp，默认 8（6–16）。 */
    fun handleWidthDp(context: Context): Int =
        prefs(context).getInt(KEY_HANDLE_WIDTH_DP, 8)

    fun setHandleWidthDp(context: Context, value: Int) {
        prefs(context).edit().putInt(KEY_HANDLE_WIDTH_DP, value.coerceIn(6, 16)).apply()
    }

    /** 手柄高度比例（0 = 屏幕顶，1 = 屏幕底），默认 0.35（中间偏上）。 */
    fun handleYFrac(context: Context): Float =
        prefs(context).getFloat(KEY_HANDLE_Y_FRAC, 0.35f).coerceIn(0.05f, 0.85f)

    fun setHandleYFrac(context: Context, value: Float) {
        prefs(context).edit().putFloat(KEY_HANDLE_Y_FRAC, value.coerceIn(0.05f, 0.85f)).apply()
    }

    fun resetHandlePosition(context: Context) {
        prefs(context).edit().putFloat(KEY_HANDLE_Y_FRAC, 0.35f).apply()
    }

    fun edgeWidthDp(context: Context): Int =
        prefs(context).getInt(KEY_EDGE_WIDTH_DP, 24)

    fun setEdgeWidthDp(context: Context, value: Int) {
        prefs(context).edit().putInt(KEY_EDGE_WIDTH_DP, value.coerceIn(12, 48)).apply()
    }

    /** v2：0.50–0.95，默认 0.75。v1 的旧值（1.0–5.0）读到会自动夹到范围内。 */
    fun gestureThreshold(context: Context): Float =
        prefs(context).getFloat(KEY_THRESHOLD, 0.75f).coerceIn(0.50f, 0.95f)

    fun setGestureThreshold(context: Context, value: Float) {
        prefs(context).edit().putFloat(KEY_THRESHOLD, value.coerceIn(0.50f, 0.95f)).apply()
    }

    fun longPressMs(context: Context): Int =
        prefs(context).getInt(KEY_LONG_PRESS_MS, 400)

    fun setLongPressMs(context: Context, value: Int) {
        prefs(context).edit().putInt(KEY_LONG_PRESS_MS, value.coerceIn(200, 800)).apply()
    }

    fun pinOpacity(context: Context): Float =
        prefs(context).getFloat(KEY_PIN_OPACITY, 0.85f).coerceIn(0.3f, 1.0f)

    fun setPinOpacity(context: Context, value: Float) {
        prefs(context).edit().putFloat(KEY_PIN_OPACITY, value.coerceIn(0.3f, 1.0f)).apply()
    }

    fun isCursorEnabled(context: Context): Boolean =
        cursorPrefs(context).getBoolean(KEY_CURSOR_ENABLED, false)

    fun setCursorEnabled(context: Context, value: Boolean) {
        cursorPrefs(context).edit().putBoolean(KEY_CURSOR_ENABLED, value).apply()
        makeCursorPrefsWorldReadable(context)
        writeCursorJson(context)
    }

    fun cursorDurationMs(context: Context): Int =
        cursorPrefs(context).getInt(KEY_CURSOR_DURATION_MS, 120)

    fun setCursorDurationMs(context: Context, value: Int) {
        cursorPrefs(context).edit().putInt(KEY_CURSOR_DURATION_MS, value.coerceIn(60, 250)).apply()
        makeCursorPrefsWorldReadable(context)
        writeCursorJson(context)
    }

    /** 光标配置 JSON 文本，App 和 LSPosed 模块共用同一份。 */
    fun cursorJsonText(context: Context): String {
        val obj = JSONObject()
        obj.put("enabled", isCursorEnabled(context))
        obj.put("durationMs", cursorDurationMs(context))
        return obj.toString()
    }

    /** 外部文件目录里的 cursor.json（App 自己读诊断用）。 */
    fun cursorJsonFile(context: Context): File? {
        return try {
            val dir = context.getExternalFilesDir(null) ?: return null
            File(dir, CURSOR_JSON_NAME)
        } catch (_: Exception) {
            null
        }
    }

    fun readCursorJsonText(context: Context): String? {
        return try {
            cursorJsonFile(context)?.takeIf { it.exists() }?.readText()
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 写两份 JSON：外部文件目录（App 可读）+ /data/local/tmp（所有进程都能读，
     * Android 16 下也不受应用私有目录隔离影响）。写完都 chmod 644。
     * /data/local/tmp 那份用 su 写，失败也不影响主功能。
     */
    fun writeCursorJson(context: Context) {
        val text = cursorJsonText(context)
        try {
            cursorJsonFile(context)?.writeText(text)
        } catch (_: Exception) {
        }
        Thread {
            try {
                val proc = Runtime.getRuntime().exec(
                    arrayOf(
                        "su", "-c",
                        "echo '$text' > $CURSOR_JSON_TMP; chmod 644 $CURSOR_JSON_TMP"
                    )
                )
                proc.waitFor()
            } catch (_: Exception) {
            }
        }.start()
    }

    /**
     * LSPosed 模块跑在别的 App 进程里，读本 App 的 cursor_prefs 需要文件全局可读。
     * Android 7+ 之后 MODE_WORLD_READABLE 会直接抛异常，所以用 root 改权限：
     * shared_prefs 目录 755、cursor_prefs.xml 644。设备已 root，这是常规做法。
     * v2 里这只是回退手段，主通道是 cursor.json。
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
