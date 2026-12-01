package com.naonao.snapcopy.cursor

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.text.InputType
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.Interpolator
import android.view.animation.LinearInterpolator
import android.widget.TextView
import com.naonao.snapcopy.SnapPrefs
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import java.io.File
import java.util.WeakHashMap

/**
 * 平滑光标（LSPosed 组件，和截屏 App 同一个 APK）。
 *
 * 做法：不画自己的光标，不改输入框。系统光标本身就是一个 Drawable，
 * Editor.updateCursorPosition(top, bottom, horizontal) 每次算好位置后给它定边界，
 * drawCursor 再把它画出来。我们只 hook 住这个方法，在原方法跑完后，
 * 把系统光标 Drawable 的边界从旧位置插值滑到新位置，每帧 invalidate 一下。
 * 颜色、闪烁都还是系统自己的，所以不会出现两条光标打架。
 *
 * v7.0 重新整理（用户纠正：不要画出来的光标，要真实系统光标滑得像
 * iOS 微信插件那个一样；光标页滑杆也改成微信插件那套：时长 + 宽度）：
 *
 * (a) 闪烁打架：系统光标每 500ms 闪一次（Editor 的 Blink runnable，
 *     shouldRenderCursor() 按 (uptime - mShowCursor) % 1000 < 500 决定显隐，
 *     mShowCursor 由 makeBlink() 刷新）。动画滑到一半正好撞上一次熄灭，
 *     看起来就是一顿一顿。动画进行时把 mRenderCursorRegardlessTiming
 *     置 true（AOSP 里这个标志让 shouldRenderCursor() 直接返回 true，
 *     不看时间），并每帧刷新 mShowCursor = uptimeMillis()，光标在滑动
 *     全程保持亮着；动画一结束就把标志还原并调 makeBlink() 恢复正常闪烁。
 *
 * (b) 一个 Editor 只留一个动画：打字快时 updateCursorPosition 连着触发，
 *     新目标一来就取消旧动画，从当前正在画的边界（animatedBounds，
 *     每帧都在更新）接着滑，绝不从上一个 stale 目标跳回去；同一目标
 *     重复触发直接跳过，两个动画永远不会同时抢一个 Drawable。
 *
 * (c) 每帧 invalidate：动画每一帧都 postInvalidate 光标所在的 TextView，
 *     否则 View 只在文字变化时重画，滑动看起来是一格一格跳的。
 *
 * (d) 时长：光标页的“时长”滑杆（40–300ms，默认 120ms）就是一次滑动的
 *     基础时长；“宽度”滑杆（1–4dp，默认 2dp）直接改系统光标 Drawable
 *     的 bounds 宽度（bounds.right = left + 宽度），是真实系统光标变粗，
 *     不是画出来的。打字卡顿的修法见 durationFor：
 *     距离 < 8px（一次按键只挪一个字宽）直接落位、不做动画；
 *     距离 < 40px 且上一次移动在 150ms 内（正在连续打字）时长缩到 40ms；
 *     只有大距离移动（点一下换位置、跨行）才用完整的滑杆时长滑过去。
 *     v6 的速度/最短/最长改成内部默认值（60ms/100px、40ms、250ms），
 *     不再摆在光标页上；插值选择保留，默认减速插值。
 *     动画结束时把边界精确写到目标（带用户设的宽度），不留半像素偏差。
 *
 * (e) updateCursorPosition 不是 ColorOS 每次都调的路（比如点一下换位置
 *     可能只调 onSelectionChanged）：TextView.onSelectionChanged 也接
 *     同一个动画入口（从 TextView 的 mEditor 字段拿 Editor），
 *     只动画真实 Drawable，不画自己的。两个入口都靠“同一目标跳过”
 *     去重，不会重复开动画。
 *
 * (f) 配置通道不变：只读 /data/local/tmp/snapcopy_cursor.json
 *     （App 改开关/滑杆、打开 App、开机时都会经 su 写一份，chmod 644），
 *     读不到回退 XSharedPreferences，再读不到默认开启（时长 120ms、
 *     宽度 2dp、减速插值）。/sdcard/Android/data 那条路在 Android 11+
 *     分区存储下别的 App 根本读不到，v4 已彻底删掉。
 *
 * (g) 测试模式、诊断、marker 文件不变（见 v4/v6）：测试模式开着时不跳过
 *     SnapCopy 自己；marker 只写 /data/local/tmp/snapcopy_hook_<包名>.txt。
 *     密码框跳过，选区不为空（正在选文字）时跳过。
 */
class CursorHook : IXposedHookLoadPackage {

