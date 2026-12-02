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
    const val KEY_CURSOR_ENABLED = "cursor_enabled"
    // v7.0：光标页改成和 iOS 微信插件一样的两个滑杆——时长 + 宽度。
    // 时长 = 滑动一次的基础时长（40–300ms，默认 120）；宽度 = 光标粗细
    // （1–4dp，默认 2dp，hook 里改系统光标 Drawable 的 bounds 宽度）。
    // v6 的速度/最短/最长不再摆在光标页上，改成内部默认值（60/40/250）。
    const val KEY_CURSOR_DURATION_MS = "cursor_duration_ms"
    const val KEY_CURSOR_WIDTH_DP = "cursor_width_dp"
    const val KEY_CURSOR_SPEED_MS_PER_100PX = "cursor_speed_ms_per_100px"
    const val KEY_CURSOR_MIN_MS = "cursor_min_ms"
    const val KEY_CURSOR_MAX_MS = "cursor_max_ms"
    const val KEY_CURSOR_INTERPOLATOR = "cursor_interpolator"
    // v6.0：截全屏后自动复制。关掉时，截全屏只出悬浮小图、不复制，
    // 由小图上的“复制”按钮决定拷不拷。

    // ---------- v3.0 悬浮球 ----------
    const val KEY_BALL_X_FRAC = "ball_x_frac" // 0 = 屏幕左，1 = 屏幕右（球中心位置）
    const val KEY_BALL_Y_FRAC = "ball_y_frac" // 0 = 屏幕顶，1 = 屏幕底（球中心位置）
    const val KEY_LAST_SHOT_PATH = "last_shot_path"

    // ---------- v3.0 剪贴板面板尺寸位置（像素，-1 = 未设置过，走默认） ----------
    const val KEY_PANEL_W = "panel_w"
    const val KEY_PANEL_H = "panel_h"
    const val KEY_PANEL_X = "panel_x"
    const val KEY_PANEL_Y = "panel_y"
    /** v8.0：剪贴板面板整体缩放倍数（四角拖动改的是这个，不是独立宽高）。 */
    const val KEY_PANEL_SCALE = "panel_scale"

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

    /** 每个手势能绑定的动作。v4.0 新增：全选 / 复制 / 粘贴。
     * v6.0 新增：截全屏（不复制）——只截屏出小图，复制由小图上的按钮决定。 */
    enum class BallAction(val key: String, val label: String) {
        FULL_COPY("full_copy", "截全屏并复制"),
        FULL_SHOT_ONLY("full_shot_only", "截全屏（不复制）"),
        DRAW_RECT("draw_rect", "直接画框截图"),
        OPEN_CLIPBOARD("open_clipboard", "打开剪贴板"),
        PIN_LAST("pin_last", "钉住上次截图"),
        OPEN_SETTINGS("open_settings", "打开 SnapCopy 设置"),
        SELECT_ALL("select_all", "全选"),
        COPY("copy", "复制"),
        PASTE("paste", "粘贴"),
        NONE("none", "无操作")
    }

    /**
     * v4.0：悬浮球怎么移动。DIRECT = 直接拖动（快甩是滑动、慢拖是移动，
     * 靠时长+速度仲裁）；LONG_PRESS = 长按 400ms 抓住后再拖，快甩永远不移球。
     */
    enum class BallMoveMode(val key: String, val label: String) {
        DIRECT("direct", "直接拖动"),
        LONG_PRESS("long_press", "长按后拖动")
    }

    fun ballMoveMode(context: Context): BallMoveMode {
        val raw = prefs(context).getString("ball_move_mode", null)
        return BallMoveMode.values().firstOrNull { it.key == raw } ?: BallMoveMode.DIRECT
    }

    fun setBallMoveMode(context: Context, mode: BallMoveMode) {
        prefs(context).edit().putString("ball_move_mode", mode.key).apply()
    }

    /**
     * v5.0：悬浮球闲置时的样子。EDGE_SHRINK（默认）= 滑到最近的边缘贴边 +
     * 缩到 70% + 淡到 35%；FADE_ONLY = 只淡到 40%，位置和大小不动；
     * NONE = 什么都不做。
     * 注意 v4.0 的“藏一半”方案已废弃：它靠把窗口 x 移到屏外一半
     * （-size/2），但 overlay 窗口没加 FLAG_LAYOUT_NO_LIMITS 时，
     * WindowManager 会把窗口位置夹回屏内，x 根本移不出去——
     * 所以 v3/v4 用户看到的都是“只降透明度、没往外藏”。
     * 新方案全程在屏内（x 只移到 0 或 screenWidth-size），不依赖
     * 窗口能不能出屏；缩小用 view 的 scale（一定生效）。
     */
    enum class BallIdleMode(val key: String, val label: String) {
        EDGE_SHRINK("edge_shrink", "贴边缩小（默认）"),
        FADE_ONLY("fade_only", "只变淡"),
        NONE("none", "不处理")
    }

    fun ballIdleMode(context: Context): BallIdleMode {
        val raw = prefs(context).getString("ball_idle_mode", null)
        return BallIdleMode.values().firstOrNull { it.key == raw } ?: BallIdleMode.EDGE_SHRINK
    }

    fun setBallIdleMode(context: Context, mode: BallIdleMode) {
        prefs(context).edit().putString("ball_idle_mode", mode.key).apply()
    }

    /** 上次从系统剪贴板同步进来的图片 URI（去重用，见 ClipboardHistory）。 */
    fun lastSyncedClipUri(context: Context): String? =
        prefs(context).getString("last_synced_clip_uri", null)

    fun setLastSyncedClipUri(context: Context, uri: String?) {
        if (uri == null) prefs(context).edit().remove("last_synced_clip_uri").apply()
        else prefs(context).edit().putString("last_synced_clip_uri", uri).apply()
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

    /** 悬浮球中心横坐标比例，默认 0.97（贴右边缘）。 */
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

    /**
     * v8.0：剪贴板面板整体缩放（0.5–2.0，v11.0：原来 0.7–1.5，用户要
     * 更小也能更小、更大也能更大）。KEY_PANEL_W/H 存的是缩放前的
     * 基准尺寸（1.0 倍时的窗口内容尺寸），窗口实际尺寸 = 基准 × scale，
     * 面板内容按同一倍数整体缩放（文字/卡片/tab 一起变，不重排）。
     */
    fun panelScale(context: Context): Float =
        prefs(context).getFloat(KEY_PANEL_SCALE, 1f).coerceIn(0.5f, 2.0f)

    fun setPanelScale(context: Context, scale: Float) {
        prefs(context).edit().putFloat(KEY_PANEL_SCALE, scale.coerceIn(0.5f, 2.0f)).apply()
    }

    fun resetPanelRect(context: Context) {
        prefs(context).edit()
            .remove(KEY_PANEL_X).remove(KEY_PANEL_Y)
            .remove(KEY_PANEL_W).remove(KEY_PANEL_H)
            .apply()
    }

    // ---------- 总开关 ----------

    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun cursorPrefs(context: Context): SharedPreferences =
        context.getSharedPreferences(CURSOR_FILE, Context.MODE_PRIVATE)

    fun isMasterEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_MASTER, false)

    fun setMasterEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_MASTER, value).apply()
    }

    fun isCursorEnabled(context: Context): Boolean =
        cursorPrefs(context).getBoolean(KEY_CURSOR_ENABLED, false)

    fun setCursorEnabled(context: Context, value: Boolean) {
        cursorPrefs(context).edit().putBoolean(KEY_CURSOR_ENABLED, value).apply()
        makeCursorPrefsWorldReadable(context)
        writeCursorJson(context)
    }

    /**
     * v8.0 光标参数（和 iOS 微信插件一样：时长 + 宽度两个滑杆）：
     * 时长 = 一次跳跃滑动的总时长（帧循环按 总距离 ÷ 时长 的恒定速度滑）；
     * 打字时光标直接落位、不做动画（见 CursorHook 的打字/跳跃分类）。
     * 宽度 = 光标粗细，hook 里直接改系统光标 Drawable 的 bounds 宽度。
     * v6 的速度/最短/最长是内部默认值，不再摆在光标页上；
     * v7 的插值选择已退役（恒定速度取代它），这里只留着写进 JSON 兼容旧版。
     */
    enum class CursorInterpolator(val key: String, val label: String) {
        DECELERATE("decelerate", "减速（先快后慢）"),
        LINEAR("linear", "匀速"),
        ACCELERATE_DECELERATE("accelerate_decelerate", "先慢后快再慢")
    }

    /** 时长：滑动一次的基础时长，40–300ms，默认 120。 */
    fun cursorDurationMs(context: Context): Int =
        cursorPrefs(context).getInt(KEY_CURSOR_DURATION_MS, 120).coerceIn(40, 300)

    fun setCursorDurationMs(context: Context, value: Int) {
        cursorPrefs(context).edit().putInt(KEY_CURSOR_DURATION_MS, value.coerceIn(40, 300)).apply()
        makeCursorPrefsWorldReadable(context)
        writeCursorJson(context)
    }

    /** 宽度：光标粗细，1–4dp，默认 2。 */
    fun cursorWidthDp(context: Context): Int =
        cursorPrefs(context).getInt(KEY_CURSOR_WIDTH_DP, 2).coerceIn(1, 4)

    fun setCursorWidthDp(context: Context, value: Int) {
        cursorPrefs(context).edit().putInt(KEY_CURSOR_WIDTH_DP, value.coerceIn(1, 4)).apply()
        makeCursorPrefsWorldReadable(context)
        writeCursorJson(context)
    }

    /** 速度：每 100px 多少毫秒，内部默认值 60（v7.0 不再摆在光标页上）。 */
    fun cursorSpeedMsPer100px(context: Context): Int =
        cursorPrefs(context).getInt(KEY_CURSOR_SPEED_MS_PER_100PX, 60).coerceIn(20, 200)

    fun setCursorSpeedMsPer100px(context: Context, value: Int) {
        cursorPrefs(context).edit().putInt(KEY_CURSOR_SPEED_MS_PER_100PX, value.coerceIn(20, 200)).apply()
        makeCursorPrefsWorldReadable(context)
        writeCursorJson(context)
    }

    /** 最短时长：内部默认值 40（v7.0 不再摆在光标页上）。 */
    fun cursorMinMs(context: Context): Int =
        cursorPrefs(context).getInt(KEY_CURSOR_MIN_MS, 40).coerceIn(40, 200)

    fun setCursorMinMs(context: Context, value: Int) {
        cursorPrefs(context).edit().putInt(KEY_CURSOR_MIN_MS, value.coerceIn(40, 200)).apply()
        makeCursorPrefsWorldReadable(context)
        writeCursorJson(context)
    }

    /** 最长时长：内部默认值 250（v7.0 不再摆在光标页上）。 */
    fun cursorMaxMs(context: Context): Int =
        cursorPrefs(context).getInt(KEY_CURSOR_MAX_MS, 250).coerceIn(100, 500)

    fun setCursorMaxMs(context: Context, value: Int) {
        cursorPrefs(context).edit().putInt(KEY_CURSOR_MAX_MS, value.coerceIn(100, 500)).apply()
        makeCursorPrefsWorldReadable(context)
        writeCursorJson(context)
    }

    fun cursorInterpolator(context: Context): CursorInterpolator {
        val raw = cursorPrefs(context).getString(KEY_CURSOR_INTERPOLATOR, null)
        return CursorInterpolator.values().firstOrNull { it.key == raw }
            ?: CursorInterpolator.DECELERATE
    }

    fun setCursorInterpolator(context: Context, value: CursorInterpolator) {
        cursorPrefs(context).edit().putString(KEY_CURSOR_INTERPOLATOR, value.key).apply()
        makeCursorPrefsWorldReadable(context)
        writeCursorJson(context)
    }

    /** v6.0：截全屏后自动复制。默认开（老行为不变）；关掉就只出小图。 */
    fun autoCopyAfterShot(context: Context): Boolean =
        prefs(context).getBoolean("auto_copy_after_shot", true)

    fun setAutoCopyAfterShot(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean("auto_copy_after_shot", value).apply()
    }

    /** 光标配置 JSON 文本，App 和 LSPosed 模块共用同一份。 */
    fun cursorJsonText(context: Context): String {
        val obj = JSONObject()
        obj.put("enabled", isCursorEnabled(context))
        obj.put("durationMs", cursorDurationMs(context))
        obj.put("widthDp", cursorWidthDp(context))
        obj.put("speedMsPer100px", cursorSpeedMsPer100px(context))
        obj.put("minMs", cursorMinMs(context))
        obj.put("maxMs", cursorMaxMs(context))
        obj.put("interpolator", cursorInterpolator(context).key)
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
     * v4.0：写两份 JSON：外部文件目录（App 自己读诊断用）+ /data/local/tmp
     * （所有进程都能读，Android 16 下也不受应用私有目录隔离影响）。
     * /tmp 那份用 su 写，失败也不影响主功能。
     * 注意：/sdcard/Android/data/... 那条路在 Android 11+ 上别的 App 根本读不到
     * （分区存储），v4 起 hook 不再读它，这里也不再写它。
     * su 脚本里顺手保证 /data/local/tmp 别人可进（o+x，没有才加，
     * 不改它已有的写权限）、文件 644。
     */
    fun writeCursorJson(context: Context) {
        val text = cursorJsonText(context)
        try {
            cursorJsonFile(context)?.writeText(text)
        } catch (_: Exception) {
        }
        Thread {
            try {
                val script = "echo '$text' > $CURSOR_JSON_TMP; " +
                    "p=\$(stat -c %a /data/local/tmp 2>/dev/null); " +
                    "case \"\$p\" in *1|*5|*7) ;; *) chmod o+x /data/local/tmp 2>/dev/null;; esac; " +
                    "chmod 644 $CURSOR_JSON_TMP"
                val proc = Runtime.getRuntime().exec(arrayOf("su", "-c", script))
                proc.waitFor()
            } catch (_: Exception) {
            }
        }.start()
    }

    /** 同步跑一条 su 命令，返回 (exitCode, stdout)。调用方必须在 IO 线程上调。 */
    fun runSu(command: String): Pair<Int, String> {
        return try {
            val proc = Runtime.getRuntime().exec(arrayOf("su", "-c", command))
            val out = proc.inputStream.bufferedReader().readText().trim()
            proc.waitFor()
            proc.exitValue() to out
        } catch (_: Exception) {
            -1 to ""
        }
    }

    /** 经 su 读回 /data/local/tmp 里的光标配置文件（诊断用）。 */
    fun readTmpCursorJson(): String? {
        val (code, out) = runSu("cat $CURSOR_JSON_TMP")
        return if (code == 0 && out.isNotBlank()) out else null
    }

    /** /data/local/tmp 里配置文件的最后修改时间（诊断用，读不到返回 null）。 */
    fun tmpCursorJsonTime(): String? {
        val (code, out) = runSu("stat -c %y $CURSOR_JSON_TMP 2>/dev/null")
        return if (code == 0 && out.isNotBlank()) out else null
    }

    /** v4.0：光标测试模式开关文件（见 CursorHook）。 */
    const val CURSOR_TEST_FLAG = "/data/local/tmp/snapcopy_cursor_test"

    fun setCursorTestMode(enabled: Boolean) {
        Thread {
            try {
                val cmd = if (enabled) "touch $CURSOR_TEST_FLAG; chmod 644 $CURSOR_TEST_FLAG"
                else "rm -f $CURSOR_TEST_FLAG"
                val proc = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
                proc.waitFor()
            } catch (_: Exception) {
            }
        }.start()
    }

    /** 测试模式是否开着（文件存在即开；用 File.exists 只要目录可进就能判断）。 */
    fun isCursorTestMode(): Boolean {
        return try {
            File(CURSOR_TEST_FLAG).exists()
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 经 su 列出 /data/local/tmp 里的 hook marker（snapcopy_hook_<包名>.txt），
     * 每个返回 (包名, 时间戳毫秒)。App 自己直接 listFiles 那个目录经常被
     * 权限挡住（目录没 r 权限），走 su 才稳。
     */
    fun listTmpHookMarkers(): List<Pair<String, Long>> {
        val out = mutableListOf<Pair<String, Long>>()
        val (code, list) = runSu("ls /data/local/tmp/snapcopy_hook_*.txt 2>/dev/null")
        if (code != 0) return out
        for (path in list.lines().filter { it.isNotBlank() }) {
            val (_, content) = runSu("cat \"$path\" 2>/dev/null")
            val lines = content.lines()
            if (lines.size >= 2) {
                val pkg = lines[0].trim()
                val time = lines[1].trim().toLongOrNull() ?: continue
                if (pkg.isNotBlank()) out.add(pkg to time)
            }
        }
        return out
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
