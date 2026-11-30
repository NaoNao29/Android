package com.naonao.snapcopy.cursor

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.text.InputType
import android.view.animation.DecelerateInterpolator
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
 * v2.0 修复“光标完全没效果”（v1 的病根）：
 * (a) 配置不再只靠 XSharedPreferences——Android 16 / ColorOS 下别的进程
 *     根本读不到本 App 私有目录里的 cursor_prefs.xml，哪怕 chmod 644，
 *     所以 hook 读到的 enabled 永远是 false，什么都不做。
 *     现在优先读两份 JSON：/sdcard/Android/data/com.naonao.snapcopy/files/cursor.json
 *     和 /data/local/tmp/snapcopy_cursor.json（App 改开关/速度时同时写这两份），
 *     读不到才回退 XSharedPreferences；什么都读不到就默认开启 120ms，
 *     模块只要加载了就不会悄悄不生效。
 * (b) 两个签名都 hook：updateCursorPosition(int,int,float) 和
 *     updateCursorPosition(int,int,float,boolean)，各包各的 try/catch，
 *     ColorOS 改了签名也不怕。
 * (c) 每次成功 hook 进一个 App，就写一个 marker 文件
 *     cursor_hook_<包名>.txt（包名 + 时间戳），App 里“光标”页会读这些文件，
 *     告诉用户 hook 到底加载进哪些 App 了；同时 XposedBridge.log 一条。
 * (d) 密码框跳过，选区不为空（正在选文字）时跳过；不画自己的光标。
 */
class CursorHook : IXposedHookLoadPackage {

    private val animators = WeakHashMap<Any, ValueAnimator>()
    private val lastBounds = WeakHashMap<Any, Rect>()

    private data class CursorConfig(val enabled: Boolean, val durationMs: Int)

    private var cachedConfig: CursorConfig? = null
    private var cachedAt = 0L

    override fun handleLoadPackage(lpparam: LoadPackageParam) {
        // 自己的 App 和 system_server 里没有要动的输入框，跳过
        if (lpparam.packageName == "com.naonao.snapcopy" || lpparam.packageName == "android") {
            return
        }
        var hooked = 0
        try {
            val editorClass = XposedHelpers.findClass(
                "android.widget.Editor", lpparam.classLoader
            )
            // 签名 1：updateCursorPosition(int, int, float)
            try {
                XposedHelpers.findAndHookMethod(
                    editorClass,
                    "updateCursorPosition",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType,
                    cursorHook()
                )
                hooked++
            } catch (t: Throwable) {
                XposedBridge.log("SnapCopy CursorHook: 3 参签名 hook 失败: $t")
            }
            // 签名 2：updateCursorPosition(int, int, float, boolean)
            try {
                XposedHelpers.findAndHookMethod(
                    editorClass,
                    "updateCursorPosition",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                    cursorHook()
                )
                hooked++
            } catch (t: Throwable) {
                XposedBridge.log("SnapCopy CursorHook: 4 参签名 hook 失败: $t")
            }
        } catch (t: Throwable) {
            XposedBridge.log("SnapCopy CursorHook: hook Editor 失败: $t")
        }
        if (hooked > 0) {
            writeMarker(lpparam.packageName)
            XposedBridge.log(
                "SnapCopy CursorHook: 已加载到 ${lpparam.packageName}（$hooked 个签名）"
            )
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

    /** hook 成功后留个标记，让 App 能证明这个 App 里确实加载了。 */
    private fun writeMarker(packageName: String) {
        val safe = packageName.replace(Regex("[^A-Za-z0-9_]"), "_")
        val content = "$packageName\n${System.currentTimeMillis()}\n"
        try {
            File(
                "/sdcard/Android/data/com.naonao.snapcopy/files/cursor_hook_$safe.txt"
            ).writeText(content)
        } catch (_: Exception) {
        }
        try {
            val f = File("/data/local/tmp/snapcopy_hook_$safe.txt")
            f.writeText(content)
        } catch (_: Exception) {
        }
    }

    /**
     * 读配置：JSON 两份 → XSharedPreferences → 默认开启 120ms。
     * 2 秒缓存一次，打字时不会每次按键都读文件。
     */
    private fun loadConfig(): CursorConfig {
        val now = System.currentTimeMillis()
        val cached = cachedConfig
        if (cached != null && now - cachedAt < 2000) return cached
        val config = readConfigFromFiles() ?: readConfigFromXSharedPrefs()
            ?: CursorConfig(true, 120)
        cachedConfig = config
        cachedAt = now
        return config
    }

    private fun readConfigFromFiles(): CursorConfig? {
        for (path in listOf(
            "/sdcard/Android/data/com.naonao.snapcopy/files/cursor.json",
            "/data/local/tmp/snapcopy_cursor.json"
        )) {
            try {
                val file = File(path)
                if (!file.exists()) continue
                val text = file.readText().replace("\\s".toRegex(), "")
                val enabled = when {
                    text.contains("\"enabled\":true") -> true
                    text.contains("\"enabled\":false") -> false
                    else -> continue
                }
                val duration = Regex("\"durationMs\":(\\d+)")
                    .find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?.coerceIn(60, 250) ?: 120
                return CursorConfig(enabled, duration)
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun readConfigFromXSharedPrefs(): CursorConfig? {
        return try {
            val prefs = XSharedPreferences(
                "com.naonao.snapcopy", SnapPrefs.CURSOR_FILE
            ).apply { reload() }
            if (!prefs.file.exists()) return null
            CursorConfig(
                prefs.getBoolean(SnapPrefs.KEY_CURSOR_ENABLED, false),
                prefs.getInt(SnapPrefs.KEY_CURSOR_DURATION_MS, 120).coerceIn(60, 250)
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun animateCursor(param: XC_MethodHook.MethodHookParam) {
        val config = loadConfig()
        if (!config.enabled) return
        val duration = config.durationMs.toLong()
        val editor = param.thisObject

        val textView = try {
            XposedHelpers.getObjectField(editor, "mTextView") as? TextView
        } catch (_: Throwable) {
            null
        } ?: return

        // 正在选文字时不画光标，不动它
        if (textView.selectionStart != textView.selectionEnd) return
        // 密码框不动
        val inputType = textView.inputType
        if (inputType and InputType.TYPE_TEXT_VARIATION_PASSWORD ==
            InputType.TYPE_TEXT_VARIATION_PASSWORD
        ) return
        if (inputType and InputType.TYPE_NUMBER_VARIATION_PASSWORD ==
            InputType.TYPE_NUMBER_VARIATION_PASSWORD
        ) return

        val drawable = getCursorDrawable(editor) ?: return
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
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            this.duration = duration
            interpolator = DecelerateInterpolator()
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

    private fun getCursorDrawable(editor: Any): Drawable? {
        for (name in arrayOf("mDrawableForCursor", "mCursorDrawable")) {
            try {
                val drawable = XposedHelpers.getObjectField(editor, name) as? Drawable
                if (drawable != null) return drawable
            } catch (_: Throwable) {
                // 字段名不对就试下一个
            }
        }
        return null
    }

    private fun lerp(a: Int, b: Int, f: Float): Int = (a + (b - a) * f).toInt()
}