    private val animators = WeakHashMap<Any, ValueAnimator>()
    private val animTargets = WeakHashMap<Any, Rect>()
    /** 每帧更新的当前边界：新动画从这里接着滑（不是 stale 的上一个目标）。 */
    private val animatedBounds = WeakHashMap<Any, Rect>()
    private val lastBounds = WeakHashMap<Any, Rect>()
    /** 每个 Editor 上一次移动的时间（ms），用来判断是不是在连续打字。 */
    private val lastMoveTime = WeakHashMap<Any, Long>()
    private val blinkSuppressed = WeakHashMap<Any, Boolean>()

    /** v7.0：时长 + 宽度（光标页两个滑杆）；速度/最短/最长只剩内部默认值。 */
    private data class CursorConfig(
        val enabled: Boolean,
        val durationMs: Int,
        val widthDp: Int,
        val speedMsPer100px: Int,
        val minMs: Int,
        val maxMs: Int,
        val interpolator: String
    ) {
        /**
         * 这次移动要多长动画。
         * < 8px（一次按键只挪一个字宽）：直接落位，不做动画——这么小的
         * 距离人眼看不出滑动，做动画反而卡；
         * < 40px 且上一次移动在 150ms 内（正在连续打字）：缩到 40ms，
         * 光标跟手，不会越滑越慢；
         * 其他（点一下换位置、跨行）：用滑杆设的完整时长滑过去。
         */
        fun durationFor(distancePx: Float, sinceLastMs: Long): Long {
            if (distancePx < 8f) return 0
            if (distancePx < 40f && sinceLastMs < 150) return 40
            return durationMs.toLong()
        }

        fun interpolator(): Interpolator = when (interpolator) {
            "linear" -> LinearInterpolator()
            "accelerate_decelerate" -> AccelerateDecelerateInterpolator()
            else -> DecelerateInterpolator()
        }
    }

    private var cachedConfig: CursorConfig? = null
    private var cachedAt = 0L

    /** 只记一次的日志，避免 LSPosed 日志被打字刷爆。key = 包名:事件。 */
    private val loggedOnce = mutableSetOf<String>()

    private fun logOnce(key: String, msg: String) {
        if (loggedOnce.add(key)) {
            XposedBridge.log("SnapCopy CursorHook: $msg")
        }
    }

    override fun handleLoadPackage(lpparam: LoadPackageParam) {
        val pkg = lpparam.packageName
        // 测试模式开着时不跳过自己，让用户在 App 里的测试框验证；
        // 平时自己的 App 和 system_server 里没有要动的输入框，跳过。
        val testMode = try {
            File(SnapPrefs.CURSOR_TEST_FLAG).exists()
        } catch (_: Exception) {
            false
        }
        if ((pkg == "com.naonao.snapcopy" && !testMode) || pkg == "android") {
            return
        }
        var hookedUpdate = 0
        var hookedSelection = 0
        var hookedProbe = 0
        try {
            val editorClass = XposedHelpers.findClass(
                "android.widget.Editor", lpparam.classLoader
            )
            // 主路径：updateCursorPosition 3 参 / 4 参
            for (params in listOf(
                arrayOf<Class<*>>(
                    java.lang.Integer.TYPE,
                    java.lang.Integer.TYPE,
                    java.lang.Float.TYPE
                ),
                arrayOf<Class<*>>(
                    java.lang.Integer.TYPE,
                    java.lang.Integer.TYPE,
                    java.lang.Float.TYPE,
                    java.lang.Boolean.TYPE
                )
            )) {
                try {
                    XposedHelpers.findAndHookMethod(
                        editorClass, "updateCursorPosition", *params, cursorHook()
                    )
                    hookedUpdate++
                } catch (t: Throwable) {
                    logOnce("$pkg:ucp${params.size}", "updateCursorPosition ${params.size} 参 hook 失败: $t")
                }
            }
            // drawCursor 只做探针：证明 ColorOS 调不调它。不画自己的光标，
            // 不动系统 Drawable 的 alpha（用户纠正：真实系统光标）。
            for (params in listOf(
                arrayOf<Class<*>>(Canvas::class.java),
                arrayOf<Class<*>>(Canvas::class.java, java.lang.Integer.TYPE)
            )) {
                try {
                    XposedHelpers.findAndHookMethod(
                        editorClass, "drawCursor", *params,
                        probeHook(pkg, "Editor.drawCursor")
                    )
                    hookedProbe++
                } catch (t: Throwable) {
                    logOnce("$pkg:drawfail${params.size}", "drawCursor ${params.size} 参 hook 失败: $t")
                }
            }
            // 只记日志的探针：证明 Editor 到底动没动
            try {
                XposedHelpers.findAndHookMethod(
                    editorClass, "onDraw", Canvas::class.java,
                    probeHook(pkg, "Editor.onDraw")
                )
                hookedProbe++
            } catch (t: Throwable) {
                logOnce("$pkg:ondrawfail", "Editor.onDraw hook 失败（本机可能没有这个方法）: $t")
            }
        } catch (t: Throwable) {
            XposedBridge.log("SnapCopy CursorHook: hook Editor 失败 ($pkg): $t")
        }
        // v7.0：TextView.onSelectionChanged 也接动画入口——ColorOS 有些移动
        // （比如点一下换位置）可能不调 updateCursorPosition，只调这里。
        // 和主路径共用 animateCursorFor，靠“同一目标跳过”去重。
        try {
            val textViewClass = XposedHelpers.findClass(
                "android.widget.TextView", lpparam.classLoader
            )
            XposedHelpers.findAndHookMethod(
                textViewClass, "onSelectionChanged",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                selectionHook()
            )
            hookedSelection++
        } catch (t: Throwable) {
            logOnce("$pkg:selfail", "TextView.onSelectionChanged hook 失败: $t")
        }
        if (hookedUpdate > 0 || hookedSelection > 0 || hookedProbe > 0) {
            writeMarker(pkg)
            XposedBridge.log(
                "SnapCopy CursorHook: 已加载到 $pkg " +
                    "（updateCursorPosition x$hookedUpdate，onSelectionChanged x$hookedSelection，探针 x$hookedProbe）"
            )
        }
    }

