package com.naonao.snapcopy.cursor

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.Drawable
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
 * 颜色、粗细、闪烁都还是系统自己的，所以不会出现两条光标打架。
 *
 * v6.0：动画改成按速度算时长（用户说之前一下快一下慢）。
 * 固定时长的毛病：短距离也得滑满 120ms（显得拖沓）、长距离 120ms
 * 就滑完（显得一跳一跳）——同样一个时长，距离不同体感速度就不同。
 * 现在：时长 = 光标要滑的距离 ÷ 100 × 速度（ms/100px），
 * 再夹在最短/最长之间；速度、上下限、插值方式都在 App 光标页里可调，
 * 配置还是走 /data/local/tmp/snapcopy_cursor.json（App 改完就重写）。
 *
 * v4.0 重新整理（v1–v3 全都没效果，逐个环节排障）：
 *
 * (a) 配置通道：只读 /data/local/tmp/snapcopy_cursor.json（App 改开关/速度、
 *     打开 App、开机时都会经 su 写一份，chmod 644）。v2/v3 还读的
 *     /sdcard/Android/data/com.naonao.snapcopy/files/cursor.json 在
 *     Android 11+ 分区存储下别的 App 根本读不到，hook 里已彻底删掉这条路。
 *     读不到文件时回退 XSharedPreferences，再读不到默认开启（速度 60ms/100px，
 *     最短 60ms，最长 250ms，减速插值）。
 *     marker 文件也只写 /data/local/tmp（snapcopy_hook_<包名>.txt），
 *     /sdcard 那份同样删掉——App 经 su 读 /tmp 才能看到。
 *
 * (b) 测试模式：/data/local/tmp/snapcopy_cursor_test 存在时，hook 不再跳过
 *     SnapCopy 自己（需在 LSPosed 作用域里也勾上 SnapCopy 本身），
 *     用户可以在 App 光标页的测试输入框里直接打字看光标滑不滑，
 *     把“LSPosed 根本没加载”和“ColorOS 的 Editor 不一样”区分开。
 *
 * (c) 更多 hook 点（全部 try/catch、全部只记一次日志，绝不刷屏）：
 *     updateCursorPosition 3 参 / 4 参（主路径，动画在这里）；
 *     Editor.drawCursor(Canvas) / drawCursor(Canvas, int)（如果 ColorOS
 *     调的是它，动画也在这里；调不到就只记一条“hook 失败”）；
 *     Editor.onDraw（只记日志，证明 Editor 在动）；
 *     TextView.onSelectionChanged(int, int)（只记日志，证明输入框在动）。
 *     光标 Drawable 的字段也多试几个：Editor 的 mDrawableForCursor /
 *     mCursorDrawable，TextView 的 mCursorDrawable / mDrawableForCursor，
 *     第一次拿到非空的记一条日志说清是哪个字段。
 *
 * (d) 密码框跳过，选区不为空（正在选文字）时跳过；默认路径不画自己的光标。
 *     自绘光标的备用方案本版不做——诊断 + 测试模式 + 多 hook 点就是本版
 *     给光标的交付物，用户按诊断里的步骤能定位到具体哪一环断了。
 */
class CursorHook : IXposedHookLoadPackage {

    private val animators = WeakHashMap<Any, ValueAnimator>()
    private val lastBounds = WeakHashMap<Any, Rect>()

