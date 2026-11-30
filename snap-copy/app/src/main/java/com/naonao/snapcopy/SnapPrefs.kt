package com.naonao.snapcopy

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import java.io.File

/**
 * 全部设置都存在 SharedPreferences 里，触发时每次现读现用，
 * 所以改设置立即生效，不用重启 App、不用重启手机。
 *
 * v3.0 改动：
 * - 画手势触发彻底删除：GestureStore / GestureRecognizer / GestureEditorActivity
 *   三个文件已删，gesture_threshold / long_press_ms 也不再读。
 * - 边缘手柄删除：edge_side / handle_width_dp / handle_y_frac 不再读，
 *   触发改成悬浮球（位置 + 每个手势绑定的动作都存这里）。
 * - 区域模式（region_mode）删除：截屏方式现在由悬浮球每个手势单独配置，
 *   不再有“每次都问 / 全屏后裁剪 / 直接画框”三选一。
 * - 新增：悬浮球位置、悬浮球手势动作、上次截图路径、剪贴板面板尺寸位置。
 * - 光标配置 JSON 双写（外部文件目录 + /data/local/tmp）保持不变。
 */
object SnapPrefs {
    const val FILE = "snapcopy_prefs"
    const val CURSOR_FILE = "cursor_prefs"

    const val KEY_MASTER = "master_enabled"
    const val KEY_PIN_OPACITY = "pin_opacity"
    const val KEY_CURSOR_ENABLED = "cursor_enabled"
    const val KEY_CURSOR_DURATION_MS = "cursor_duration_ms"

    // ---------- v3.0 悬浮球 ----------
    const val KEY_BALL_X_FRAC = "ball_x_frac" // 0 = 屏幕左，1 = 屏幕右（球中心位置）
    const val KEY_BALL_Y_FRAC = "ball_y_frac" // 0 = 屏幕顶，1 = 屏幕底（球中心位置）
    const val KEY_LAST_SHOT_PATH = "last_shot_path"

    // ---------- v3.0 剪贴板面板尺寸位置（像素，-1 = 未设置过，走默认） ----------
    const val KEY_PANEL_W = "panel_w"
    const val KEY_PANEL_H = "panel_h"
    const val KEY_PANEL_X = "panel_x"
    const val KEY_PANEL_Y = "panel_y"

    const val CURSOR_JSON_NAME = "cursor.json"
    const val CURSOR_JSON_TMP = "/data/local/tmp/snapcopy_cursor.json"

    // ---------- 悬浮球手势动作 ----------
    /** 悬浮球上的 7 个手势。 */
    enum class BallGesture(val key: String, val label: String) {
        TAP("tap", "单击"),
        DOUBLE_TAP("double_tap", "双击"),
        LONG_PRESS("long_press", "长按"),
        SWIPE_UP("swipe_up", "上滑"),
        SWIPE_DOWN("swipe_down", "下滑"),
        SWIPE_LEFT("swipe_left", "左滑"),
        SWIPE_RIGHT("swipe_right", "右滑")
    }

    /** 每个手势能绑定的动作。 */
    enum class BallAction(val key: String, val label: String) {
        FULL_COPY("full_copy", "截全屏并复制"),
        DRAW_RECT("draw_rect", "直接画框截图"),
        OPEN_CLIPBOARD("open_clipboard", "打开剪贴板"),
        PIN_LAST("pin_last", "钉住上次截图"),
        OPEN_SETTINGS("open_settings", "打开 SnapCopy 设置"),
        NONE("none", "无操作")
    }

    private fun defaultAction(gesture: BallGesture): BallAction = when (gesture) {
        BallGesture.TAP -> BallAction.FULL_COPY
        BallGesture.DOUBLE_TAP -> BallAction.DRAW_RECT
        BallGesture.LONG_PRESS -> BallAction.OPEN_CLIPBOARD
        BallGesture.SWIPE_UP -> BallAction.OPEN_SETTINGS
        else -> BallAction.NONE
    }

    fun ballAction(context: Context, gesture: BallGesture): BallAction {
        val raw = prefs(context).getString("ball_action_${gesture.key}", null)
            ?: return defaultAction(gesture)
        return BallAction.values().firstOrNull { it.key == raw } ?: defaultAction(gesture)
    }

    fun setBallAction(context: Context, gesture: BallGesture, action: BallAction) {
        prefs(context).edit().putString("ball_action_${gesture.key}", action.key).apply()
    }

    /** 悬浮球中心横坐标比例，默认 0.97（贴右边缘，半藏后刚好露一半）。 */
    fun ballXFrac(context: Context): Float =
        prefs(context).getFloat(KEY_BALL_X_FRAC, 0.97f).coerceIn(0f, 1f)

    /** 悬浮球中心纵坐标比例，默认 0.35（中间偏上）。 */
    fun ballYFrac(context: Context): Float =
        prefs(context).getFloat(KEY_BALL_Y_FRAC, 0.35f).coerceIn(0.05f, 0.95f)

    fun setBallFrac(context: Context, xFrac: Float, yFrac: Float) {
        prefs(context).edit()
            .putFloat(KEY_BALL_X_FRAC, xFrac.coerceIn(0f, 1f))
            .putFloat(KEY_BALL_Y_FRAC, yFrac.coerceIn(0.05f, 0.95f))
            .apply()
    }

    fun resetBallPosition(context: Context) {
        prefs(context).edit()
            .putFloat(KEY_BALL_X_FRAC, 0.97f)
            .putFloat(KEY_BALL_Y_FRAC, 0.35f)
            .apply()
    }

    /** 上次截屏文件的绝对路径（“钉住上次截图”用）。 */
    fun lastShotPath(context: Context): String? =
        prefs(context).getString(KEY_LAST_SHOT_PATH, null)

    fun setLastShotPath(context: Context, path: String?) {
        if (path == null) {
            prefs(context).edit().remove(KEY_LAST_SHOT_PATH).apply()
        } else {
            prefs(context).edit().putString(KEY_LAST_SHOT_PATH, path).apply()
        }
    }

    // ---------- 剪贴板面板尺寸位置 ----------
    fun panelWidth(context: Context): Int = prefs(context).getInt(KEY_PANEL_W, -1)
    fun panelHeight(context: Context): Int = prefs(context).getInt(KEY_PANEL_H, -1)
    fun panelX(context: Context): Int = prefs(context).getInt(KEY_PANEL_X, -1)
    fun panelY(context: Context): Int = prefs(context).getInt(KEY_PANEL_Y, -1)

    fun setPanelRect(context: Context, x: Int, y: Int, width: Int, height: Int) {
        prefs(context).edit()
            .putInt(KEY_PANEL_X, x)
            .putInt(KEY_PANEL_Y, y)
            .putInt(KEY_PANEL_W, width)
            .putInt(KEY_PANEL_H, height)
            .apply()
    }

    fun resetPanelRect(context: Context) {
        prefs(context).edit()
            .remove(KEY_PANEL_X).remove(KEY_PANEL_Y)
            .remove(KEY_PANEL_W).remove(KEY_PANEL_H)
            .apply()
    }

    // ---------- 总开关 / 钉住透明度 ----------

    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun cursorPrefs(context: Context): SharedPreferences =
        context.getSharedPreferences(CURSOR_FILE, Context.MODE_PRIVATE)

    fun isMasterEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_MASTER, false)

    fun setMasterEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_MASTER, value).apply()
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