    /** 只记日志的探针 hook：第一次触发时记一条，之后不再记。 */
    private fun probeHook(pkg: String, method: String): XC_MethodHook {
        return object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                logOnce("$pkg:probe:$method", "$method 已触发（$pkg）——hook 在工作，输入框在动")
            }
        }
    }

    private fun cursorHook(): XC_MethodHook {
        return object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                try {
                    animateCursorFor(param.thisObject)
                } catch (_: Throwable) {
                    // 单个输入框出问题也不能影响打字
                }
            }
        }
    }

    private fun selectionHook(): XC_MethodHook {
        return object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                try {
                    val textView = param.thisObject as? TextView ?: return
                    val editor = try {
                        XposedHelpers.getObjectField(textView, "mEditor")
                    } catch (_: Throwable) {
                        logOnce("noeditor", "TextView 没有 mEditor 字段，onSelectionChanged 动画入口不可用")
                        return
                    } ?: return
                    animateCursorFor(editor)
                } catch (_: Throwable) {
                    // 单个输入框出问题也不能影响打字
                }
            }
        }
    }

    /**
     * hook 成功后留个标记，让 App 能证明这个 App 里确实加载了。
     * v4.0 只写 /data/local/tmp（App 经 su 读）；/sdcard 那份删了，
     * 别的 App 根本写不进 /sdcard/Android/data/<别人的包名>/。
     */
    private fun writeMarker(packageName: String) {
        val safe = packageName.replace(Regex("[^A-Za-z0-9_]"), "_")
        val content = "$packageName\n${System.currentTimeMillis()}\n"
        try {
            File("/data/local/tmp/snapcopy_hook_$safe.txt").writeText(content)
        } catch (_: Exception) {
        }
    }

    /**
     * 读配置：/data/local/tmp 的 JSON → XSharedPreferences → 默认
     * （开启，时长 120ms，宽度 2dp，减速插值）。
     * 2 秒缓存一次，打字时不会每次按键都读文件。
     */
    private fun loadConfig(): CursorConfig {
        val now = System.currentTimeMillis()
        val cached = cachedConfig
        if (cached != null && now - cachedAt < 2000) return cached
        val config = readConfigFromTmp() ?: readConfigFromXSharedPrefs()
            ?: CursorConfig(true, 120, 2, 60, 40, 250, "decelerate")
        cachedConfig = config
        cachedAt = now
        return config
    }

    private fun readConfigFromTmp(): CursorConfig? {
        return try {
            val file = File(SnapPrefs.CURSOR_JSON_TMP)
            if (!file.exists()) return null
            val text = file.readText().replace("\\s".toRegex(), "")
            val enabled = when {
                text.contains("\"enabled\":true") -> true
                text.contains("\"enabled\":false") -> false
                else -> return null
            }
            val durationMs = Regex("\"durationMs\":(\\d+)")
                .find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?.coerceIn(40, 300) ?: 120
            val widthDp = Regex("\"widthDp\":(\\d+)")
                .find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?.coerceIn(1, 4) ?: 2
            // 内部默认值（光标页不再摆出来）：速度 60ms/100px、最短 40ms、最长 250ms
            val speed = Regex("\"speedMsPer100px\":(\\d+)")
                .find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?.coerceIn(20, 200) ?: 60
            val minMs = Regex("\"minMs\":(\\d+)")
                .find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?.coerceIn(40, 200) ?: 40
            val maxMs = Regex("\"maxMs\":(\\d+)")
                .find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?.coerceIn(100, 500) ?: 250
            val interpolator = Regex("\"interpolator\":\"([a-z_]+)\"")
                .find(text)?.groupValues?.getOrNull(1) ?: "decelerate"
            CursorConfig(enabled, durationMs, widthDp, speed, minMs, maxMs, interpolator)
        } catch (_: Exception) {
            null
        }
    }

    private fun readConfigFromXSharedPrefs(): CursorConfig? {
        return try {
            val prefs = XSharedPreferences(
                "com.naonao.snapcopy", SnapPrefs.CURSOR_FILE
            ).apply { reload() }
            if (!prefs.file.exists()) return null
            CursorConfig(
                prefs.getBoolean(SnapPrefs.KEY_CURSOR_ENABLED, false),
                prefs.getInt(SnapPrefs.KEY_CURSOR_DURATION_MS, 120).coerceIn(40, 300),
                prefs.getInt(SnapPrefs.KEY_CURSOR_WIDTH_DP, 2).coerceIn(1, 4),
                prefs.getInt(SnapPrefs.KEY_CURSOR_SPEED_MS_PER_100PX, 60).coerceIn(20, 200),
                prefs.getInt(SnapPrefs.KEY_CURSOR_MIN_MS, 40).coerceIn(40, 200),
                prefs.getInt(SnapPrefs.KEY_CURSOR_MAX_MS, 250).coerceIn(100, 500),
                prefs.getString(SnapPrefs.KEY_CURSOR_INTERPOLATOR, "decelerate") ?: "decelerate"
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 动画入口（updateCursorPosition 和 onSelectionChanged 共用）：
     * 把真实系统光标 Drawable 的边界滑向它现在该在的位置。
     */
    private fun animateCursorFor(editor: Any) {
        val config = loadConfig()
        if (!config.enabled) return

        val textView = try {
            XposedHelpers.getObjectField(editor, "mTextView") as? TextView
        } catch (_: Throwable) {
            null
        } ?: return

        // 正在选文字时不动它
        if (textView.selectionStart != textView.selectionEnd) return
        // 密码框不动
        val inputType = textView.inputType
        if (inputType and InputType.TYPE_TEXT_VARIATION_PASSWORD ==
            InputType.TYPE_TEXT_VARIATION_PASSWORD
        ) return
        if (inputType and InputType.TYPE_NUMBER_VARIATION_PASSWORD ==
            InputType.TYPE_NUMBER_VARIATION_PASSWORD
        ) return

        val drawable = getCursorDrawable(editor, textView) ?: return
        val widthPx = (config.widthDp * textView.resources.displayMetrics.density)
            .toInt().coerceAtLeast(1)
        // 目标边界：系统算好的位置，但宽度按用户设的宽度来写
        // （真实系统光标变粗/变细，不是画出来的）。
        val target = withWidth(Rect(drawable.bounds), widthPx)

        // 第一次见到这个输入框：只记位置并把宽度写上，不滑
        // （避免打开键盘时光标从 0,0 飞过来）。
        val prev = animatedBounds[editor] ?: lastBounds[editor]
        if (prev == null) {
            drawable.bounds = Rect(target)
            animatedBounds[editor] = Rect(target)
            lastBounds[editor] = Rect(target)
            lastMoveTime[editor] = SystemClock.uptimeMillis()
            return
        }
        // 同一目标重复触发（updateCursorPosition 和 onSelectionChanged
        // 都调了同一次移动）：直接跳过，不重复开动画。
        if (animTargets[editor] == target) return
        val start = Rect(prev)
        if (start == target) return

        // 打字快时取消上一次动画，从当前正在画的边界接着滑，
        // 不会从 stale 的上一个目标跳回去。
        animators[editor]?.cancel()
        // cancel 后 animatedBounds 已被 onAnimationCancel 记成当前边界
        val currentStart = animatedBounds[editor]?.let { Rect(it) } ?: start
        if (currentStart == target) return

        val now = SystemClock.uptimeMillis()
        val sinceLast = now - (lastMoveTime[editor] ?: 0L)
        lastMoveTime[editor] = now
        val distance = kotlin.math.hypot(
            (target.centerX() - currentStart.centerX()).toFloat(),
            (target.centerY() - currentStart.centerY()).toFloat()
        )
        val duration = config.durationFor(distance, sinceLast)
        if (duration == 0L) {
            // < 8px：直接落位，不做动画
            drawable.bounds = Rect(target)
            animatedBounds[editor] = Rect(target)
            lastBounds[editor] = Rect(target)
            animTargets.remove(editor)
            textView.invalidate()
            return
        }

        suppressBlink(editor)
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            this.duration = duration
            interpolator = config.interpolator()
            addUpdateListener {
                val f = it.animatedValue as Float
                val bounds = Rect(
                    lerp(currentStart.left, target.left, f),
                    lerp(currentStart.top, target.top, f),
                    lerp(currentStart.left + widthPx, target.left + widthPx, f),
                    lerp(currentStart.bottom, target.bottom, f)
                )
                drawable.bounds = bounds
                animatedBounds[editor] = Rect(bounds)
                // 每帧刷新 mShowCursor，光标在滑动全程保持亮着
                try {
                    XposedHelpers.setLongField(editor, "mShowCursor", SystemClock.uptimeMillis())
                } catch (_: Throwable) {
                }
                textView.invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    // 精确落在目标边界（带用户设的宽度）
                    drawable.bounds = Rect(target)
                    animatedBounds[editor] = Rect(target)
                    lastBounds[editor] = Rect(target)
                    animTargets.remove(editor)
                    resumeBlink(editor)
                    textView.invalidate()
                }

                override fun onAnimationCancel(animation: Animator) {
                    animatedBounds[editor] = Rect(drawable.bounds)
                    lastBounds[editor] = Rect(drawable.bounds)
                    animTargets.remove(editor)
                    resumeBlink(editor)
                }
            })
        }
        animators[editor] = animator
        animTargets[editor] = Rect(target)
        animator.start()
    }

    /** 把边界的宽度按用户设的宽度写：right = left + 宽度。 */
    private fun withWidth(rect: Rect, widthPx: Int): Rect =
        Rect(rect.left, rect.top, rect.left + widthPx, rect.bottom)

    /**
     * 动画期间压住闪烁：mRenderCursorRegardlessTiming = true 让
     * shouldRenderCursor() 直接返回 true（不看时间），光标全程亮着；
     * 动画结束还原标志并调 makeBlink() 恢复正常闪烁。
     * 字段/方法名在 ColorOS 上可能不同，全部 try/catch，失败就当没压住
     * （动画本身照常跑，只是可能还会闪一下）。
     */
    private fun suppressBlink(editor: Any) {
        if (blinkSuppressed[editor] == true) return
        try {
            XposedHelpers.setBooleanField(editor, "mRenderCursorRegardlessTiming", true)
            blinkSuppressed[editor] = true
        } catch (_: Throwable) {
            logOnce("blinkflag", "mRenderCursorRegardlessTiming 字段不存在（ColorOS），闪烁压不住")
        }
        try {
            XposedHelpers.setLongField(editor, "mShowCursor", SystemClock.uptimeMillis())
        } catch (_: Throwable) {
        }
    }

    private fun resumeBlink(editor: Any) {
        if (blinkSuppressed[editor] != true) return
        blinkSuppressed[editor] = false
        try {
            XposedHelpers.setBooleanField(editor, "mRenderCursorRegardlessTiming", false)
        } catch (_: Throwable) {
        }
        try {
            XposedHelpers.callMethod(editor, "makeBlink")
        } catch (_: Throwable) {
        }
    }

    /**
     * 光标 Drawable 多试几个字段：Editor 的 mDrawableForCursor /
     * mCursorDrawable，TextView 的 mCursorDrawable / mDrawableForCursor
     * （ColorOS 可能把字段改名或挪到 TextView 上）。
     * 第一次拿到非空的记一条日志，说清是哪个字段、哪个 App。
     */
    private fun getCursorDrawable(editor: Any, textView: TextView): Drawable? {
        val candidates = listOf(
            editor to "mDrawableForCursor",
            editor to "mCursorDrawable",
            textView to "mCursorDrawable",
            textView to "mDrawableForCursor"
        )
        for ((owner, name) in candidates) {
            try {
                val drawable = XposedHelpers.getObjectField(owner, name) as? Drawable
                if (drawable != null) {
                    val ownerName = if (owner === editor) "Editor" else "TextView"
                    logOnce("drawable:$ownerName:$name", "光标 Drawable 来自 $ownerName.$name")
                    return drawable
                }
            } catch (_: Throwable) {
                // 字段名不对就试下一个
            }
        }
        return null
    }

    private fun lerp(a: Int, b: Int, f: Float): Int = (a + (b - a) * f).toInt()
}