    /** v6.0：速度制——时长由距离和速度算出来，不再是固定值。 */
    private data class CursorConfig(
        val enabled: Boolean,
        val speedMsPer100px: Int,
        val minMs: Int,
        val maxMs: Int,
        val interpolator: String
    ) {
        /** 这次要滑的距离（px）对应多长动画：距离÷100×速度，夹在上下限之间。 */
        fun durationFor(distancePx: Float): Long {
            val raw = distancePx / 100f * speedMsPer100px
            return raw.toLong().coerceIn(minMs.toLong(), maxMs.toLong())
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
        var hookedDraw = 0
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
            // 备用动画点：Editor.drawCursor（ColorOS 可能调它画光标）
            for (params in listOf(
                arrayOf<Class<*>>(Canvas::class.java),
                arrayOf<Class<*>>(Canvas::class.java, java.lang.Integer.TYPE)
            )) {
                try {
                    XposedHelpers.findAndHookMethod(
                        editorClass, "drawCursor", *params, cursorHook()
                    )
                    hookedDraw++
                    logOnce("$pkg:draw${params.size}", "drawCursor ${params.size} 参已 hook（$pkg）")
                } catch (t: Throwable) {
                    logOnce("$pkg:drawfail${params.size}", "drawCursor ${params.size} 参 hook 失败: $t")
                }
            }
            // 只记日志的探针：证明 Editor / 输入框到底动没动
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
        // TextView.onSelectionChanged：打字/移动光标都会触发，只记日志
        try {
            val textViewClass = XposedHelpers.findClass(
                "android.widget.TextView", lpparam.classLoader
            )
            XposedHelpers.findAndHookMethod(
                textViewClass, "onSelectionChanged",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                probeHook(pkg, "TextView.onSelectionChanged")
            )
            hookedProbe++
        } catch (t: Throwable) {
            logOnce("$pkg:selfail", "TextView.onSelectionChanged hook 失败: $t")
        }
        if (hookedUpdate > 0 || hookedDraw > 0 || hookedProbe > 0) {
            writeMarker(pkg)
            XposedBridge.log(
                "SnapCopy CursorHook: 已加载到 $pkg " +
                    "（updateCursorPosition x$hookedUpdate，drawCursor x$hookedDraw，探针 x$hookedProbe）"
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
                    animateCursor(param)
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
     * （开启，速度 60ms/100px，最短 60ms，最长 250ms，减速插值）。
     * 2 秒缓存一次，打字时不会每次按键都读文件。
     * 兼容老 JSON（只有 durationMs 的）：当成速度用不上，直接走默认速度。
     */
    private fun loadConfig(): CursorConfig {
        val now = System.currentTimeMillis()
        val cached = cachedConfig
        if (cached != null && now - cachedAt < 2000) return cached
        val config = readConfigFromTmp() ?: readConfigFromXSharedPrefs()
            ?: CursorConfig(true, 60, 60, 250, "decelerate")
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
            val speed = Regex("\"speedMsPer100px\":(\\d+)")
                .find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?.coerceIn(20, 200) ?: 60
            val minMs = Regex("\"minMs\":(\\d+)")
                .find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?.coerceIn(40, 200) ?: 60
            val maxMs = Regex("\"maxMs\":(\\d+)")
                .find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?.coerceIn(100, 500) ?: 250
            val interpolator = Regex("\"interpolator\":\"([a-z_]+)\"")
                .find(text)?.groupValues?.getOrNull(1) ?: "decelerate"
            CursorConfig(enabled, speed, minMs, maxMs, interpolator)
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
                prefs.getInt(SnapPrefs.KEY_CURSOR_SPEED_MS_PER_100PX, 60).coerceIn(20, 200),
                prefs.getInt(SnapPrefs.KEY_CURSOR_MIN_MS, 60).coerceIn(40, 200),
                prefs.getInt(SnapPrefs.KEY_CURSOR_MAX_MS, 250).coerceIn(100, 500),
                prefs.getString(SnapPrefs.KEY_CURSOR_INTERPOLATOR, "decelerate") ?: "decelerate"
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun animateCursor(param: XC_MethodHook.MethodHookParam) {
        val config = loadConfig()
        if (!config.enabled) return
        val editor = param.thisObject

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
        val target = Rect(drawable.bounds)

        // 第一次见到这个输入框：只记位置，不滑（避免打开键盘时光标从 0,0 飞过来）
        val prev = lastBounds[editor]
        if (prev == null) {
            lastBounds[editor] = Rect(target)
            return
        }
        val start = Rect(prev)
        if (start == target) return

        // 打字快时取消上一次动画，从当前位置接着滑，不会越滑越慢
        animators[editor]?.cancel()
        // v6.0：时长按这次要滑的距离算——同样一个速度，滑得远就久一点、
        // 滑得近就短一点，体感速度始终一样，不会一下快一下慢。
        val distance = kotlin.math.hypot(
            (target.centerX() - start.centerX()).toFloat(),
            (target.centerY() - start.centerY()).toFloat()
        )
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            this.duration = config.durationFor(distance)
            interpolator = config.interpolator()
            addUpdateListener {
                val f = it.animatedValue as Float
                drawable.bounds = Rect(
                    lerp(start.left, target.left, f),
                    lerp(start.top, target.top, f),
                    lerp(start.right, target.right, f),
                    lerp(start.bottom, target.bottom, f)
                )
                textView.invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    lastBounds[editor] = Rect(target)
                }

                override fun onAnimationCancel(animation: Animator) {
                    lastBounds[editor] = Rect(drawable.bounds)
                }
            })
        }
        animators[editor] = animator
        animator.start()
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
